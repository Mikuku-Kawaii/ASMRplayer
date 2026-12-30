use super::{catalog::Catalog, protocol::{Document, Values}, codec, fail, SyncService, ProviderId};
use crate::domain::AppResult;
use rusqlite::OptionalExtension;
use serde_json::{json, Value};
use std::collections::BTreeSet;

// A deleted bookmark still propagates through the journal, but no longer needs an audio source.
pub(super) fn needs_match(key: &str, value: &Value, targets: &BTreeSet<String>) -> bool {
    !value.is_null()
        && !key.starts_with("playlist|")
        && !key.starts_with("worklist|")
        && !targets.contains(key.split('|').nth(1).unwrap_or(""))
}

fn normalized(value: &Value) -> Value {
    let mut value = value.clone();
    if let Some(obj) = value.as_object_mut() {
        obj.remove("deviceName");
        obj.remove("durationMs");
    }
    value
}
pub fn describe(doc: &Document, before: &Values, catalog: &Catalog, device: &str, previous: Option<&Value>) -> (Value, Option<Value>) {
    let targets = catalog.targets();
    let selected = doc.selected();
    let kinds = [("library", "音频库作品"), ("work", "喜欢作品"), ("track", "收藏音轨"),
        ("position", "收听进度"), ("bookmark", "时间标记"), ("playlist", "音轨歌单"), ("worklist", "作品集")];
    let summary: Vec<_> = kinds.iter().map(|(kind, label)| {
        let rows: Vec<_> = selected.iter().filter(|(k,_)|k.starts_with(&format!("{kind}|"))).collect();
        json!({"kind":kind,"label":label,
            "total":rows.iter().filter(|(_,v)|!v.is_null() && **v != Value::Bool(false)).count(),
            "received":rows.iter().filter(|(k,v)|before.get(*k).map(normalized).unwrap_or(Value::Null)!=normalized(v) && doc.records[*k].last().is_some_and(|r|r.device!=device)).count(),
            "pending":rows.iter().filter(|(k,v)| needs_match(k, v, &targets)).count()})
    }).collect();
    let pending: Vec<_> = selected.iter().filter(|(k,v)| needs_match(k, v, &targets))
        .take(50).map(|(k,_)|{
            let target=k.split('|').nth(1).unwrap_or("");
            let label=catalog.names.get(target).cloned().or_else(||doc.online_works.get(target).map(|w|w.title.clone()))
                .or_else(||doc.online_works.values().find_map(|w|w.tracks.get(target).map(|t|format!("{} · {}",w.title,t.path)))).unwrap_or_else(||"尚未匹配的本地内容".into());
            json!({"key":k,"label":label,"kind":k.split('|').next(),"reason":"未找到相同音源，请导入原文件或补全在线作品"})
        }).collect();
    // Check the latest listening event first. A completed or missing track
    // must not make an older chapter look like the current handoff.
    let candidate = doc.records.iter().filter(|(key, _)| key.starts_with("position|"))
        .filter_map(|(key, rows)| Some((key, rows, rows.last()?)))
        .max_by_key(|(key, _, r)| (r.value["updatedMs"].as_i64(), *key))
        .and_then(|(key, rows, r)| {
        let v=&r.value; let time=v["updatedMs"].as_i64().unwrap_or(0);
        if rows.iter().rev().nth(1).is_some_and(|other| other.value["updatedMs"] == v["updatedMs"]) { return None; }
        if r.device==device || v["completed"]==true || v["positionMs"].as_i64().unwrap_or(0)<=0 {return None;}
        let target=key.split('|').nth(1)?;
        let version=catalog.versions.iter().find(|(_,v)|v.as_str()==target)?.0;
        let id = format!("{}:{}:{}", r.device, r.seq, target);
        let old = before.get(key);
        // Keep the notice stable while this pending handoff advances. The action
        // still validates the exact revision so a stale click cannot seek backwards.
        let pending = previous.filter(|p| {
            p["versionId"].as_str() == Some(version) &&
                p["id"].as_str().is_some_and(|s| s.starts_with(&format!("{}:", r.device))) &&
                old.is_some_and(|v| v["updatedMs"] == p["updatedMs"] && v["positionMs"] == p["positionMs"])
        });
        if old.is_some_and(|old| time <= old["updatedMs"].as_i64().unwrap_or(0) || super::protocol::same_position(old, v))
            && pending.is_none_or(|p| p["id"] != id) { return None; }
        let notice = pending.and_then(|p| p["noticeId"].as_str().or_else(|| p["id"].as_str())).unwrap_or(&id);
        Some(json!({"id":id,"noticeId":notice,"versionId":version,
            "title":catalog.names.get(target).map(String::as_str).unwrap_or("同步音轨"),
            "positionMs":v["positionMs"],"updatedMs":time,
            "deviceName":v["deviceName"].as_str().filter(|s|s.chars().count()<=80).unwrap_or("其他设备")}))
    });
    (json!({"summary":summary,"pendingItems":pending}),candidate)
}

impl SyncService {
    pub fn resume_candidate(&self, expected: Option<ProviderId>, id: Option<&str>) -> AppResult<Option<Value>> {
        let provider=self.check_selected(expected)?;
        let value=self.db.get_setting(&provider.setting("device_sync_resume"))?
            .and_then(|s|serde_json::from_str::<Value>(&s).ok()).filter(|v|!v.is_null());
        let Some(value)=value else { return Ok(None) };
        if id.is_some_and(|id|value["id"]!=id) {return Err(fail("收听位置已更新，请重试"));}
        let current = self.db.with_conn(|c| Ok(c.query_row(
            "SELECT p.position_ms,p.updated_at FROM playback_positions p
             WHERE p.version_id=?1 AND p.completed=0
             AND EXISTS(SELECT 1 FROM media_sources s WHERE s.version_id=p.version_id AND s.availability='available')
             AND NOT EXISTS(SELECT 1 FROM playback_positions other WHERE julianday(other.updated_at)>julianday(p.updated_at))",
            [value["versionId"].as_str().unwrap_or("")],
            |r| Ok((r.get::<_,i64>(0)?, r.get::<_,String>(1)?))
        ).optional()?))?;
        if current.is_none_or(|(pos, time)| value["positionMs"] != pos ||
            chrono::DateTime::parse_from_rfc3339(&time).ok().map(|t| t.timestamp_millis()) != value["updatedMs"].as_i64()
        ) { return Ok(None); }
        Ok(Some(value))
    }
    pub fn dismiss_resume(&self, expected:Option<ProviderId>, id:&str)->AppResult<()> {
        let provider=self.check_selected(expected)?;
        let _guard=self.gate.lock();
        let current=self.db.get_setting(&provider.setting("device_sync_resume"))?.and_then(|s|serde_json::from_str::<Value>(&s).ok());
        if current.as_ref().is_some_and(|v|v["id"]==id) {self.db.set_setting(&provider.setting("device_sync_resume"),&codec::to_string(&Value::Null)?)?;}
        Ok(())
    }
}
