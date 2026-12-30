pub mod automatic;
mod catalog;
mod conflicts;
pub use conflicts::{ConflictDecision, ConflictMode};
mod insights;
mod playlist_sync;
pub(crate) mod codec;
mod github_auth;
mod http;
mod source_enrichment;
mod oauth;
pub mod providers;
use providers::ProviderId;
pub mod protocol;
#[cfg(test)]
mod tests;
use crate::{
    db::Database,
    domain::{AppError, AppResult, ErrorCode},
};
use parking_lot::Mutex;
use protocol::Document;
use serde::Serialize;
use serde_json::{json, Value};
use std::sync::{atomic::Ordering, Arc};
use tauri::Emitter;
pub(super) fn fail(s: impl Into<String>) -> AppError {
    AppError::new(ErrorCode::InvalidInput, s.into())
}

enum Resolution<'a> {
    One(&'a str, &'a str, u64),
    All,
    Sync(bool, &'a std::cell::Cell<bool>),
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    pub details: Value,
    pub resume: Option<Value>,
    pub phase: String,
    pub provider: ProviderId,
    pub configured: bool,
    pub connected: bool,
    pub auto_policy: automatic::AutoPolicy,
    pub auto_error: Option<String>,
    pub records: usize,
    pub pending: usize,
    pub conflicts: Vec<Value>,
    pub conflict_mode: ConflictMode,
    pub conflict_prompt: Option<String>,
    pub last_sync: Option<String>,
    pub metadata_pending: usize,
    pub metadata_error: Option<String>,
}
#[derive(Clone)]
pub struct SyncService {
    journal_summary: Arc<Mutex<Option<(usize, Vec<Value>)>>>,
    phase: Arc<Mutex<String>>,
    app: Arc<Mutex<Option<tauri::AppHandle>>>,
    db: Database,
    gate: Arc<Mutex<()>>,
    run_gate: Arc<Mutex<()>>,
    github_challenge: Arc<Mutex<Option<github_auth::Challenge>>>,
    github_cancel: Arc<std::sync::atomic::AtomicBool>,
    auto_attempt: Arc<std::sync::atomic::AtomicI64>,
    changes: Arc<automatic::Schedule>,
    supabase_watch: Arc<Mutex<Option<Arc<providers::supabase::Watch>>>>,
    metadata_job: Arc<Mutex<source_enrichment::MetadataJob>>,
    source:crate::providers::AsmrOneProvider,
}
impl SyncService {
    pub fn new(db: Database) -> Self {
        let source=crate::providers::AsmrOneProvider::new(db.clone());
        Self::with_source(db,source)
    }
    pub fn with_source(db:Database, source:crate::providers::AsmrOneProvider)->Self {
        // Remove the retired provider's local credential once per installation.
        if db
            .get_setting("device_sync_retired_credential_removed")
            .ok()
            .flatten()
            .is_none()
        {
            let profile = catalog::hash(db.data_dir.to_string_lossy().as_bytes());
            if matches!(
                keyring::Entry::new("ASMRPlayer.GoogleDrive", &profile)
                    .and_then(|entry| entry.delete_credential()),
                Ok(()) | Err(keyring::Error::NoEntry)
            ) {
                let _ = db.set_setting("device_sync_retired_credential_removed", "true");
            }
        }
        Self {
            journal_summary: Default::default(),
            phase: Default::default(),
            db,
            source,
            app: Default::default(),
            gate: Default::default(),
            run_gate: Default::default(),
            github_challenge: Default::default(),
            github_cancel: Default::default(),
            auto_attempt: Default::default(),
            changes: Default::default(),
            supabase_watch: Default::default(),
            metadata_job: Default::default(),
        }
    }
    pub fn attach_app_handle(&self, app: tauri::AppHandle) {
        let _ = providers::supabase::APP.set(app.clone());
        *self.app.lock() = Some(app);
    }
    fn selected(&self) -> AppResult<ProviderId> {
        self.db
            .get_setting("device_sync_provider")?
            .filter(|s| s != "\"google\"")
            .map(|s| codec::from_str(&s))
            .transpose()
            .map(|v| v.unwrap_or_default())
    }
    fn check_selected(&self, expected: Option<ProviderId>) -> AppResult<ProviderId> {
        let id = self.selected()?;
        if expected.is_some_and(|v| v != id) {
            return Err(fail("存储方式已切换，请重试"));
        }
        Ok(id)
    }
    fn entry(&self, id: ProviderId) -> AppResult<keyring::Entry> {
        id.credential(&catalog::hash(
            self.db.data_dir.to_string_lossy().as_bytes(),
        ))
    }
    pub fn select(&self, id: ProviderId) -> AppResult<Status> {
        let _guard = self
            .run_gate
            .try_lock()
            .ok_or_else(|| fail("同步或授权正在进行"))?;
        self.db
            .set_setting("device_sync_provider", &codec::to_string(&id)?)?;
        self.supabase_watch.lock().take();
        self.changes.reset(self.auto_policy(id)?);
        self.auto_attempt
            .store(chrono::Utc::now().timestamp(), Ordering::Relaxed);
        self.status()
    }
    pub fn github_start(&self) -> AppResult<String> {
        let _guard = self
            .run_gate
            .try_lock()
            .ok_or_else(|| fail("同步或授权正在进行"))?;
        self.check_selected(Some(ProviderId::Github))?;
        let challenge = github_auth::begin()?;
        let code = challenge.code.clone();
        *self.github_challenge.lock() = Some(challenge);
        self.github_cancel.store(false, Ordering::Relaxed);
        Ok(code)
    }
    pub fn github_cancel(&self) {
        self.github_cancel.store(true, Ordering::Relaxed);
        self.github_challenge.lock().take();
    }
    pub fn login(&self, expected: Option<ProviderId>, input: &Value) -> AppResult<Status> {
        let _guard = self
            .run_gate
            .try_lock()
            .ok_or_else(|| fail("同步或授权正在进行"))?;
        let id = self.check_selected(expected)?;
        self.supabase_watch.lock().take();
        if id == ProviderId::Github && input["device"].as_bool() == Some(true) {
            let pending = self
                .github_challenge
                .lock()
                .take()
                .ok_or_else(|| fail("请重新申请 GitHub 授权码"))?;
            let stored = github_auth::finish(pending, &self.github_cancel)?;
            if self.github_cancel.load(Ordering::Relaxed) {
                return Err(fail("已取消 GitHub 登录"));
            }
            self.entry(id)?
                .set_password(&stored)
                .map_err(|_| fail("无法保存 GitHub 登录"))?;
        } else {
            id.provider().login(&self.entry(id)?, input)?;
        }
        self.db
            .set_setting("device_sync_provider", &codec::to_string(&id)?)?;
        self.auto_attempt
            .store(chrono::Utc::now().timestamp(), Ordering::Relaxed);
        if self
            .db
            .get_setting(&id.setting("device_sync_auto"))?
            .is_none()
        {
            let policy = automatic::AutoPolicy {
                periodic: true,
                ..Default::default()
            };
            self.db
                .set_setting(&id.setting("device_sync_auto"), &codec::to_string(&policy)?)?;
        }
        self.changes.reset(self.auto_policy(id)?);
        self.status()
    }
    pub fn logout(&self, expected: Option<ProviderId>) -> AppResult<Status> {
        let _operation = self
            .run_gate
            .try_lock()
            .ok_or_else(|| fail("同步或授权正在进行"))?;
        let id = self.check_selected(expected)?;
        id.provider().logout(&self.entry(id)?)?;
        self.clear_conflict_choice(id)?;
        self.supabase_watch.lock().take();
        self.changes.reset(automatic::AutoPolicy::default());
        self.db.set_setting(&id.setting("device_sync_resume"),"null")?;
        self.status()
    }
    // Both the shell and the settings page poll status. Only exchange_local
    // updates the journal, so keep just its counts and actionable conflicts.
    fn journal_summary(&self) -> AppResult<(usize, Vec<Value>)> {
        let mut summary = self.journal_summary.lock();
        if let Some(value) = summary.as_ref() { return Ok(value.clone()); }
        let j = self.db.with_conn(|c| catalog::read_journal(c))?;
        let mut conflicting = j.doc.records.iter()
            .filter_map(|(key, rows)| protocol::conflict_choices(key, rows).map(|choices| (key, choices)))
            .peekable();
        let names: std::collections::BTreeMap<String, String> = if conflicting.peek().is_some() {
            self.db.get_setting("device_sync_names")?
                .and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default()
        } else { Default::default() };
        let conflicts: Vec<Value> = conflicting
            .map(|(k, r)| json!({"key":k,"label":names.get(k.split('|').nth(1).unwrap_or("")).map(String::as_str).unwrap_or("尚未匹配的内容"),"choices":r}))
            .collect();
        let value = (j.doc.records.len(), conflicts);
        *summary = Some(value.clone());
        Ok(value)
    }
    pub fn status(&self) -> AppResult<Status> {
        let (records, conflicts) = self.journal_summary()?;
        let pending = self
            .db
            .get_setting("device_sync_pending")?
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        let id = self.selected()?;
        let (configured, connected) = id.provider().get_status(&self.entry(id)?)?;
        let handling = self.conflict_handling(id)?;
        Ok(Status {
            details: self.db.get_setting(&id.setting("device_sync_details"))?.and_then(|s|serde_json::from_str(&s).ok()).unwrap_or(json!({"summary":[],"pendingItems":[]})),
            resume: if connected { self.resume_candidate(Some(id), None)? } else { None },
            phase: self.phase.lock().clone(),
            provider: id,
            configured,
            connected,
            auto_policy: self.auto_policy(id)?,
            auto_error: self.db.get_setting(&id.setting("device_sync_auto_error"))?,
            records,
            pending,
            conflict_mode: handling.mode,
            conflict_prompt: if conflicts.is_empty() { None } else { handling.prompt },
            conflicts,
            last_sync: self.db.get_setting(&id.setting("device_sync_last"))?,
            metadata_pending:self.db.get_setting("device_sync_metadata_pending")?.and_then(|s|s.parse().ok()).unwrap_or(0),
            metadata_error:self.db.get_setting("device_sync_metadata_error")?,
        })
    }
    fn exchange_local(
        &self,
        incoming: Option<&Document>,
        resolve: Option<Resolution<'_>>,
    ) -> AppResult<Document> {
        self.exchange_with_device(incoming, resolve).map(|(_, doc)| doc)
    }
    fn exchange_with_device(
        &self,
        incoming: Option<&Document>,
        resolve: Option<Resolution<'_>>,
    ) -> AppResult<(String, Document)> {
        let _guard = self.gate.lock();
        let mut catalog = catalog::Catalog::load(&self.db)?;
        let provider=self.selected()?;
        let (doc, daily_changed) = self.db.with_conn(|c| {
            let tx = c.transaction()?;
            let mut j = catalog::read_journal(&tx)?;
            catalog.use_verified_keys(&j.doc);
            j.doc.daily.capture(&tx, &j.device, &catalog.versions, &catalog.works)?;
            let before = catalog.snapshot(&tx)?;
            j.capture(&before, &catalog.targets());
            for (key,rows) in &mut j.doc.records { if key.starts_with("position|") { for row in rows.iter_mut().filter(|r|r.device==j.device) { row.value["deviceName"]=json!("Windows 电脑"); } } }
            catalog.describe_likes(&tx,&mut j.doc)?;
            if let Some(doc)=incoming {j.doc.merge(doc).map_err(fail)?;}
            match resolve {
                Some(Resolution::All) => j.merge_all_conflicts(),
                Some(Resolution::Sync(automatic, changed)) => changed.set(j.merge_conflicts(automatic)),
                Some(Resolution::One(key, device, seq)) => {
                    let chosen = j.doc.records.get(key)
                        .and_then(|rows| protocol::conflict_choices(key, rows))
                        .and_then(|choices| choices.into_iter().find(|r| r.device == device && r.seq == seq))
                        .ok_or_else(|| fail("记录已变化，请重新同步后选择"))?;
                    j.edit(key.into(), chosen.value.clone());
                }
                None => {}
            }
            j.doc.validate().map_err(fail)?;
            let selected = j.doc.selected();
            catalog.restore_likes(&tx, &j.doc, &selected)?;
            catalog.apply(&tx, &selected, &before)?;
            let daily_changed = j.doc.daily.apply(&tx, &j.device, &catalog.versions, &catalog.works, &catalog.names)?;
            j.baseline = catalog.snapshot(&tx)?;
            let targets=catalog.targets();
            let pending = selected.iter().filter(|(k, v)| insights::needs_match(k, v, &targets)).count()
                + playlist_sync::referenced(&selected).difference(&targets).count();
            for (key,value) in selected.iter().filter(|(key,_)|key.starts_with("playlist|")||key.starts_with("worklist|")){if let Some(name)=value["name"].as_str(){catalog.names.insert(key.split('|').nth(1).unwrap_or("").into(),format!("歌单 · {name}"));}}
            tx.execute("INSERT INTO app_settings(key,value_json,updated_at) VALUES('device_sync_pending',?1,'') ON CONFLICT(key) DO UPDATE SET value_json=excluded.value_json",[pending.to_string()])?;
            tx.execute("INSERT INTO app_settings(key,value_json,updated_at) VALUES('device_sync_names',?1,'') ON CONFLICT(key) DO UPDATE SET value_json=excluded.value_json",[codec::to_string(&catalog.names)?])?;
            if incoming.is_some() || resolve.is_some() {
                let key = provider.setting("device_sync_resume");
                let previous = tx.query_row("SELECT (SELECT value_json FROM app_settings WHERE key=?1)", [&key],
                    |r| r.get::<_, Option<String>>(0))?.and_then(|s| serde_json::from_str::<Value>(&s).ok());
                let (details,resume)=insights::describe(&j.doc,&before,&catalog,&j.device,previous.as_ref());
                tx.execute("INSERT INTO app_settings(key,value_json,updated_at) VALUES(?1,?2,'') ON CONFLICT(key) DO UPDATE SET value_json=excluded.value_json",rusqlite::params![provider.setting("device_sync_details"),codec::to_string(&details)?])?;
                tx.execute("INSERT INTO app_settings(key,value_json,updated_at) VALUES(?1,?2,'') ON CONFLICT(key) DO UPDATE SET value_json=excluded.value_json",rusqlite::params![key,codec::to_string(&resume)?])?;
            }
            catalog::save_journal(&tx,&j)?;
            tx.commit()?;
            if daily_changed.reset {
                self.db.daily_clock_epoch.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            }
            Ok(((j.device, j.doc), daily_changed))
        })?;
        self.journal_summary.lock().take();
        if let Some(app) = self.app.lock().as_ref() {
            if incoming.is_some() || resolve.is_some() {
                let _ = app.emit("library:affinity", "");
            }
            if daily_changed.feedback || daily_changed.history {
                let _ = app.emit("daily:synced", daily_changed.feedback);
            }
        }
        Ok(doc)
    }
    pub fn resolve(&self, key: &str, device: &str, seq: u64) -> AppResult<Status> {
        self.resolve_locked(None, Resolution::One(key, device, seq))
    }
    fn resolve_locked(&self, expected: Option<ProviderId>, resolution: Resolution<'_>) -> AppResult<Status> {
        let _operation = self.run_gate.try_lock().ok_or_else(|| fail("同步正在进行"))?;
        self.check_selected(expected)?;
        self.exchange_local(None, Some(resolution))?;
        self.db.local_change(crate::db::LocalChange::Edit);
        self.status()
    }
    pub fn run(&self, expected: Option<ProviderId>) -> AppResult<Status> {
        let _operation = self
            .run_gate
            .try_lock()
            .ok_or_else(|| fail("同步正在进行"))?;
        self.run_locked(expected)
    }
    // Manual and automatic runs share the same gate and snapshot boundary.
    fn run_locked(&self, expected: Option<ProviderId>) -> AppResult<Status> {
        let id = self.check_selected(expected)?;
        let batch = self.changes.take();
        let result: AppResult<()>=(|| {
        *self.phase.lock()="正在读取凭据".into();
        self.auto_attempt.store(chrono::Utc::now().timestamp(), Ordering::Relaxed);
        self.db
            .set_setting("device_sync_provider", &codec::to_string(&id)?)?;
        let provider = id.provider();
        let client = http::client()?;
        let cached = self.supabase_watch.lock().clone().filter(|watch| {
            id == ProviderId::Supabase && batch.is_some() && !watch.expired(chrono::Utc::now().timestamp())
        });
        let access = match &cached {
            Some(watch) => watch.token(),
            None => provider.access_token(&client, &self.entry(id)?)?,
        };
        *self.phase.lock()="正在整理本机数据".into();
        let (device, mut merged) = self.exchange_with_device(None, None)?;
        let mode = self.conflict_handling(id)?.mode;
        let prepare = |doc: &mut Document| self.prepare_upload(doc, mode);
        *self.phase.lock()="正在上传与拉取".into();
        let watch = if id == ProviderId::Supabase && self.auto_policy(id)?.periodic {
            let watch = if let Some(prev) = cached.filter(|v| v.matches_device(&device)) {
                match prev.changes()? {
                    Some((next, incoming)) => {
                        merged.merge(&incoming).map_err(fail)?;
                        Arc::new(next)
                    }
                    None => prev,
                }
            } else {
                Arc::new(providers::supabase::Watch::download(&access, &device, &mut merged)?)
            };
            prepare(&mut merged)?;
            provider.upload_sync_data(&client, &access, &device, &merged, None)?;
            Some(watch)
        } else {
            provider.exchange_sync_data(&client, &access, &device, &mut merged, &prepare)?;
            None
        };
        *self.phase.lock()="正在应用同步数据".into();
        self.finish_incoming(id, &merged, mode)?;
        *self.supabase_watch.lock() = watch;
        self.schedule_source_information();
        self.db
            .set_setting(&id.setting("device_sync_auto_error"), "")?;
        self.db.set_setting(
            &id.setting("device_sync_last"),
            &chrono::Utc::now().to_rfc3339(),
        )?;
        Ok(())
        })();
        self.phase.lock().clear();
        if let Err(ref error) = result {
            self.supabase_watch.lock().take();
            self.changes.retry(batch);
            let _ = self.db.set_setting(&id.setting("device_sync_auto_error"), &error.message);
        }
        result?;
        self.status()
    }
}
