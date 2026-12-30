//! Optional schema-1 extension. Local player counters are never overwritten by remote totals.
use super::{feedback, invalid, read, write, Feedback, Pick};
use crate::domain::AppResult;
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap};

type Links = BTreeMap<String, String>;
type Count = (i64, bool);
type Edits = BTreeMap<String, i64>;

#[derive(Default, Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(default)]
pub(crate) struct DailySync {
    reset: i64,
    #[serde(skip_serializing_if = "BTreeMap::is_empty")]
    listening: BTreeMap<String, BTreeMap<String, Count>>,
    #[serde(skip_serializing_if = "BTreeMap::is_empty")]
    feedback: BTreeMap<String, Choice>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
struct Choice {
    at: i64,
    by: String,
    kind: String,
    day: i64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    value: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    tags: Vec<String>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    title: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    rating: String,
}

#[derive(Default)]
pub(crate) struct Changes {
    pub reset: bool,
    pub history: bool,
    pub feedback: bool,
}

fn fingerprint(key: &str) -> bool {
    key.len() == 64
        && key
            .bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}
fn device(id: &str) -> bool {
    (1..=64).contains(&id.len())
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}
fn valid_key(key: &str) -> bool {
    if let Some(file) = key.strip_prefix("file:") {
        return fingerprint(file);
    }
    let code = match key.split_once(':') {
        Some((site, code))
            if uuid::Uuid::parse_str(site).is_ok_and(|id| id.to_string() == site) =>
        {
            code
        }
        _ => key,
    };
    ["RJ", "BJ", "VJ", "asmr:"].iter().any(|p| {
        code.strip_prefix(p)
            .is_some_and(|s| (1..=12).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_digit()))
    })
}
fn shared_key(key: &str, works: &Links) -> Option<String> {
    if let Some(id) = key.strip_prefix("local:") {
        return works.get(id).map(|k| format!("file:{k}"));
    }
    valid_key(key).then(|| key.to_owned())
}
fn bucket(key: &str) -> Option<(&str, i64)> {
    let (target, raw) = key.split_once('|')?;
    let day = raw.parse::<i64>().ok()?;
    (fingerprint(target) && (-100000..=1000000).contains(&day) && day.to_string() == raw)
        .then_some((target, day))
}
fn add(total: &mut Count, n: Count) {
    total.0 += n.0;
    total.1 |= n.1;
}
fn join(total: &mut Count, n: Count) {
    total.0 = total.0.max(n.0);
    total.1 |= n.1;
}
pub(super) fn next_reset(c: &Connection) -> AppResult<i64> {
    Ok(chrono::Utc::now()
        .timestamp_millis()
        .max(read::<i64>(c, "syncReset")? + 1))
}
pub(super) fn mark_feedback(c: &Connection, key: &str) -> AppResult<()> {
    let mut edits: Edits = read(c, "feedbackEdits")?;
    edits.insert(key.to_owned(), chrono::Utc::now().timestamp_millis());
    write(c, "feedbackEdits", &edits)
}
impl DailySync {
    pub fn tracks(&self) -> impl Iterator<Item = String> + '_ {
        self.listening
            .keys()
            .filter_map(|key| key.split_once('|').map(|(hash, _)| hash.to_owned()))
    }

    pub fn local_works(&self) -> impl Iterator<Item = String> + '_ {
        self.feedback
            .keys()
            .filter_map(|key| key.strip_prefix("file:").map(str::to_owned))
    }

    pub fn is_empty(&self) -> bool {
        self.reset == 0 && self.listening.is_empty() && self.feedback.is_empty()
    }
    pub fn validate(&self) -> Result<(), String> {
        let stamps = 0..=9_000_000_000_000i64;
        if !stamps.contains(&self.reset)
            || self.listening.len() + self.feedback.len() > 100_000
            || self.listening.iter().any(|(key, counts)| {
                bucket(key).is_none()
                    || counts.is_empty()
                    || counts.len() > 1000
                    || counts
                        .iter()
                        .any(|(id, (ms, _))| !device(id) || !(0..=9_000_000_000i64).contains(ms))
            })
        {
            return Err("推荐收听统计无效".into());
        }
        for (key, f) in &self.feedback {
            let valid = match f.kind.as_str() {
                "removed" | "heard" | "work" => f.value.is_empty(),
                "tag" | "voice" | "circle" => !f.value.trim().is_empty(),
                _ => false,
            };
            if !valid
                || !valid_key(key)
                || !device(&f.by)
                || !stamps.contains(&f.at)
                || !(-100000..=1000000).contains(&f.day)
                || !matches!(f.rating.as_str(), "SAFE" | "NSFW" | "UNRATED") && f.kind != "removed"
                || f.title.len() > 4096
                || f.value.len() > 1024
                || f.tags.len() > 64
                || f.tags.iter().any(|s| s.len() > 512)
            {
                return Err("推荐反馈无效".into());
            }
        }
        Ok(())
    }
    pub fn merge(&mut self, other: &Self) {
        if other.reset != self.reset {
            if other.reset > self.reset {
                self.clone_from(other);
            }
            return;
        }
        for (key, counts) in &other.listening {
            let current = self.listening.entry(key.clone()).or_default();
            for (id, n) in counts {
                join(current.entry(id.clone()).or_default(), *n);
            }
        }
        for (key, f) in &other.feedback {
            if self
                .feedback
                .get(key)
                .is_none_or(|old| (f.at, &f.by) > (old.at, &old.by))
            {
                self.feedback.insert(key.clone(), f.clone());
            }
        }
    }

    pub fn capture(
        &mut self,
        c: &Connection,
        id: &str,
        versions: &Links,
        works: &Links,
    ) -> AppResult<()> {
        let reset = read::<i64>(c, "syncReset")?;
        if reset > self.reset {
            *self = Self {
                reset,
                ..Default::default()
            };
        }
        let mut local = BTreeMap::<String, Count>::new();
        let mut stmt = c.prepare(
            "SELECT version_id,day,elapsed_ms,finished FROM daily_listening WHERE estimated=0",
        )?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            let Some(target) = versions.get(&row.get::<_, String>(0)?) else {
                continue;
            };
            let day: i64 = row.get(1)?;
            add(
                local.entry(format!("{target}|{day}")).or_default(),
                (row.get(2)?, row.get(3)?),
            );
        }
        for (key, n) in local {
            join(
                self.listening
                    .entry(key)
                    .or_default()
                    .entry(id.to_owned())
                    .or_default(),
                n,
            );
        }

        let mut edits: Edits = read(c, "feedbackEdits")?;
        let pending = !edits.is_empty();
        for f in feedback(c)? {
            let Some(key) = shared_key(&f.item.key, works) else {
                continue;
            };
            let previous = self.feedback.get(&key);
            let at = match edits.remove(&f.item.key) {
                Some(t) => t.max(previous.map_or(1, |old| old.at + 1)),
                None if previous.is_none() => 1, // One-time migration of pre-sync feedback.
                None => continue,
            };
            let choice = Choice {
                at,
                by: id.into(),
                day: f.day,
                title: if f.item.source_id.is_some() && f.item.title.len() <= 4096 {
                    f.item.title
                } else {
                    String::new()
                },
                rating: if f.item.adult { "NSFW" } else { "SAFE" }.into(),
                tags: if f.kind == "work" {
                    f.item
                        .tags
                        .into_iter()
                        .filter(|s| s.len() <= 512)
                        .take(64)
                        .collect()
                } else {
                    vec![]
                },
                kind: f.kind,
                value: f.value,
            };
            self.feedback.insert(key, choice);
        }
        if pending {
            let mut unmatched = Edits::new();
            for (key, ts) in edits {
                let Some(k) = shared_key(&key, works) else {
                    if key.starts_with("local:") {
                        unmatched.insert(key, ts);
                    }
                    continue;
                };
                let at = ts.max(self.feedback.get(&k).map_or(1, |old| old.at + 1));
                self.feedback.insert(
                    k,
                    Choice {
                        at,
                        by: id.into(),
                        kind: "removed".into(),
                        ..Default::default()
                    },
                );
            }
            if unmatched.is_empty() {
                c.execute("DELETE FROM daily_documents WHERE name='feedbackEdits'", [])?;
            } else {
                write(c, "feedbackEdits", &unmatched)?;
            }
        }
        Ok(())
    }

    // Rebuild only the remote portion. A copied snapshot must never become this device's own contribution.
    pub fn apply(
        &self,
        c: &Connection,
        id: &str,
        versions: &Links,
        works: &Links,
        names: &Links,
    ) -> AppResult<Changes> {
        if self.is_empty() {
            return Ok(Changes::default());
        }
        let reset = self.reset > read::<i64>(c, "syncReset")?;
        let epoch = read::<u64>(c, "epoch")?;
        if reset {
            c.execute_batch(
                "DELETE FROM daily_listening; DELETE FROM daily_documents WHERE name!='options';",
            )?;
            write(c, "syncReset", &self.reset)?;
            write(c, "seeded", &true)?;
        }
        let inverse = |map: &Links| {
            let mut result = HashMap::new();
            for (local, key) in map {
                result.entry(key.clone()).or_insert_with(|| local.clone());
            }
            result
        };
        let targets = inverse(versions);
        let mut totals = BTreeMap::<String, Vec<(i64, i64, bool)>>::new();
        for (key, counts) in &self.listening {
            let (version, day) = bucket(key).ok_or_else(|| invalid("推荐统计无效"))?;
            let Some(local) = targets.get(version) else {
                continue;
            };
            let mut n = Count::default();
            for (device, value) in counts {
                if device != id {
                    add(&mut n, *value);
                }
            }
            if n.0 > 0 || n.1 {
                totals
                    .entry(format!("remoteTime:{local}"))
                    .or_default()
                    .push((day, n.0, n.1));
            }
        }
        let mut old = c
            .prepare("SELECT name,value FROM daily_documents WHERE name GLOB 'remoteTime:*'")?
            .query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?
            .collect::<Result<HashMap<_, _>, _>>()?;
        let mut history_changed = false;
        for (key, rows) in totals {
            let json = json_string(&rows)?;
            if old.remove(&key).as_deref() != Some(json.as_str()) {
                history_changed = true;
                c.execute(
                    "INSERT OR REPLACE INTO daily_documents VALUES(?1,?2)",
                    params![key, json],
                )?;
            }
        }
        for key in old.keys() {
            c.execute("DELETE FROM daily_documents WHERE name=?1", [key])?;
        }

        let locals = inverse(works);
        let mut negative = feedback(c)?;
        let mut changed = reset;
        let mut known = std::collections::HashSet::new();
        negative.retain(|f| {
            let Some(key) = shared_key(&f.item.key, works) else {
                return true;
            };
            let Some(row) = self.feedback.get(&key) else {
                return true;
            };
            let keep =
                row.kind == f.kind && row.value == f.value && row.day == f.day && known.insert(key);
            changed |= !keep;
            keep
        });
        for (key, row) in &self.feedback {
            if row.kind == "removed" || known.contains(key) {
                continue;
            }
            let (key, title) = if let Some(target) = key.strip_prefix("file:") {
                let Some(local) = locals.get(target) else {
                    continue;
                };
                (
                    format!("local:{local}"),
                    names
                        .get(target)
                        .cloned()
                        .unwrap_or_else(|| "本地作品".into()),
                )
            } else {
                (
                    key.clone(),
                    if row.title.is_empty() {
                        key.clone()
                    } else {
                        row.title.clone()
                    },
                )
            };
            let mut item = Pick {
                key,
                title,
                adult: row.rating == "NSFW",
                ..Default::default()
            };
            match row.kind.as_str() {
                "tag" => item.tags.push(row.value.clone()),
                "voice" => item.voices.push(row.value.clone()),
                "circle" => item.circle.clone_from(&row.value),
                "work" => item.tags.clone_from(&row.tags),
                _ => {}
            }
            negative.push(Feedback {
                item,
                day: row.day,
                kind: row.kind.clone(),
                value: row.value.clone(),
                index: 0,
                replacement: None,
                offline: false,
                scope: String::new(),
            });
            changed = true;
        }
        if changed {
            negative.sort_by_key(|f| std::cmp::Reverse(f.day));
            write(c, "feedback", &negative)?;
            write(c, "epoch", &(epoch + 1))?;
        }
        Ok(Changes {
            reset,
            feedback: changed,
            history: history_changed || !old.is_empty(),
        })
    }
}

fn json_string<T: Serialize>(value: &T) -> AppResult<String> {
    serde_json::to_string(value).map_err(|_| invalid("无法保存推荐统计"))
}

type HistoryRow = (String, i64, bool, i64, bool);
pub(super) fn append_remote_history(
    c: &Connection,
    history: &mut Vec<HistoryRow>,
) -> AppResult<()> {
    let mut stmt = c.prepare(
        "SELECT t.work_id,d.value FROM daily_documents d
        JOIN track_versions v ON v.id=substr(d.name,12) JOIN tracks t ON t.id=v.track_id
        WHERE d.name GLOB 'remoteTime:*'",
    )?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let work: String = row.get(0)?;
        let data: Vec<(i64, i64, bool)> = serde_json::from_str(&row.get::<_, String>(1)?)
            .map_err(|_| invalid("无法读取推荐统计"))?;
        for (day, ms, finished) in data {
            history.push((work.clone(), day, false, ms, finished));
        }
    }
    Ok(())
}
