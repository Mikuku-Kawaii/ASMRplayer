//! Cross-platform data sync, schema 1. Only provider-relative media paths travel.
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeMap;
use crate::services::daily::sync::DailySync;

pub const LIMIT: usize = 16 * 1024 * 1024;

pub type Values = BTreeMap<String, Value>;
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Revision {
    pub device: String,
    pub seq: u64,
    pub clock: u64,
    pub context: BTreeMap<String, u64>,
    pub value: Value,
}

// Causal successors (including an explicit rewind) always win. For offline
// siblings only, use listening time instead of unrelated edits to other keys.
// Keep the siblings until the next real edit observes all of their dots.
fn sort_revisions(key: &str, rows: &mut [Revision]) {
    let position = key.starts_with("position|");
    rows.sort_by(|a, b| {
        let rank = |r: &Revision| {
            position.then(|| (
                r.value["updatedMs"].as_u64(),
                r.value["completed"].as_bool(),
                r.value["positionMs"].as_u64(),
            ))
        };
        rank(a).cmp(&rank(b)).then_with(|| {
            (a.clock, &a.device, a.seq).cmp(&(b.clock, &b.device, b.seq))
        })
    });
}

pub(super) fn same_position(a: &Value, b: &Value) -> bool {
    a["positionMs"] == b["positionMs"] && a["completed"] == b["completed"]
}

// A conflict is between values, not devices. Keep every causal revision in
// the document so the next edit observes all devices, including old installs.
// Walk from the winner backwards to keep the same representative as selected().
pub(super) fn conflict_choices<'a>(key: &str, rows: &'a [Revision]) -> Option<Vec<&'a Revision>> {
    if rows.len() < 2 || key.starts_with("position|") {
        return None;
    }
    let mut choices = Vec::<&Revision>::new();
    for row in rows.iter().rev() {
        // Value equality ignores object field order, but preserves array order.
        if !choices.iter().any(|other| other.value == row.value) {
            choices.push(row);
        }
    }
    choices.reverse();
    (choices.len() > 1).then_some(choices)
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(try_from = "WireDocument", into = "WireDocument")]
pub struct Document {
    pub schema: u32,
    pub records: BTreeMap<String, Vec<Revision>>,
    pub online_works: BTreeMap<String, OnlineWork>,
    pub(crate) daily: DailySync,
}
// Schema 1 clients ignore optional fields. Keep membership out of their legacy records.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct WireDocument {
    schema: u32,
    records: BTreeMap<String, Vec<Revision>>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    library_records: BTreeMap<String, Vec<Revision>>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    playlist_records: BTreeMap<String, Vec<Revision>>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    online_works: BTreeMap<String, OnlineWork>,
    #[serde(default, skip_serializing_if = "DailySync::is_empty")]
    daily: DailySync,
}
impl TryFrom<WireDocument> for Document {
    type Error = &'static str;
    fn try_from(mut wire: WireDocument) -> Result<Self, Self::Error> {
        if wire
            .library_records
            .keys()
            .any(|k| !k.starts_with("library|"))
        {
            return Err("音频库记录无效");
        }
        wire.records.append(&mut wire.library_records);
        if wire.playlist_records.keys().any(|k|!k.starts_with("playlist|")){return Err("歌单记录无效");}
        wire.records.append(&mut wire.playlist_records);
        for (key, rows) in &mut wire.records {
            if rows.len() > 1 { sort_revisions(key, rows); }
        }
        Ok(Self {
            schema: wire.schema,
            records: wire.records,
            online_works: wire.online_works,
            daily: wire.daily,
        })
    }
}
impl From<Document> for WireDocument {
    fn from(doc: Document) -> Self {
        let (library_records, records): (BTreeMap<_,_>,BTreeMap<_,_>) = doc
            .records
            .into_iter()
            .partition(|(k, _)| k.starts_with("library|"));
        let (playlist_records, records)=records.into_iter().partition(|(k,_)|k.starts_with("playlist|"));
        Self {
            schema: doc.schema,
            records,
            library_records,
            playlist_records,
            online_works: doc.online_works,
            daily: doc.daily,
        }
    }
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OnlineWork {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub code: Option<String>,
    pub source_id: String,
    pub title: String,
    pub rating: String,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub tracks: BTreeMap<String, OnlineTrack>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub local_key: Option<String>,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OnlineTrack {
    pub file_id: String,
    pub path: String,
    pub bytes: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub local_key: Option<String>,
}
fn valid_local_key(key: Option<&str>) -> bool {
    key.is_none_or(|s| {
        s.len() == 64
            && s.bytes()
                .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
    })
}
impl OnlineTrack {
    pub fn valid(&self, source: &str, key: &str) -> bool {
        valid_local_key(self.local_key.as_deref())
            && !self.file_id.is_empty()
            && self.file_id.len() <= 8192
            && self.path.len() <= 4096
            && !self.path.contains(['\\', '\0'])
            && !self
                .path
                .split('/')
                .any(|p| p.is_empty() || p == "." || p == "..")
            && self.bytes.is_none_or(|v| v <= i64::MAX as u64)
            && super::catalog::hash(format!("asmr_one|{source}|{}", self.file_id).as_bytes()) == key
    }
}
impl OnlineWork {
    pub fn complete_from(&mut self, other: &Self) {
        self.fill_unknown_rating(other);
        if self.code.is_none() { self.code.clone_from(&other.code); }
        if self.local_key.is_none() {
            self.local_key.clone_from(&other.local_key);
        }
        for (key, track) in &other.tracks {
            self.tracks
                .entry(key.clone())
                .and_modify(|known| {
                    if known.local_key.is_none() {
                        known.local_key.clone_from(&track.local_key)
                    }
                })
                .or_insert_with(|| track.clone());
        }
    }
    pub fn fill_unknown_rating(&mut self, other: &Self) {
        if self.rating == "UNRATED" {
            self.rating.clone_from(&other.rating);
        }
    }
    pub fn valid(&self, key: &str) -> bool {
        valid_local_key(self.local_key.as_deref())
            && self.code.as_ref().is_none_or(|c| c.len()<=14 && c.get(..2).is_some_and(|p|matches!(p,"RJ"|"BJ"|"VJ")) && c.len()>2 && c.as_bytes()[2..].iter().all(|b|b.is_ascii_digit()))
            && !self.source_id.is_empty()
            && self.source_id.len() <= 12
            && !self.source_id.starts_with('0')
            && self.source_id.bytes().all(|b| b.is_ascii_digit())
            && !self.title.is_empty()
            && self.title.len() <= 4096
            && matches!(self.rating.as_str(), "SAFE" | "NSFW" | "UNRATED")
            && self.tracks.len() <= 50_000
            && self.tracks.iter().all(|(k, t)| t.valid(&self.source_id, k))
            && super::catalog::hash(format!("asmr_one|{}", self.source_id).as_bytes()) == key
    }
}
impl Default for Document {
    fn default() -> Self {
        Self {
            schema: 1,
            records: BTreeMap::new(),
            online_works: BTreeMap::new(),
            daily: DailySync::default(),
        }
    }
}
#[derive(Clone, Serialize, Deserialize)]
pub struct Journal {
    pub device: String,
    pub doc: Document,
    pub baseline: Values,
}
impl Default for Journal {
    fn default() -> Self {
        Self {
            device: uuid::Uuid::new_v4().to_string(),
            doc: Document::default(),
            baseline: Values::new(),
        }
    }
}
impl Document {
    pub fn validate(&self) -> Result<(), String> {
        self.daily.validate()?;
        if self.online_works.len() > 100_000 || self.online_works.iter().any(|(k, w)| !w.valid(k)) {
            return Err("在线作品身份无效".into());
        }
        if self.schema != 1 || self.records.len() > 100_000 {
            return Err("不支持的同步格式或记录过多".into());
        }
        for (key, versions) in &self.records {
            let p: Vec<_> = key.split('|').collect();
            if p.len() != 3
                || !["work", "library", "track", "position", "bookmark", "playlist", "worklist"].contains(&p[0])
                || p[1].len() != 64
                || !p[1].bytes().all(|b| b.is_ascii_hexdigit())
                || p[2].len() > 128
                || versions.is_empty()
                || versions.len() > 100
            {
                return Err("同步记录身份无效".into());
            }
            for r in versions {
                if r.device.is_empty()
                    || r.device.len() > 64
                    || r.seq == 0
                    || r.seq > 1_000_000_000_000
                    || r.clock > 1_000_000_000_000
                    || r.context.len() > 1000
                    || r.context.values().any(|v| *v > 1_000_000_000_000)
                {
                    return Err("同步修订无效".into());
                }
                let v = &r.value;
                let good = match p[0] {
                    "work" | "library" | "track" => v.is_boolean(),
                    "position" => {
                        ["positionMs", "durationMs", "updatedMs"]
                            .iter()
                            .all(|f| v[*f].as_u64().is_some_and(|n| n <= 9_000_000_000_000))
                            && v["completed"].is_boolean()
                    }
                    "bookmark" => {
                        v.is_null()
                            || (v["positionMs"]
                                .as_u64()
                                .is_some_and(|n| n <= 9_000_000_000_000)
                                && v["createdMs"].as_u64().is_some()
                                && v["note"].as_str().is_some_and(|s| s.len() <= 64_000))
                    }
                    "worklist" => super::playlist_sync::valid_works(p[1],p[2],v),
                    "playlist" => super::playlist_sync::valid(p[1],p[2],v),
                    _ => false,
                };
                if !good {
                    return Err("同步记录内容无效".into());
                }
            }
        }
        Ok(())
    }
    pub fn vector(&self) -> BTreeMap<String, u64> {
        let mut v = BTreeMap::<String, u64>::new();
        for r in self.records.values().flatten() {
            for (d, n) in r.context.iter().chain(std::iter::once((&r.device, &r.seq))) {
                let e = v.entry(d.clone()).or_default();
                *e = (*e).max(*n);
            }
        }
        v
    }
    pub fn merge(&mut self, other: &Self) -> Result<(), String> {
        other.validate()?;
        self.daily.merge(&other.daily);
        for (key, work) in &other.online_works {
            self.online_works
                .entry(key.clone())
                .and_modify(|local| local.complete_from(work))
                .or_insert_with(|| work.clone());
        }
        for (key, incoming) in &other.records {
            let rows = self.records.entry(key.clone()).or_default();
            for r in incoming {
                if !rows.iter().any(|x| x.device == r.device && x.seq == r.seq) {
                    rows.push(r.clone());
                }
            }
            let all = rows.clone();
            rows.retain(|r| {
                !all.iter()
                    .any(|x| x.context.get(&r.device).copied().unwrap_or(0) >= r.seq)
            });
            sort_revisions(key, rows);
        }
        self.validate()
    }
    pub fn selected(&self) -> Values {
        self.records
            .iter()
            .filter_map(|(k, v)| v.last().map(|r| (k.clone(), r.value.clone())))
            .collect()
    }
}
impl Journal {
    pub fn edit(&mut self, key: String, value: Value) {
        self.edit_batch(vec![(key, value)]);
    }

    // Always read the complete journal after capturing local changes. The UI
    // supplies neither keys nor values, so hidden rows and pending items count.
    pub(super) fn merge_all_conflicts(&mut self) {
        self.merge_conflicts(true);
    }

    pub(super) fn merge_conflicts(&mut self, resolve_choices: bool) -> bool {
        let mut changes = Vec::new();
        let mut ids = self.doc.records.keys()
            .filter(|k| k.starts_with("playlist|") || k.starts_with("worklist|"))
            .filter_map(|k| k.rsplit('|').next().map(str::to_owned))
            .collect();
        for (key, rows) in &self.doc.records {
            let Some(choices) = conflict_choices(key, rows) else { continue };
            // Highest-ranked surviving content wins names, notes and ordering.
            let live: Vec<_> = choices.iter().rev().map(|r| &r.value).filter(|v| !v.is_null()).collect();
            let Some(&first) = live.first() else { continue };
            if key.starts_with("playlist|") || key.starts_with("worklist|") {
                if let Some(list) = (live.len() == choices.len())
                    .then(|| super::playlist_sync::compatible_list(&live)).flatten()
                {
                    super::playlist_sync::merge_lists(key, &list, std::iter::empty(), &mut ids, &mut changes);
                } else if resolve_choices {
                    super::playlist_sync::merge_lists(key, first, live.into_iter().skip(1), &mut ids, &mut changes);
                }
            } else if resolve_choices {
                let value = if first.is_boolean() { Value::Bool(true) } else { first.clone() };
                changes.push((key.clone(), value));
            }
        }
        if changes.is_empty() { return false; }
        self.edit_batch(changes);
        true
    }

    pub fn capture(&mut self, current: &Values, targets: &std::collections::BTreeSet<String>) {
        let mut changes = Vec::new();
        for (key, v) in current {
            if key.starts_with("position|") {
                // Refreshing a duration or saving an unchanged paused session
                // isn't listening. A reattached file can also have older state.
                if let Some(previous) = self.baseline.get(key) {
                    if same_position(previous, v) { continue; }
                } else if self.doc.records.get(key).and_then(|r| r.last()).is_some_and(|r|
                    r.value["updatedMs"].as_u64() >= v["updatedMs"].as_u64()
                ) {
                    continue;
                }
            }
            if self.baseline.get(key) != Some(v)
                && (self.baseline.contains_key(key) || v != &Value::Bool(false))
            {
                changes.push((key.clone(), v.clone()));
            }
        }
        for key in self.baseline.keys().cloned().collect::<Vec<_>>() {
            if !current.contains_key(&key)
                && (key.starts_with("worklist|") || key.starts_with("playlist|") || (key.starts_with("bookmark|")
                && targets.contains(key.split('|').nth(1).unwrap_or(""))))
            {
                changes.push((key, Value::Null));
            }
        }
        self.edit_batch(changes);
        self.baseline = current.clone();
    }

    // Take one vector for the entire batch. Each edit observes every earlier
    // revision, including the other edits in this batch.
    fn edit_batch(&mut self, changes: Vec<(String, Value)>) {
        if changes.is_empty() {
            return;
        }
        let mut context = self.doc.vector();
        let mut clock = self
            .doc
            .records
            .values()
            .flatten()
            .map(|r| r.clock)
            .max()
            .unwrap_or(0);
        for (key, value) in changes {
            let seq = context.get(&self.device).copied().unwrap_or(0) + 1;
            clock += 1;
            self.doc.records.insert(
                key,
                vec![Revision {
                    device: self.device.clone(),
                    seq,
                    clock,
                    context: context.clone(),
                    value,
                }],
            );
            context.insert(self.device.clone(), seq);
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    fn key() -> String {
        format!("work|{}|", "a".repeat(64))
    }

    #[test]
    fn choices_compare_values_including_ordered_members_and_deletions() {
        use serde_json::json;
        let a = "a".repeat(64);
        let b = "b".repeat(64);
        let differs = |kind: &str, left: Value, right: Value| {
            let rows = [left, right].map(|value| Revision {
                device: uuid::Uuid::new_v4().to_string(),
                seq: 1,
                clock: 1,
                context: BTreeMap::new(),
                value,
            });
            conflict_choices(&format!("{kind}|{a}|id"), &rows).is_some()
        };
        for kind in ["work", "library", "track"] {
            assert!(!differs(kind, json!(true), json!(true)));
            assert!(!differs(kind, json!(false), json!(false)));
            assert!(differs(kind, json!(true), json!(false)));
        }
        let list = json!({"name":"雨","items":[a,b],"sortOrder":0});
        assert!(!differs("playlist", list.clone(), json!({"sortOrder":0,"items":[a,b],"name":"雨"})));
        for change in [
            json!({"name":"雨","items":[b,a],"sortOrder":0}),
            json!({"name":"雨","items":[a,"c".repeat(64)],"sortOrder":0}),
            json!({"name":"雪","items":[a,b],"sortOrder":0}),
            json!({"name":"雨","items":[a,b],"sortOrder":1}),
            Value::Null,
        ] {
            assert!(differs("playlist", list.clone(), change));
        }
        let works = json!({"name":"榜单","sortOrder":0,"items":[{"id":a,"fromSite":true,"directory":"Disc 1","format":"wav"}]});
        let mut reordered = json!({"items":[{"format":"wav","directory":"Disc 1","fromSite":true,"id":a}],"name":"榜单","sortOrder":0});
        assert!(!differs("worklist", works.clone(), reordered.clone()));
        reordered["items"][0]["format"] = json!("flac");
        assert!(differs("worklist", works, reordered));
        let note = json!({"note":"雨声","positionMs":1,"createdMs":2});
        assert!(!differs("bookmark", note.clone(), json!({"createdMs":2,"positionMs":1,"note":"雨声"})));
        assert!(differs("bookmark", note.clone(), json!({"createdMs":2,"positionMs":1,"note":"雷声"})));
        assert!(differs("bookmark", note, Value::Null));
        assert!(!differs("bookmark", Value::Null, Value::Null));
        assert!(!differs("position", json!({"positionMs":1}), json!({"positionMs":2})));
    }
    #[test]
    fn concurrent_edits_survive_and_resolution_dominates() {
        let mut a = Journal::default();
        let mut b = Journal::default();
        a.edit(key(), Value::Bool(true));
        b.doc.merge(&a.doc).unwrap();
        a.edit(key(), Value::Bool(false));
        b.edit(key(), Value::Bool(true));
        a.doc.merge(&b.doc).unwrap();
        assert_eq!(a.doc.records[&key()].len(), 2);
        a.edit(key(), Value::Bool(false));
        b.doc.merge(&a.doc).unwrap();
        assert_eq!(b.doc.records[&key()].len(), 1);
        assert_eq!(b.doc.selected()[&key()], false);
        b.doc.merge(&a.doc).unwrap();
        assert_eq!(b.doc.records[&key()].len(), 1);
    }
}
