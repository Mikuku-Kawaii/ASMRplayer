use super::ProviderId;
use super::{codec, fail, SyncService};
use crate::{db::LocalChange, domain::AppResult};
use parking_lot::{Condvar, Mutex};
use serde::{Deserialize, Serialize};
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

const EDIT_WINDOW: Duration = Duration::from_millis(600);
const POSITION_INTERVAL: Duration = Duration::from_secs(120);

#[derive(Clone, Copy)]
pub(super) struct Batch {
    due: Instant,
    retries: u8,
}

#[derive(Default)]
struct Pending {
    enabled: bool,
    batch: Option<Batch>,
}

impl Pending {
    // Anchor the deadline to the first change. Continuous playback must
    // never push its deadline forward, and an edit can always bring it forward.
    fn queue(&mut self, due: Instant, retries: u8) -> bool {
        if !self.enabled || self.batch.is_some_and(|b| b.due <= due) {
            return false;
        }
        self.batch = Some(Batch { due, retries });
        true
    }
}

#[derive(Default)]
pub(super) struct Schedule {
    pending: Mutex<Pending>,
    wake: Condvar,
}

impl Schedule {
    pub(super) fn reset(&self, enabled: bool) {
        *self.pending.lock() = Pending {
            enabled,
            batch: None,
        };
        self.wake.notify_one();
    }

    fn changed(&self, change: LocalChange) {
        let delay = match change {
            LocalChange::Edit => EDIT_WINDOW,
            LocalChange::Position => POSITION_INTERVAL,
        };
        if self.pending.lock().queue(Instant::now() + delay, 0) {
            self.wake.notify_one();
        }
    }

    fn wait(&self) {
        let next_poll = Instant::now() + Duration::from_secs(30);
        let mut pending = self.pending.lock();
        loop {
            let due = pending.batch.map_or(next_poll, |b| b.due.min(next_poll));
            if self.wake.wait_until(&mut pending, due).timed_out() {
                return;
            }
        }
    }

    fn due(&self) -> bool {
        self.pending
            .lock()
            .batch
            .is_some_and(|b| b.due <= Instant::now())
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
                .queue(Instant::now() + delay, batch.retries + 1)
            {
                self.wake.notify_one();
            }
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutoPolicy {
    pub foreground: bool,
    pub periodic: bool,
    pub interval_minutes: u32,
}
impl Default for AutoPolicy {
    fn default() -> Self {
        Self {
            foreground: false,
            periodic: false,
            interval_minutes: 30,
        }
    }
}
impl AutoPolicy {
    pub fn validate(&self) -> AppResult<()> {
        if ![15, 30, 60, 180, 360].contains(&self.interval_minutes) {
            return Err(fail("请选择 15、30、60、180 或 360 分钟"));
        }
        Ok(())
    }
}
impl SyncService {
    pub fn auto_policy(&self, id: ProviderId) -> AppResult<AutoPolicy> {
        Ok(self
            .db
            .get_setting(&id.setting("device_sync_auto"))?
            .and_then(|s| codec::from_str(&s).ok())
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
        if !p.periodic {
            self.changes.reset(false);
        } else {
            self.changes.pending.lock().enabled = true;
        }
        self.status()
    }
    pub fn start_automatic(&self) {
        let _operation = self.run_gate.lock();
        self.changes.reset(
            self.automatic_provider()
                .and_then(|id| self.auto_policy(id).ok())
                .is_some_and(|p| p.periodic),
        );
        let changes = self.changes.clone();
        self.db
            .listen_to_local_changes(Box::new(move |change| changes.changed(change)));
        let service = self.clone();
        std::thread::spawn(move || loop {
            service.changes.wait();
            service.auto_tick(false);
        });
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
            self.changes.reset(false);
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
        if !self.changes.due() && now - last < delay {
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
        assert!(!p.queue(start, 0));
        p.enabled = true;
        assert!(p.queue(start + POSITION_INTERVAL, 0));
        assert!(!p.queue(start + POSITION_INTERVAL + Duration::from_secs(10), 0));
        assert_eq!(p.batch.unwrap().due, start + Duration::from_secs(120));
        let edited = start + Duration::from_secs(12);
        assert!(p.queue(edited + EDIT_WINDOW, 0));
        assert!(!p.queue(edited + Duration::from_secs(1), 0));
        assert_eq!(p.batch.unwrap().due, edited + EDIT_WINDOW);
    }

    #[test]
    fn changes_during_an_upload_survive_completion_and_retries_are_bounded() {
        let q = Schedule::default();
        q.reset(true);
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
        q.reset(false);
        q.changed(LocalChange::Position);
        assert!(q.take().is_none());
    }

    #[test]
    fn local_writes_notify_after_commit_and_incoming_snapshots_do_not_echo() {
        let (_dir, service) = super::super::tests::fixture("edit");
        let (_remote_dir, remote) = super::super::tests::fixture("other");
        let db = &service.db;
        let q = service.changes.clone();
        q.reset(true);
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
    }
}
