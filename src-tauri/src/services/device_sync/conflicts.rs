use super::{codec, fail, protocol, Document, ProviderId, Resolution, Status, SyncService};
use crate::{db::LocalChange, domain::AppResult};
use serde::{Deserialize, Serialize};
use std::cell::Cell;

#[derive(Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ConflictMode {
    #[default]
    Ask,
    Manual,
    Automatic,
}

#[derive(Default, Serialize, Deserialize)]
pub(super) struct Handling {
    pub mode: ConflictMode,
    pub prompt: Option<String>,
}

#[derive(Deserialize)]
pub struct ConflictDecision {
    pub mode: ConflictMode,
    pub prompt: Option<String>,
    pub remember: bool,
}

impl SyncService {
    pub(super) fn conflict_handling(&self, id: ProviderId) -> AppResult<Handling> {
        Ok(self
            .db
            .get_setting(&id.setting("device_sync_conflicts"))?
            .and_then(|v| serde_json::from_str(&v).ok())
            .unwrap_or_default())
    }

    fn save_handling(
        &self,
        id: ProviderId,
        mode: ConflictMode,
        prompt: Option<String>,
    ) -> AppResult<()> {
        self.db.set_setting(
            &id.setting("device_sync_conflicts"),
            &codec::to_string(&Handling { mode, prompt })?,
        )
    }

    pub(super) fn clear_conflict_choice(&self, id: ProviderId) -> AppResult<()> {
        self.save_handling(id, ConflictMode::Ask, None)
    }

    // Persist newly allocated local sequence numbers before uploading. On
    // WebDAV retries the callback receives an updated document each time.
    pub(super) fn prepare_upload(&self, doc: &mut Document, mode: ConflictMode) -> AppResult<()> {
        let automatic = mode == ConflictMode::Automatic;
        if doc.records.iter().any(|(key, rows)| {
            (automatic || key.starts_with("playlist|") || key.starts_with("worklist|"))
                && protocol::conflict_choices(key, rows).is_some()
        }) {
            *doc = self.exchange_local(
                Some(doc),
                Some(Resolution::Sync(automatic, &Cell::new(false))),
            )?;
        }
        Ok(())
    }

    pub(super) fn finish_incoming(
        &self,
        id: ProviderId,
        doc: &Document,
        mode: ConflictMode,
    ) -> AppResult<()> {
        let changed = Cell::new(false);
        let result = self.exchange_local(
            Some(doc),
            Some(Resolution::Sync(mode == ConflictMode::Automatic, &changed)),
        )?;
        // Pull-only updates or an edit during network I/O may need a new upload.
        if changed.get() {
            self.db.local_change(LocalChange::Edit);
        }
        let needs_choice = mode == ConflictMode::Ask
            && result
                .records
                .iter()
                .any(|(key, rows)| protocol::conflict_choices(key, rows).is_some());
        self.save_handling(
            id,
            mode,
            needs_choice.then(|| uuid::Uuid::new_v4().to_string()),
        )
    }

    pub fn decide_conflicts(
        &self,
        expected: Option<ProviderId>,
        decision: ConflictDecision,
    ) -> AppResult<Status> {
        let _guard = self
            .run_gate
            .try_lock()
            .ok_or_else(|| fail("同步正在进行"))?;
        let id = self.check_selected(expected)?;
        let handling = self.conflict_handling(id)?;
        if decision.prompt != handling.prompt
            || (decision.prompt.is_none() && decision.mode != ConflictMode::Ask)
        {
            return Err(fail("同步结果已更新，请查看最新冲突"));
        }
        if decision.mode == ConflictMode::Automatic {
            self.exchange_local(None, Some(Resolution::All))?;
            self.db.local_change(LocalChange::Edit);
        }
        let mode = if decision.remember {
            decision.mode
        } else {
            ConflictMode::Ask
        };
        self.save_handling(id, mode, None)?;
        self.status()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::device_sync::{catalog, protocol::Journal, tests::fixture};
    use serde_json::json;

    #[test]
    fn only_incompatible_concurrent_edits_need_a_decision() {
        let mut a = Journal {
            device: "a".into(),
            ..Default::default()
        };
        let mut b = Journal {
            device: "b".into(),
            ..Default::default()
        };
        let t = |i: i32| format!("{i:064x}");
        let key = format!("playlist|{}|list", catalog::hash(b"list"));
        let like = format!("work|{}|", t(3));
        let mark = format!("bookmark|{}|note", t(1));
        let list = |ids: &[i32]| json!({"name":"雨","sortOrder":1,"items":ids.iter().copied().map(t).collect::<Vec<_>>()});
        a.edit(key.clone(), list(&[1, 2, 3]));
        b.edit(key.clone(), list(&[1, 3, 4]));
        a.edit(like.clone(), json!(true));
        b.edit(like.clone(), json!(false));
        for j in [&mut a, &mut b] {
            j.edit(
                mark.clone(),
                json!({"note":j.device,"positionMs":1,"createdMs":1}),
            );
        }
        a.doc.merge(&b.doc).unwrap();
        assert!(a.merge_conflicts(false));
        assert_eq!(a.doc.selected()[&key], list(&[1, 2, 3, 4]));
        assert_eq!(a.doc.records[&like].len(), 2);
        assert_eq!(a.doc.records[&mark].len(), 2);
        assert!(!a.merge_conflicts(false));
        let reversed = [list(&[1, 2]), list(&[2, 1])];
        assert!(
            crate::services::device_sync::playlist_sync::compatible_list(&[
                &reversed[0],
                &reversed[1]
            ])
            .is_none()
        );
        // b sees the cancellation before favoriting again. There is no choice.
        a.edit(like.clone(), json!(false));
        b.doc.merge(&a.doc).unwrap();
        b.edit(like.clone(), json!(true));
        a.doc.merge(&b.doc).unwrap();
        assert_eq!(a.doc.records[&like].len(), 1);
        assert_eq!(a.doc.selected()[&like], true);
    }

    #[test]
    fn decisions_follow_provider_survive_restarts_and_do_not_repeat_on_poll() {
        let (_dir, service) = fixture("choice");
        let id = service.selected().unwrap();
        let key = format!("work|{}|", "c".repeat(64));
        let mut incoming = Document::default();
        for (device, value) in [("pc", true), ("phone", false)] {
            let mut j = Journal {
                device: device.into(),
                ..Default::default()
            };
            j.edit(key.clone(), json!(value));
            incoming.merge(&j.doc).unwrap();
        }
        service
            .finish_incoming(id, &Document::default(), ConflictMode::Ask)
            .unwrap();
        assert!(service.status().unwrap().conflict_prompt.is_none());
        service
            .finish_incoming(id, &incoming, ConflictMode::Ask)
            .unwrap();
        let first = service.status().unwrap().conflict_prompt.unwrap();
        assert_eq!(
            service.status().unwrap().conflict_prompt.as_ref(),
            Some(&first)
        );
        let choose = |prompt, remember| ConflictDecision {
            mode: ConflictMode::Manual,
            prompt: Some(prompt),
            remember,
        };
        let once = service
            .decide_conflicts(Some(id), choose(first.clone(), false))
            .unwrap();
        assert!(once.conflict_prompt.is_none() && once.conflict_mode == ConflictMode::Ask);
        service
            .finish_incoming(id, &incoming, ConflictMode::Ask)
            .unwrap();
        let second = service.status().unwrap().conflict_prompt.unwrap();
        assert_ne!(first, second);
        assert!(service
            .decide_conflicts(Some(id), choose(first, true))
            .is_err());
        service
            .decide_conflicts(Some(id), choose(second, true))
            .unwrap();
        let reopened = SyncService::new(service.db.clone());
        assert!(reopened.conflict_handling(ProviderId::Webdav).unwrap().mode == ConflictMode::Ask);
        let mode = reopened.conflict_handling(id).unwrap().mode;
        assert!(mode == ConflictMode::Manual);
        reopened.finish_incoming(id, &incoming, mode).unwrap();
        let manual = reopened.status().unwrap();
        assert!(manual.conflict_prompt.is_none());
        assert_eq!(manual.conflicts.len(), 1);
        reopened
            .decide_conflicts(
                Some(id),
                ConflictDecision {
                    mode: ConflictMode::Ask,
                    prompt: None,
                    remember: false,
                },
            )
            .unwrap();
        reopened
            .finish_incoming(id, &incoming, ConflictMode::Ask)
            .unwrap();
        let prompt = reopened.status().unwrap().conflict_prompt;
        reopened
            .decide_conflicts(
                Some(id),
                ConflictDecision {
                    mode: ConflictMode::Automatic,
                    prompt,
                    remember: true,
                },
            )
            .unwrap();
        let mut next = Journal {
            device: "new".into(),
            ..Default::default()
        };
        next.edit(key.clone(), json!(false));
        let mut upload = reopened.exchange_local(None, None).unwrap();
        upload.merge(&next.doc).unwrap();
        reopened
            .prepare_upload(&mut upload, reopened.conflict_handling(id).unwrap().mode)
            .unwrap();
        assert_eq!(upload.records[&key].len(), 1);
        assert_eq!(upload.selected()[&key], true);
        reopened
            .finish_incoming(id, &upload, ConflictMode::Automatic)
            .unwrap();
        assert!(reopened.status().unwrap().conflicts.is_empty());
    }
}
