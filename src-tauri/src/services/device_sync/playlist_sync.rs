use super::{catalog::hash, protocol::Values};
use crate::{
    db::playlists::{self, Playlist, WorkItem},
    domain::AppResult,
};
use rusqlite::Connection;
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

const TRACK_LIMIT: usize = 500;

// Keep every device's relative ordering. A cycle means two edits require
// incompatible orders. Break ties by the revision order on both platforms.
pub(super) fn compatible_list(lists: &[&Value]) -> Option<Value> {
    let first = *lists.first()?;
    let mut index = BTreeMap::new();
    let mut members = Vec::new();
    let mut edges: Vec<Vec<usize>> = Vec::new();
    let mut incoming = Vec::<usize>::new();
    for list in lists {
        if list["name"] != first["name"] || list["sortOrder"] != first["sortOrder"] {
            return None;
        }
        let mut previous: Option<usize> = None;
        for item in list["items"].as_array()? {
            let id = item.as_str().or_else(|| item["id"].as_str())?;
            let n = *index.entry(id).or_insert_with(|| {
                members.push(item);
                edges.push(Vec::new());
                incoming.push(0);
                members.len() - 1
            });
            if members[n] != item { return None; }
            if let Some(prev) = previous {
                edges[prev].push(n);
                incoming[n] += 1;
            }
            previous = Some(n);
        }
    }
    let mut ready: BTreeSet<_> = (0..members.len()).filter(|&i| incoming[i] == 0).collect();
    let mut ordered = Vec::with_capacity(members.len());
    while let Some(i) = ready.pop_first() {
        ordered.push(members[i].clone());
        for &j in &edges[i] {
            incoming[j] -= 1;
            if incoming[j] == 0 { ready.insert(j); }
        }
    }
    if ordered.len() != members.len() { return None; }
    let mut result = first.clone();
    result["items"] = Value::Array(ordered);
    Some(result)
}

/// Append unseen members in priority order. A work's directory and format
/// belong to its first occurrence. Only track playlists have a size limit.
pub(super) fn merge_lists<'a>(
    key: &str,
    first: &Value,
    others: impl Iterator<Item = &'a Value>,
    ids: &mut BTreeSet<String>,
    changes: &mut Vec<(String, Value)>,
) {
    let mut merged = first.clone();
    let Some(items) = merged["items"].as_array_mut() else { return };
    let identity = |item: &Value| item.as_str().or_else(|| item["id"].as_str()).unwrap_or_default().to_owned();
    let mut seen: BTreeSet<_> = items.iter().map(identity).collect();
    for list in others {
        for item in list["items"].as_array().into_iter().flatten() {
            if seen.insert(identity(item)) {
                items.push(item.clone());
            }
        }
    }
    if key.starts_with("playlist|") && items.len() > TRACK_LIMIT {
        let overflow = items.split_off(TRACK_LIMIT);
        for (i, chunk) in overflow.chunks(TRACK_LIMIT).enumerate() {
            // Matching offline merges create the same continuation on both
            // platforms. Never overwrite another list or a tombstone.
            let part = i + 2;
            let members = chunk.iter().filter_map(Value::as_str).collect::<String>();
            let mut salt = 0;
            let id = loop {
                let seed = format!("{key}|{part}|{salt}|{members}");
                let id = format!("merged-{}", hash(seed.as_bytes()));
                if ids.insert(id.clone()) { break id; }
                salt += 1;
            };
            let suffix = format!("（{part}）");
            let title = first["name"].as_str().unwrap_or_default().chars()
                .take(80 - suffix.chars().count()).collect::<String>();
            let mut extra = first.clone();
            extra["name"] = json!(format!("{title}{suffix}"));
            extra["items"] = json!(chunk);
            changes.push((format!("playlist|{}|{id}", hash(id.as_bytes())), extra));
        }
    }
    changes.push((key.to_owned(), merged));
}

fn fallback(id: &str) -> String {
    hash(format!("playlist-pc|{id}").as_bytes())
}
fn key(id: &str, versions: &BTreeMap<String, String>) -> String {
    versions.get(id).cloned().unwrap_or_else(|| {
        id.strip_prefix("sync:")
            .map(str::to_owned)
            .unwrap_or_else(|| fallback(id))
    })
}
pub fn valid(identity: &str, id: &str, v: &Value) -> bool {
    if id.is_empty() || hash(id.as_bytes()) != identity {
        return false;
    }
    if v.is_null() {
        return true;
    }
    let Some(items) = v["items"].as_array() else {
        return false;
    };
    v["name"]
        .as_str()
        .is_some_and(|s| !s.trim().is_empty() && s.chars().count() <= 80)
        && v["sortOrder"]
            .as_u64()
            .is_some_and(|v| v <= 1_000_000_000_000)
        && items.len() <= TRACK_LIMIT
        && items.iter().all(|v| {
            v.as_str().is_some_and(|s| {
                s.len() == 64
                    && s.bytes()
                        .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
            })
        })
        && items
            .iter()
            .filter_map(Value::as_str)
            .collect::<BTreeSet<_>>()
            .len()
            == items.len()
}
pub fn valid_works(identity: &str, id: &str, v: &Value) -> bool {
    if id.is_empty() || hash(id.as_bytes()) != identity {
        return false;
    }
    if v.is_null() {
        return true;
    }
    let Some(items) = v["items"].as_array() else {
        return false;
    };
    let mut seen = BTreeSet::new();
    v["name"]
        .as_str()
        .is_some_and(|s| playlists::valid_name(id, s))
        && v["sortOrder"]
            .as_u64()
            .is_some_and(|n| n <= 1_000_000_000_000)
        && items.iter().all(|raw| {
            serde_json::from_value::<WorkItem>(raw.clone()).is_ok_and(|w| {
                w.valid()
                    && w.id.len() == 64
                    && w.id
                        .bytes()
                        .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
                    && seen.insert(w.id)
            })
        })
}
pub fn referenced(values: &Values) -> BTreeSet<String> {
    values
        .iter()
        .filter(|(k, v)| (k.starts_with("playlist|") || k.starts_with("worklist|")) && !v.is_null())
        .flat_map(|(_, v)| {
            v["items"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|item| item.as_str().or_else(|| item["id"].as_str()))
                .map(str::to_owned)
        })
        .collect()
}
pub fn snapshot(
    c: &Connection,
    versions: &BTreeMap<String, String>,
    works: &BTreeMap<String, String>,
) -> AppResult<Values> {
    Ok(playlists::read_all(c)?
        .into_iter()
        .map(|p| {
            let mut seen = BTreeSet::new();
            if let Some(mut items) = p.work_items {
                for w in &mut items {
                    w.id = key(&w.id, works);
                }
                items.retain(|w| seen.insert(w.id.clone()));
                return (
                    format!("worklist|{}|{}", hash(p.id.as_bytes()), p.id),
                    json!({"name":p.name,"items":items,"sortOrder":p.sort_order}),
                );
            }
            let items = p
                .version_ids
                .iter()
                .map(|id| key(id, versions))
                .filter(|key| seen.insert(key.clone()))
                .collect::<Vec<_>>();
            (
                format!("playlist|{}|{}", hash(p.id.as_bytes()), p.id),
                json!({"name":p.name,"items":items,"sortOrder":p.sort_order}),
            )
        })
        .collect())
}
pub fn apply(
    c: &Connection,
    values: &Values,
    versions: &BTreeMap<String, String>,
    works: &BTreeMap<String, String>,
) -> AppResult<()> {
    if !values.keys().any(|key| key.starts_with("playlist|") || key.starts_with("worklist|")) {
        return Ok(());
    }
    let mut lookup = BTreeMap::new();
    let mut stmt=c.prepare("SELECT v.id FROM track_versions v ORDER BY EXISTS(SELECT 1 FROM media_sources s WHERE s.version_id=v.id AND s.availability='available') DESC,v.id")?;
    for row in stmt.query_map([], |r| r.get::<_, String>(0))? {
        let id = row?;
        lookup.entry(key(&id, versions)).or_insert(id.clone());
        lookup.insert(fallback(&id), id);
    }
    let mut work_lookup = BTreeMap::new();
    let mut rows = c.prepare("SELECT id FROM works ORDER BY EXISTS(SELECT 1 FROM collected_works WHERE work_id=works.id) DESC,id")?;
    for row in rows.query_map([], |r| r.get::<_, String>(0))? {
        let id = row?;
        work_lookup.entry(key(&id, works)).or_insert(id.clone());
        work_lookup.insert(fallback(&id), id);
    }
    for (record, value) in values
        .iter()
        .filter(|(k, _)| k.starts_with("playlist|") || k.starts_with("worklist|"))
    {
        let is_works = record.starts_with("worklist|");
        let id = record.split('|').nth(2).unwrap_or("");
        if value.is_null() {
            c.execute(
                "DELETE FROM playlists WHERE id=?1 AND (work_items IS NOT NULL)=?2",
                rusqlite::params![id, is_works],
            )?;
            continue;
        }
        let work_items = if is_works {
            let mut items: Vec<WorkItem> = serde_json::from_value(value["items"].clone())
                .map_err(|_| super::fail("作品集内容无效"))?;
            for w in &mut items {
                w.id = work_lookup
                    .get(&w.id)
                    .cloned()
                    .unwrap_or_else(|| format!("sync:{}", w.id));
            }
            Some(items)
        } else {
            None
        };
        let version_ids = value["items"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .map(|key| {
                lookup
                    .get(key)
                    .cloned()
                    .unwrap_or_else(|| format!("sync:{key}"))
            })
            .collect();
        playlists::put(
            c,
            &Playlist {
                id: id.into(),
                name: value["name"].as_str().unwrap_or("").into(),
                version_ids,
                work_items,
                sort_order: value["sortOrder"].as_i64().unwrap_or(0),
            },
        )?;
    }
    Ok(())
}
