use super::ProviderId;
use super::{codec, fail, SyncService};
use crate::{db::LocalChange, domain::AppResult};
use parking_lot::{Condvar, Mutex};
use serde::{Deserialize, Serialize};
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, Instant};

const EDIT_WINDOW: Duration = Duration::from_millis(600);
// Local housekeeping only. Supabase uses its own configurable network timer.
const SCHEDULER_TICK: Duration = Duration::from_secs(8);

#[derive(Clone, Copy)]
pub(super) struct Batch {
    due: Instant,
    retries: u8,
    position_since: Option<Instant>,
}

#[derive(Default)]
struct Pending {
    policy: AutoPolicy,
    batch: Option<Batch>,
}

impl Pending {
    // Anchor the deadline to the first change. Continuous playback must
    // never push its deadline forward, and an edit can always bring it forward.
    fn queue(&mut self, due: Instant, retries: u8, position_since: Option<Instant>) -> bool {
        if !self.policy.periodic || self.batch.is_some_and(|b| b.due <= due) {
            return false;
        }
        self.batch = Some(Batch {
            due,
            retries,
            position_since,
        });
        true
    }
}

#[derive(Default)]
pub(super) struct Schedule {
    pending: Mutex<Pending>,
    wake: Condvar,
    peer_wake: Condvar,
}

impl Schedule {
    pub(super) fn reset(&self, policy: AutoPolicy) {
        *self.pending.lock() = Pending {
            policy,
            batch: None,
        };
        self.wake.notify_one();
        self.peer_wake.notify_one();
    }

    fn configure(&self, policy: AutoPolicy) {
        let mut pending = self.pending.lock();
        if !policy.periodic {
            pending.batch = None;
        } else if let Some(batch) = &mut pending.batch {
            if let Some(start) = batch.position_since {
                batch.due = start + policy.position_interval();
            }
        }
        pending.policy = policy;
        self.wake.notify_one();
        self.peer_wake.notify_one();
    }

    fn changed(&self, change: LocalChange) {
        let mut pending = self.pending.lock();
        let now = Instant::now();
        let delay = match change {
            LocalChange::Edit => EDIT_WINDOW,
            LocalChange::Position => pending.policy.position_interval(),
        };
        if pending.queue(
            now + delay,
            0,
            (change == LocalChange::Position).then_some(now),
        ) {
            self.wake.notify_one();
        }
    }

    fn wait(&self) {
        let next_poll = Instant::now() + SCHEDULER_TICK;
        let mut pending = self.pending.lock();
        loop {
            let due = pending.batch.map_or(next_poll, |b| b.due.min(next_poll));
            if self.wake.wait_until(&mut pending, due).timed_out() {
                return;
            }
        }
    }

    // A settings change wakes this wait without forcing an extra network request.
    fn wait_for_peer_check(&self, failures: u32) {
        let mut start = Instant::now();
        let mut pending = self.pending.lock();
        loop {
            if !pending.policy.periodic {
                self.peer_wake.wait(&mut pending);
                start = Instant::now();
                continue;
            }
            let due = start + pending.policy.peer_delay(failures);
            if self.peer_wake.wait_until(&mut pending, due).timed_out() {
                return;
            }
        }
    }

    fn should_sync(&self, interval_elapsed: bool, idle_check: bool) -> bool {
        match self.pending.lock().batch {
            Some(batch) if batch.due <= Instant::now() => true,
            // A short idle interval should not override a longer playback interval.
            Some(_) if idle_check => false,
            _ => interval_elapsed,
        }
    }

    // Only detach the current batch. A new edit during the network
    // exchange belongs to the next snapshot, even when this upload succeeds.
    pub(super) fn take(&self) -> Option<Batch> {
        self.pending.lock().batch.take()
    }

    pub(super) fn retry(&self, batch: Option<Batch>) {
        if let Some(batch) = batch.filter(|b| b.retries < 2) {
            let delay = Duration::from_secs(30 << batch.retries);
            if self
                .pending
                .lock()
                .queue(Instant::now() + delay, batch.retries + 1, None)
            {
                self.wake.notify_one();
            }
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct AutoPolicy {
    pub foreground: bool,
    pub periodic: bool,
    pub interval_minutes: u32,
    pub position_interval_minutes: u32,
    pub peer_interval_seconds: u32,
}
impl Default for AutoPolicy {
    fn default() -> Self {
        Self {
            foreground: false,
            periodic: false,
            interval_minutes: 30,
            position_interval_minutes: 5,
            peer_interval_seconds: 30,
        }
    }
}
impl AutoPolicy {
    fn position_interval(&self) -> Duration {
        Duration::from_secs(self.position_interval_minutes as u64 * 60)
    }

    fn peer_delay(&self, failures: u32) -> Duration {
        let base = Duration::from_secs(self.peer_interval_seconds as u64);
        (base * (1 << failures.min(4))).min((base * 2).max(Duration::from_secs(60)))
    }

    pub fn validate(&self) -> AppResult<()> {
        if ![15, 30, 60, 180, 360].contains(&self.interval_minutes) {
            return Err(fail("请选择 15、30、60、180 或 360 分钟"));
        }
        if ![1, 2, 5, 10, 15, 30].contains(&self.position_interval_minutes) {
            return Err(fail("请选择有效的播放同步间隔"));
        }
        if ![8, 15, 30, 60, 120, 300].contains(&self.peer_interval_seconds) {
            return Err(fail("请选择有效的云端检查间隔"));
        }
        Ok(())
    }
}
impl SyncService {
    pub fn auto_policy(&self, id: ProviderId) -> AppResult<AutoPolicy> {
        Ok(self
            .db
            .get_setting(&id.setting("device_sync_auto"))?
            .and_then(|s| codec::from_str::<AutoPolicy>(&s).ok())
            .filter(|p| p.validate().is_ok())
            .unwrap_or_default())
    }
    pub fn set_auto_policy(
        &self,
        p: AutoPolicy,
        expected: Option<ProviderId>,
    ) -> AppResult<super::Status> {
        let _guard = self
            .run_gate
            .try_lock()
            .ok_or_else(|| fail("同步或授权正在进行"))?;
        let id = self.check_selected(expected)?;
        p.validate()?;
        if p.foreground || p.periodic {
            if !id.provider().get_status(&self.entry(id)?)?.1 {
                return Err(fail("请先绑定当前存储"));
            }
        }
        self.db
            .set_setting(&id.setting("device_sync_auto"), &codec::to_string(&p)?)?;
        self.changes.configure(p.clone());
        if !p.periodic {
            self.supabase_watch.lock().take();
        } else {
            if id == ProviderId::Supabase && self.supabase_watch.lock().is_none() {
                self.auto_attempt.store(0, Ordering::Relaxed);
            }
        }
        self.status()
    }
    pub fn start_automatic(&self) {
        let _operation = self.run_gate.lock();
        self.changes.reset(
            self.automatic_provider()
                .and_then(|id| self.auto_policy(id).ok())
                .unwrap_or_default(),
        );
        let changes = self.changes.clone();
        self.db
            .listen_to_local_changes(Box::new(move |change| changes.changed(change)));
        let service = self.clone();
        std::thread::spawn(move || loop {
            service.changes.wait();
            service.auto_tick(false);
        });
        // A slow timestamp check must not delay queued edits or manual sync.
        let service = self.clone();
        std::thread::spawn(move || {
            let mut failures = 0;
            loop {
                service.changes.wait_for_peer_check(failures);
                failures = match service.receive_supabase() {
                    Ok(()) => 0,
                    Err(_) => (failures + 1).min(4),
                };
            }
        });
    }

    fn receive_supabase(&self) -> AppResult<()> {
        let Some(watch) = self.supabase_watch.lock().clone() else {
            return Ok(());
        };
        if watch.expired(chrono::Utc::now().timestamp()) || self.run_gate.is_locked() {
            return Ok(());
        }
        let Some((next, incoming)) = watch.changes()? else {
            return Ok(());
        };
        let Some(_operation) = self.run_gate.try_lock() else {
            return Ok(());
        };
        // Login, logout, switching provider, disabling sync and completing a
        // newer exchange all invalidate results from an older session.
        if !self
            .supabase_watch
            .lock()
            .as_ref()
            .is_some_and(|current| Arc::ptr_eq(current, &watch))
        {
            return Ok(());
        }
        // A pull only queues an edit if a new merged revision was created.
        let id = ProviderId::Supabase;
        let mode = self.conflict_handling(id)?.mode;
        self.finish_incoming(id, &incoming, mode)?;
        self.db.set_setting(
            &ProviderId::Supabase.setting("device_sync_last"),
            &chrono::Utc::now().to_rfc3339(),
        )?;
        *self.supabase_watch.lock() = Some(Arc::new(next));
        self.schedule_source_information();
        Ok(())
    }
    pub fn foreground(&self) {
        let service = self.clone();
        std::thread::spawn(move || {
            service.auto_tick(true);
        });
    }
    fn automatic_provider(&self) -> Option<ProviderId> {
        // A removed provider must not implicitly start uploading to the new default.
        self.db
            .get_setting("device_sync_provider")
            .ok()
            .flatten()
            .and_then(|v| codec::from_str(&v).ok())
    }
    fn auto_tick(&self, foreground: bool) {
        // Wait for manual sync or authorization, then recheck the provider,
        // preferences and pending batch under the same gate as run_locked.
        let _operation = self.run_gate.lock();
        let Some(id) = self.automatic_provider() else {
            self.changes.take();
            return;
        };
        let Ok(policy) = self.auto_policy(id) else {
            self.changes.take();
            return;
        };
        if !policy.periodic {
            self.changes.reset(AutoPolicy::default());
        }
        if !(if foreground {
            policy.foreground
        } else {
            policy.periodic
        }) {
            return;
        }
        let now = chrono::Utc::now().timestamp();
        let last = self.auto_attempt.load(Ordering::Relaxed);
        let delay = if foreground {
            60
        } else {
            policy.interval_minutes as i64 * 60
        };
        let needs_session = !foreground
            && id == ProviderId::Supabase
            && self.changes.pending.lock().policy.periodic
            && self
                .supabase_watch
                .lock()
                .as_ref()
                .is_none_or(|watch| watch.expired(now));
        let delay = if needs_session { 60 } else { delay };
        if !self
            .changes
            .should_sync(now - last >= delay, !foreground && !needs_session)
        {
            return;
        }
        if !self
            .entry(id)
            .and_then(|e| id.provider().get_status(&e))
            .is_ok_and(|v| v.1)
        {
            self.changes.take();
            return;
        }
        let _ = self.run_locked(Some(id));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn playback_deadline_is_fixed_but_edits_jump_ahead() {
        let start = Instant::now();
        let mut p = Pending::default();
        assert!(!p.queue(start, 0, None));
        p.policy.periodic = true;
        let delay = p.policy.position_interval();
        assert!(p.queue(start + delay, 0, Some(start)));
        assert!(!p.queue(start + delay + Duration::from_secs(10), 0, Some(start)));
        assert_eq!(p.batch.unwrap().due, start + Duration::from_secs(300));
        let edited = start + Duration::from_secs(12);
        assert!(p.queue(edited + EDIT_WINDOW, 0, None));
        assert!(!p.queue(edited + Duration::from_secs(1), 0, None));
        assert_eq!(p.batch.unwrap().due, edited + EDIT_WINDOW);
    }

    #[test]
    fn existing_policy_retains_switches_and_only_pending_playback_is_retimed() {
        let mut p: AutoPolicy =
            serde_json::from_str(r#"{"periodic":true,"foreground":true,"intervalMinutes":180}"#)
                .unwrap();
        assert!(p.periodic && p.foreground);
        assert_eq!(p.interval_minutes, 180);
        assert_eq!(p.position_interval(), Duration::from_secs(300));
        assert_eq!(p.peer_delay(0), Duration::from_secs(30));
        let q = Schedule::default();
        q.reset(p.clone());
        assert!(q.should_sync(true, true));
        q.changed(LocalChange::Position);
        assert!(!q.should_sync(true, true));
        assert!(q.should_sync(true, false));
        let first = q.pending.lock().batch.unwrap().position_since.unwrap();
        p.position_interval_minutes = 2;
        p.peer_interval_seconds = 120;
        assert_eq!(p.peer_delay(0), Duration::from_secs(120));
        assert_eq!(p.peer_delay(4), Duration::from_secs(240));
        q.configure(p.clone());
        q.changed(LocalChange::Position);
        assert_eq!(
            q.pending.lock().batch.unwrap().due,
            first + Duration::from_secs(120)
        );
        q.changed(LocalChange::Edit);
        let edit = q.pending.lock().batch.unwrap().due;
        p.position_interval_minutes = 30;
        q.configure(p);
        assert_eq!(q.take().unwrap().due, edit);
    }

    #[test]
    fn changes_during_an_upload_survive_completion_and_retries_are_bounded() {
        let q = Schedule::default();
        q.reset(AutoPolicy {
            periodic: true,
            ..Default::default()
        });
        q.changed(LocalChange::Position);
        let in_flight = q.take();
        q.changed(LocalChange::Edit);
        q.retry(in_flight);
        let edit = q.take().unwrap();
        assert_eq!(edit.retries, 0);
        assert!(edit.due <= Instant::now() + EDIT_WINDOW);
        q.retry(Some(edit));
        let retry = q.take().unwrap();
        assert_eq!(retry.retries, 1);
        q.retry(Some(retry));
        let last = q.take().unwrap();
        assert_eq!(last.retries, 2);
        q.retry(Some(last));
        assert!(q.take().is_none());
        q.changed(LocalChange::Edit);
        q.reset(AutoPolicy::default());
        q.changed(LocalChange::Position);
        assert!(q.take().is_none());
    }

    #[test]
    fn local_writes_notify_after_commit_and_incoming_snapshots_do_not_echo() {
        let (_dir, service) = super::super::tests::fixture("edit");
        let (_remote_dir, remote) = super::super::tests::fixture("other");
        let db = &service.db;
        let q = service.changes.clone();
        q.reset(AutoPolicy {
            periodic: true,
            ..Default::default()
        });
        let listener = q.clone();
        db.listen_to_local_changes(Box::new(move |change| listener.changed(change)));
        assert!(db.toggle_version_favorite("missing").is_err());
        assert!(q.take().is_none());
        db.save_playback_position("editv", 900, false, true)
            .unwrap();
        assert!(q.take().unwrap().due > Instant::now() + Duration::from_secs(60));
        let check_edit = || assert!(q.take().unwrap().due <= Instant::now() + EDIT_WINDOW);
        db.toggle_favorite("editw").unwrap();
        check_edit();
        db.toggle_collected("editw").unwrap();
        check_edit();
        db.toggle_version_favorite("editv").unwrap();
        check_edit();
        let playlist = db.create_playlist("测试", vec!["editv".into()]).unwrap();
        check_edit();
        db.change_members(&playlist.id, None, &[], &["editv".into()], None)
            .unwrap();
        check_edit();
        db.delete_playlist(&playlist.id).unwrap();
        check_edit();
        let mark = db.add_bookmark("editv", 11, "笔记").unwrap();
        check_edit();
        db.delete_bookmark(&mark.id).unwrap();
        check_edit();
        remote
            .db
            .create_playlist("另一端", vec!["otherv".into()])
            .unwrap();
        let received = remote.exchange_local(None, None).unwrap();
        service.exchange_local(Some(&received), None).unwrap();
        assert_eq!(db.list_playlists().unwrap()[0].name, "另一端");
        assert!(q.take().is_none());
    }

    #[test]
    fn automatic_sync_is_opt_in_and_intervals_are_bounded() {
        let mut policy = AutoPolicy::default();
        assert!(!policy.foreground && !policy.periodic);
        policy.validate().unwrap();
        policy.interval_minutes = 1;
        assert!(policy.validate().is_err());
        policy.interval_minutes = 360;
        policy.validate().unwrap();
        policy.position_interval_minutes = 0;
        assert!(policy.validate().is_err());
        policy.position_interval_minutes = 15;
        policy.peer_interval_seconds = 1;
        assert!(policy.validate().is_err());
        policy.peer_interval_seconds = 8;
        policy.validate().unwrap();
    }
}
