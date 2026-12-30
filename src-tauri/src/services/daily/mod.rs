pub mod clock;
pub(crate) mod sync;
mod ranking;
#[cfg(test)]
mod tests;
use crate::{
    db::Database,
    domain::{AppError, AppResult, ErrorCode},
    providers::{AsmrOneProvider, ProviderWork},
};
use chrono::{DateTime, Datelike, Local, Timelike};
pub use ranking::Pick;
use ranking::*;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{BTreeMap, HashMap, HashSet};

pub fn day(t: DateTime<Local>) -> i64 {
    t.date_naive().num_days_from_ce() as i64 - 719163 - i64::from(t.hour() < 6)
}
fn invalid(s: &str) -> AppError {
    AppError::new(ErrorCode::InvalidInput, s)
}
fn changed() -> AppError {
    invalid("推荐已更新，请重新打开每日推荐。")
}
fn read<T: Default + DeserializeOwned>(c: &Connection, name: &str) -> AppResult<T> {
    let s: Option<String> = c
        .query_row(
            "SELECT value FROM daily_documents WHERE name=?1",
            [name],
            |r| r.get(0),
        )
        .optional()?;
    match s {
        None => Ok(T::default()),
        Some(raw) => serde_json::from_str(&raw).map_err(|_| invalid("无法读取每日推荐记录。")),
    }
}
fn write(c: &Connection, name: &str, v: &impl Serialize) -> AppResult<()> {
    c.execute(
        "INSERT OR REPLACE INTO daily_documents VALUES(?1,?2)",
        params![name, json!(v).to_string()],
    )?;
    Ok(())
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Debug)]
#[serde(default, rename_all = "camelCase")]
pub struct Options {
    pub enabled: bool,
    pub count: usize,
    pub explore: usize,
    pub offline: bool,
}
impl Default for Options {
    fn default() -> Self {
        Self {
            enabled: false,
            count: 12,
            explore: 1,
            offline: true,
        }
    }
}
pub fn options(db: &Database) -> AppResult<Options> {
    db.with_conn(|c| read(c, "options"))
}
pub fn configure(db: &Database, opt: &Options, reset: bool) -> AppResult<()> {
    if ![6, 12, 18].contains(&opt.count) || opt.explore > 2 {
        return Err(invalid("推荐设置无效。"));
    }
    db.with_conn(|c|{
        let tx=c.transaction()?;
        let epoch=read::<u64>(&tx,"epoch")?;
        if read::<Options>(&tx,"options")?.offline!=opt.offline {
            tx.execute("DELETE FROM daily_documents WHERE name='offline'",[])?;
        }
        if reset {
            let stamp = sync::next_reset(&tx)?;
            tx.execute_batch("DELETE FROM daily_listening;DELETE FROM daily_documents;")?;
            write(&tx,"syncReset",&stamp)?;
            write(&tx,"seeded",&true)?;
        }else if opt.enabled&&!read::<bool>(&tx,"seeded")?{
            // Group alternative encodings by track. Never backfill a second time on re-enable.
            tx.execute_batch("INSERT OR IGNORE INTO daily_listening
             WITH estimates AS (
                SELECT p.version_id, v.track_id, p.updated_at, p.ever_completed,
                  CASE WHEN coalesce(v.duration_ms,0)<=0 THEN 0 WHEN p.ever_completed THEN v.duration_ms
                       ELSE min(v.duration_ms,p.position_ms) END AS ms
                FROM playback_positions p JOIN track_versions v ON v.id=p.version_id
                WHERE (p.position_ms>0 OR p.ever_completed) AND julianday(p.updated_at) IS NOT NULL
             ), ranked AS (
                SELECT *,row_number() OVER(PARTITION BY track_id ORDER BY ms DESC,updated_at DESC,version_id) AS n,
                    max(ever_completed) OVER(PARTITION BY track_id) AS finished FROM estimates
             )
             SELECT version_id,CAST(julianday(date(updated_at,'localtime','-6 hours'))-2440587.5 AS INTEGER),
                    1,ms,finished FROM ranked WHERE n=1;")?;
            write(&tx,"seeded",&true)?;
        }
        write(&tx,"epoch",&(epoch+1))?;write(&tx,"options",opt)?;tx.commit()?;Ok(())
    })?;
    if reset { db.local_change(crate::db::LocalChange::Edit); }
    Ok(())
}
#[derive(Default, Serialize, Deserialize, Clone)]
struct Feed {
    day: i64,
    scope: String,
    offline: bool,
    items: Vec<Pick>,
    reserve: Vec<Pick>,
}
impl Feed {
    fn key(offline: bool) -> &'static str {
        if offline {
            "offline"
        } else {
            "online"
        }
    }
    fn current(&self, day: i64, scope: &str) -> bool {
        self.day == day && self.scope == scope
    }
    fn show(&self) -> Value {
        json!({"day":self.day,"scope":self.scope,"items":self.items,"offline":self.offline})
    }
    fn filter(&mut self, blocked: &HashSet<String>, negative: &[Feedback]) {
        let allowed =
            |p: &Pick| !blocked.contains(&p.key) && !negative.iter().any(|f| f.item.key == p.key);
        self.items.retain(allowed);
        self.reserve.retain(allowed)
    }
}
fn identity(code: Option<&str>, source: Option<&str>, local: &str) -> String {
    code.filter(|s| !s.trim().is_empty())
        .map(|s| s.trim().to_ascii_uppercase())
        .or_else(|| source.map(|s| format!("asmr:{s}")))
        .unwrap_or_else(|| format!("local:{local}"))
}
// One dictionary per active source. A translated spelling and the original
// tag name resolve through the same provider ID.
#[derive(Default, Serialize, Deserialize)]
struct TagIndex {
    scope: String,
    day: i64,
    rows: BTreeMap<String, (String, String)>,
    #[serde(skip)]
    ids: HashMap<String, String>,
}
impl TagIndex {
    fn build(&mut self) {
        for (id, (raw, label)) in &self.rows {
            for alias in tags(vec![raw.clone(), label.clone()]) {
                self.ids.entry(alias).or_insert_with(|| id.clone());
            }
        }
    }
    fn raw(&self, key: &str) -> String {
        self.ids
            .get(key)
            .and_then(|id| self.rows.get(id))
            .map(|(raw, _)| raw.clone())
            .unwrap_or_else(|| key.to_string())
    }
    fn names(&self, list: Vec<String>) -> Vec<String> {
        tags(
            tags(list)
                .into_iter()
                .map(|key| {
                    self.ids
                        .get(&key)
                        .and_then(|id| self.rows.get(id))
                        .map(|(_, label)| label.clone())
                        .unwrap_or(key)
                })
                .collect(),
        )
    }
    fn load(db: &Database, scope: &str) -> AppResult<Self> {
        let mut index: Self = db.with_conn(|c| read(c, "tag-index"))?;
        if index.scope != scope {
            return Ok(Self::default());
        }
        index.build();
        Ok(index)
    }
}
fn catalogue(db: &Database, adult: bool, today: i64, index: &TagIndex) -> AppResult<Profile> {
    let (ids,signals,positions,marks,local,scores)=db.with_conn(|c|{
        let mut ids=Vec::new();
        for row in c.prepare("SELECT id FROM works")?.query_map([],|r|r.get::<_,String>(0))?{ids.push(row?)}
        let mut signals=Vec::new();
        for row in c.prepare("SELECT t.work_id,d.day,d.estimated,sum(d.elapsed_ms),max(d.finished) FROM daily_listening d
         JOIN track_versions v ON d.version_id=v.id JOIN tracks t ON t.id=v.track_id GROUP BY t.work_id,d.day,d.estimated")?
         .query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,i64>(1)?,r.get::<_,bool>(2)?,r.get::<_,i64>(3)?,r.get::<_,bool>(4)?)))?{signals.push(row?)}
        sync::append_remote_history(c, &mut signals)?;
        let set=|sql:&str|->AppResult<HashSet<String>>{
            let mut stmt=c.prepare(sql)?;
            let out=stmt.query_map([],|r|r.get(0))?.collect::<Result<_,_>>()?; Ok(out)
        };
        let positions=set("SELECT DISTINCT t.work_id FROM playback_positions p JOIN track_versions v ON v.id=p.version_id
            JOIN tracks t ON t.id=v.track_id WHERE p.ever_completed OR p.position_ms>=30000")?;
        let local=set("SELECT DISTINCT t.work_id FROM media_sources m JOIN track_versions v ON v.id=m.version_id
            JOIN tracks t ON t.id=v.track_id WHERE m.availability='available' AND m.source_kind IN ('local_imported','local_downloaded') AND v.association_state='confirmed'")?;
        let marks=c.prepare("SELECT work_id,listened FROM work_listening_marks")?.query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,bool>(1)?)))?.collect::<Result<HashMap<_,_>,_>>()?;
        let scores=c.prepare("SELECT work_id,json_extract(raw_metadata_json,'$.rate_average_2dp') FROM work_sources
            WHERE provider='asmr_one' AND json_valid(raw_metadata_json)")?.query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,f64>(1).ok())))?.collect::<Result<HashMap<_,_>,_>>()?;
        Ok((ids,signals,positions,marks,local,scores))
    })?;
    let mut profile = Profile::default();
    let mut works = HashMap::new();
    for w in db.playlist_work_summaries(&ids)? {
        let key = identity(w.rj_code.as_deref(), w.source_work_id.as_deref(), &w.id);
        if !adult && w.nsfw {
            profile.blocked.insert(key);
            continue;
        }
        if w.is_favorite {
            profile.favorites.insert(key.clone());
        }
        if positions.contains(&w.id) {
            profile.heard.insert(key.clone());
        }
        let p = Pick {
            key,
            title: w.title,
            tags: index.names(w.tags),
            circle: w.circle_name,
            voices: w.voice_actors,
            cover: w.cover_ref,
            score: scores.get(&w.id).copied().flatten(),
            work_id: Some(w.id.clone()),
            source_id: None,
            adult: w.nsfw,
            favorite: w.is_favorite,
            why: String::new(),
        };
        if local.contains(&w.id) {
            profile.local.push(p.clone());
        }
        works.insert(w.id, p);
    }
    let mut groups = BTreeMap::new();
    let mut totals = HashMap::new();
    for (id, date, estimated, ms, finished) in signals {
        if let Some(p) = works.get(&id) {
            let (item, s) = groups
                .entry((&p.key, date, estimated))
                .or_insert((p, Signal::default()));
            s.ms += ms;
            s.finished |= finished;
            if p.favorite {
                *item = p;
            }
        }
    }
    for ((key, date, estimated), (p, s)) in &groups {
        if *estimated && groups.contains_key(&(*key,*date,false)) { continue; }
        let total = totals.entry(*key).or_insert(0i64);
        *total += s.ms;
        if *total >= 30000 || s.finished {
            profile.heard.insert(p.key.clone());
        }
        if !profile.blocked.contains(&p.key) {
            profile.learn(p, s, today - date, *estimated);
        }
    }
    for (id, heard) in marks {
        if let Some(p) = works.get(&id) {
            if heard {
                profile.heard.insert(p.key.clone());
            } else {
                profile.heard.remove(&p.key);
            }
        }
    }
    Ok(profile)
}
fn from_online(p: ProviderWork, index: &TagIndex) -> Pick {
    Pick {
        key: identity(p.rj_code.as_deref(), Some(&p.source_work_id), ""),
        source_id: Some(p.source_work_id),
        title: p.title,
        tags: index.names(p.tags),
        circle: p.circle_name,
        voices: p.voice_actors,
        cover: p.cover_url,
        score: p.rate_average_2dp,
        adult: p.nsfw,
        ..Default::default()
    }
}

fn feedback(c: &Connection) -> AppResult<Vec<Feedback>> {
    read(c, "feedback")
}
fn save_feed(c: &Connection, feed: &Feed) -> AppResult<()> {
    let mut seen: HashMap<String, i64> = read(c, "seen")?;
    seen.retain(|_, d| *d >= feed.day - 30);
    for item in &feed.items {
        seen.insert(item.key.clone(), feed.day);
    }
    write(c, "seen", &seen)?;
    write(c, Feed::key(feed.offline), feed)
}
pub fn settings(db: &Database, provider: &AsmrOneProvider) -> AppResult<Value> {
    let index = TagIndex::load(db, &provider.daily_scope().0)?;
    let profile = catalogue(db, provider.nsfw_enabled(), day(Local::now()), &index)?;
    let mut negative = db.with_conn(|c| feedback(c))?;
    negative.retain(|f| {
        (provider.nsfw_enabled() || !f.item.adult) && !profile.blocked.contains(&f.item.key)
    });
    Ok(json!({
        "options": options(db)?,
        "tags": profile.top(false).into_iter().take(15).collect::<Vec<_>>(),
        "feedback": negative
    }))
}
fn guard(
    db: &Database,
    provider: &AsmrOneProvider,
    scope: &(String, u64),
    epoch: u64,
    today: i64,
) -> AppResult<()> {
    if provider.daily_scope() != *scope
        || day(Local::now()) != today
        || db.with_conn(|c| read::<u64>(c, "epoch"))? != epoch
    {
        return Err(changed());
    }
    Ok(())
}
static GENERATE: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
pub async fn generate(
    db: &Database,
    provider: &AsmrOneProvider,
    offline: bool,
) -> AppResult<Value> {
    let _lock = GENERATE.lock().await;
    let scope = provider.daily_scope();
    let today = day(Local::now());
    let (opt, epoch, negative, seen, online, local) = db.with_conn(|c| {
        Ok((
            read::<Options>(c, "options")?,
            read::<u64>(c, "epoch")?,
            feedback(c)?,
            read::<HashMap<String, i64>>(c, "seen")?,
            read::<Feed>(c, "online")?,
            read::<Feed>(c, "offline")?,
        ))
    })?;
    if !opt.enabled {
        return Err(invalid("每日推荐已关闭。"));
    }
    let mut index = TagIndex::load(db, &scope.0)?;
    let mut profile = catalogue(db, provider.nsfw_enabled(), today, &index)?;
    let mut offline = offline;
    let mut candidates = Vec::new();
    let live = online.current(today, &scope.0);
    if !offline && !live {
        let mut limited = false;
        if !profile.weights.is_empty() && (index.rows.is_empty() || today - index.day >= 7) {
            guard(db, provider, &scope, epoch, today)?;
            let labels =
                tokio::time::timeout(std::time::Duration::from_secs(4), provider.daily_tags())
                    .await;
            limited = matches!(&labels,Ok(Err(e)) if e.code==ErrorCode::RateLimited);
            if let Ok(Ok(labels)) = labels {
                index = TagIndex {
                    scope: scope.0.clone(),
                    day: today,
                    rows: labels
                        .into_iter()
                        .map(|t| (t.id, (t.name, t.label)))
                        .collect(),
                    ..Default::default()
                };
                index.build();
                guard(db, provider, &scope, epoch, today)?;
                db.with_conn(|c| {
                    if read::<u64>(c, "epoch")? != epoch {
                        return Err(changed());
                    }
                    write(c, "tag-index", &index)
                })?;
                profile = catalogue(db, provider.nsfw_enabled(), today, &index)?;
            }
        }
        let mut top = profile.top(false);
        let recent = profile.top(true);
        let popular = top.iter().take(3).cloned().collect::<HashSet<_>>();
        top.truncate(3);
        top.extend(recent.into_iter().filter(|t| !popular.contains(t)).take(2));
        let top = top.iter().map(|name| index.raw(name)).collect::<Vec<_>>();
        let mut queries = vec![
            (String::new(), 1, "rate_average_2dp"),
            (String::new(), 1, "release"),
            (String::new(), 1, "popular"),
        ];
        for page in 1..=3 {
            if top.is_empty() {
                if page > 1 {
                    for order in ["popular", "rate_average_2dp", "release"] {
                        queries.push((String::new(), page, order));
                    }
                }
            } else {
                for tag in &top {
                    queries.push((
                        tag.clone(),
                        page,
                        if page == 1 { "dl_count" } else { "release" },
                    ));
                }
            }
        }
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(15);
        for (tag, page, order) in queries.into_iter().take(if limited { 0 } else { 12 }) {
            guard(db, provider, &scope, epoch, today)?;
            match tokio::time::timeout_at(deadline, provider.daily_page(&tag, page, order)).await {
                Ok(Ok(page)) => {
                    for work in page
                        .items
                        .into_iter()
                        .filter(|w| provider.nsfw_enabled() || !w.nsfw)
                    {
                        let pick = from_online(work, &index);
                        if tag.is_empty() {
                            profile.note_chart(order, &pick.key);
                        }
                        candidates.push(pick);
                    }
                }
                Ok(Err(e)) if e.code == ErrorCode::InvalidInput => continue,
                _ => break,
            }
            if candidates.len() >= 144 {
                break;
            }
        }
        offline = candidates.is_empty();
    }
    guard(db, provider, &scope, epoch, today)?;
    let mut cached = if offline { local } else { online.clone() };
    let available: HashMap<_, _> = profile
        .local
        .iter()
        .map(|p| (p.key.clone(), p.clone()))
        .collect();
    if offline {
        cached.items.retain(|p| available.contains_key(&p.key));
        cached.reserve.retain(|p| available.contains_key(&p.key));
    }
    if cached.current(today, &scope.0) && (!offline || !cached.items.is_empty()) {
        for p in &mut cached.items {
            p.favorite = profile.favorites.contains(&p.key);
        }
        cached.filter(&profile.blocked, &negative);
        return Ok(cached.show());
    }
    let mut pinned = Vec::new();
    if offline {
        if live {
            pinned = online
                .items
                .iter()
                .filter_map(|p| {
                    let mut item = available.get(&p.key)?.clone();
                    item.why = p.why.clone();
                    Some(item)
                })
                .collect();
        }
        if opt.offline {
            candidates = std::mem::take(&mut profile.local)
        } else if pinned.is_empty() {
            return Err(invalid("无法连接在线来源。可重试或在设置中开启离线补充。"));
        }
    }
    for p in &mut candidates {
        p.favorite = profile.favorites.contains(&p.key);
    }
    pinned.retain(|p| {
        !profile.blocked.contains(&p.key) && !negative.iter().any(|n| n.item.key == p.key)
    });
    let mut ranked = rank(
        candidates,
        &profile,
        &negative,
        &seen,
        today,
        opt.count,
        opt.explore,
    );
    ranked.retain(|p| !pinned.iter().any(|x| x.key == p.key));
    pinned.extend(ranked);
    let reserve = pinned.split_off(opt.count.min(pinned.len()));
    let mut feed = Feed {
        items: pinned,
        reserve,
        day: today,
        scope: scope.0.clone(),
        offline,
    };
    feed.filter(&profile.blocked, &negative);
    guard(db, provider, &scope, epoch, today)?;
    db.with_conn(|c| {
        let tx = c.transaction()?;
        if read::<u64>(&tx, "epoch")? != epoch {
            return Err(changed());
        }
        if !feed.items.is_empty() {
            save_feed(&tx, &feed)?;
        }
        tx.commit()?;
        Ok(())
    })?;
    Ok(feed.show())
}
pub fn act(
    db: &Database,
    provider: &AsmrOneProvider,
    action: &str,
    args: &Value,
) -> AppResult<Value> {
    let key = args["key"].as_str().unwrap_or("");
    let offline = args["offline"].as_bool().unwrap_or(false);
    let scope = provider.daily_scope().0;
    let today = day(Local::now());
    let profile = catalogue(
        db,
        provider.nsfw_enabled(),
        today,
        &TagIndex::load(db, &scope)?,
    )?;
    db.with_conn(|c| {
        let tx = c.transaction()?;
        let mut negative = feedback(&tx)?;
        let mut feed = read::<Feed>(&tx, Feed::key(offline))?;
        if action != "restore"
            && (!read::<Options>(&tx, "options")?.enabled
                || !feed.current(today, &scope)
                || args["scope"] != scope
                || args["day"] != today)
        {
            return Err(changed());
        }
        feed.filter(&profile.blocked, &negative);
        for p in feed.items.iter_mut().chain(&mut feed.reserve) {
            p.favorite = profile.favorites.contains(&p.key);
        }
        if offline {
            feed.reserve
                .retain(|p| profile.local.iter().any(|l| l.key == p.key));
        }
        match action {
            "reject" => {
                let index = feed
                    .items
                    .iter()
                    .position(|p| p.key == key)
                    .ok_or_else(changed)?;
                let item = feed.items.remove(index);
                feed.reserve.retain(|p| !profile.heard.contains(&p.key));
                let replacement = if feed.reserve.is_empty() {
                    None
                } else {
                    let p = feed.reserve.remove(0);
                    let key = p.key.clone();
                    feed.items.insert(index, p);
                    Some(key)
                };
                negative.insert(
                    0,
                    Feedback {
                        item,
                        day: today,
                        kind: "work".into(),
                        value: String::new(),
                        index,
                        replacement,
                        offline,
                        scope,
                    },
                );
            }
            "reason" => {
                let f = negative
                    .iter_mut()
                    .find(|f| f.item.key == key && f.day == today && f.scope == scope)
                    .ok_or_else(changed)?;
                f.kind = args["kind"].as_str().unwrap_or("").into();
                f.value = args["value"].as_str().unwrap_or("").into();
                if !f.valid() || f.value.len() > 1024 {
                    return Err(invalid("请选择这部作品的标签、声优或社团。"));
                }
            }
            "undo" | "restore" => {
                let pos = negative
                    .iter()
                    .position(|f| f.item.key == key)
                    .ok_or_else(changed)?;
                let f = negative.remove(pos);
                if action == "undo"
                    && f.scope == scope
                    && f.day == today
                    && offline == f.offline
                    && !profile.blocked.contains(key)
                {
                    if let Some(i) = feed
                        .items
                        .iter()
                        .position(|p| Some(&p.key) == f.replacement.as_ref())
                    {
                        feed.reserve.insert(0, feed.items.remove(i));
                    }
                    feed.items.insert(f.index.min(feed.items.len()), f.item);
                }
            }
            _ => return Err(invalid("未知的每日推荐操作。")),
        }
        if action != "restore" {
            save_feed(&tx, &feed)?;
        }
        write(&tx, "feedback", &negative)?;
        sync::mark_feedback(&tx, key)?;
        write(&tx, "epoch", &(read::<u64>(&tx, "epoch")? + 1))?;
        tx.commit()?;
        Ok(if action == "restore" {
            Value::Null
        } else {
            feed.show()
        })
    }).inspect(|_| db.local_change(crate::db::LocalChange::Edit))
}
pub fn selected(db: &Database, provider: &AsmrOneProvider, args: &Value) -> AppResult<Vec<Pick>> {
    let scope = provider.daily_scope().0;
    let offline = args["offline"].as_bool().unwrap_or(false);
    let index = TagIndex::load(db, &provider.daily_scope().0)?;
    let profile = catalogue(db, provider.nsfw_enabled(), day(Local::now()), &index)?;
    db.with_conn(|c| {
        let mut feed: Feed = read(c, Feed::key(offline))?;
        if !read::<Options>(c, "options")?.enabled
            || feed.scope != scope
            || args["scope"] != scope
            || args["day"] != feed.day
        {
            return Err(changed());
        }
        feed.filter(&profile.blocked, &feedback(c)?);
        if let Some(key) = args["key"].as_str() {
            feed.items.retain(|p| p.key == key)
        }
        if feed.items.is_empty() {
            return Err(changed());
        }
        Ok(feed.items)
    })
}
