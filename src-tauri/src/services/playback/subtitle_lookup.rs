//! Playback owns discovery. Automatic recognition and translation only consume
//! settled results, including misses. No network request holds the playback lock.
use super::*;
use crate::services::{library::LibraryService, subtitle_packs, subtitle_tasks::has_chinese};

#[derive(Default)]
pub(super) struct Lookups {
    serial: u64,
    current: Option<Lookup>,
    next: Option<Lookup>,
}

struct Lookup {
    id: u64,
    generation: u64,
    version: String,
    pending: bool,
    // The next track has no display yet. Retain its selected cues for the planner.
    prepared: Option<Vec<SubtitleCueDto>>,
}

impl Lookups {
    pub(super) fn fetching(&self, generation: u64) -> bool {
        self.current
            .as_ref()
            .is_some_and(|slot| slot.generation == generation && slot.pending)
    }

    fn slot(&self, ahead: bool) -> Option<&Lookup> {
        if ahead {
            self.next.as_ref()
        } else {
            self.current.as_ref()
        }
    }

    fn slot_mut(&mut self, ahead: bool) -> &mut Option<Lookup> {
        if ahead {
            &mut self.next
        } else {
            &mut self.current
        }
    }
}

// Release the wait even on an error, shutdown or cancelled future. A stale job
// must never unblock a newer lookup for the same version.
struct Pending {
    player: PlaybackService,
    id: u64,
    ahead: bool,
}

impl Drop for Pending {
    fn drop(&mut self) {
        let mut state = self.player.inner.lock();
        if let Some(slot) = state
            .subtitle_lookups
            .slot_mut(self.ahead)
            .as_mut()
            .filter(|s| s.id == self.id)
        {
            slot.pending = false;
            let notify = !self.ahead && slot.generation == state.session_generation;
            drop(state);
            if notify && self.player.app_handle.lock().is_some() {
                self.player.emit_snapshot();
            }
        }
    }
}

impl PlaybackService {
    pub(crate) fn reset_subtitle_lookups(&self) {
        let mut state = self.inner.lock();
        let fetching = state.subtitle_lookups.fetching(state.session_generation);
        state.subtitle_lookups.current = None;
        state.subtitle_lookups.next = None;
        drop(state);
        if fetching {
            self.emit_snapshot();
        }
    }

    pub(crate) fn fetch_missing_subtitles(&self, version: &str, generation: u64) {
        self.subtitle_lookup(generation, version, false, true);
    }

    /// None means the lookup is pending or the session has changed. Zero means
    /// discovery was disabled and no attachment download was in progress.
    pub(crate) fn subtitle_lookup(
        &self,
        generation: u64,
        version: &str,
        ahead: bool,
        start: bool,
    ) -> Option<u64> {
        let (id, expected) = {
            let mut state = self.inner.lock();
            if state.session_generation != generation
                || (!ahead && state.current_version_id.as_deref() != Some(version))
            {
                return None;
            }
            let lookups = &mut state.subtitle_lookups;
            if let Some(slot) = lookups
                .slot(ahead)
                .filter(|s| s.generation == generation && s.version == version)
            {
                return (!slot.pending).then_some(slot.id);
            }
            if !start {
                return Some(0);
            }
            lookups.serial += 1;
            let id = lookups.serial;
            *lookups.slot_mut(ahead) = Some(Lookup {
                id,
                generation,
                version: version.to_owned(),
                pending: true,
                prepared: None,
            });
            (
                id,
                if ahead {
                    Vec::new()
                } else {
                    state.active_subtitle_cues.clone()
                },
            )
        };

        let pending = Pending {
            player: self.clone(),
            id,
            ahead,
        };
        if !ahead && self.app_handle.lock().is_some() {
            self.emit_snapshot();
        }
        let version = version.to_owned();
        spawn_bg_task(async move {
            let player = &pending.player;
            let current = {
                let player = player.clone();
                let version = version.clone();
                let expected = expected.clone();
                move || {
                    let valid = {
                        let state = player.inner.lock();
                        state.session_generation == generation
                            && state
                                .subtitle_lookups
                                .slot(ahead)
                                .is_some_and(|s| s.id == id && s.pending)
                            && (ahead
                                || (state.current_version_id.as_ref() == Some(&version)
                                    && state.active_subtitle_cues == expected))
                    };
                    valid
                        && (!ahead
                            || player
                                .next_for_preparation(generation)
                                .is_some_and(|n| n.version_id == version))
                }
            };
            // Bound total waiting, even if multiple third-party endpoints hang.
            let lookup = player.lookup_subtitles(&version, &expected, ahead, current.clone());
            let Ok(Some(cues)) = tokio::time::timeout(Duration::from_secs(90), lookup).await else {
                return;
            };
            if !current() {
                return;
            }
            if ahead {
                let mut state = player.inner.lock();
                if let Some(slot) = state.subtitle_lookups.next.as_mut().filter(|s| s.id == id) {
                    slot.prepared = Some(cues);
                }
            } else {
                player.publish_generated_subtitles(
                    &version,
                    generation,
                    &expected,
                    player.db.subtitle_overlay(&version, cues),
                );
            }
        });
        None
    }

    pub(crate) fn prepared_subtitles(
        &self,
        generation: u64,
        version: &str,
    ) -> Option<Vec<SubtitleCueDto>> {
        let state = self.inner.lock();
        let slot = state.subtitle_lookups.next.as_ref()?;
        (slot.generation == generation && slot.version == version && !slot.pending)
            .then(|| slot.prepared.clone())
            .flatten()
    }

    async fn lookup_subtitles(
        &self,
        version: &str,
        expected: &[SubtitleCueDto],
        ahead: bool,
        current: impl Fn() -> bool + Send + 'static,
    ) -> Option<Vec<SubtitleCueDto>> {
        if !current() {
            return None;
        }
        let db = &self.db;
        let lib = LibraryService::new(db.clone());
        let automatic = subtitle_packs::automatic_for(db, version);
        let prefer_chinese = automatic && crate::services::recognition::automatic_translation(db);
        let mut existing = None;
        // The current track already scanned its work at playback start.
        if let Ok(Some(att)) = lib.match_subtitle_for_version(version, ahead) {
            let mut cues = lib.load_subtitle_cues(&att.id).unwrap_or_default();
            if cues.is_empty() && att.remote_file_id.is_some() {
                // Matched attachments also work when discovery is switched off.
                let _ = self.provider.ensure_online_subtitle_cached(&att.id).await;
                if !current() {
                    return None;
                }
                cues = lib.load_subtitle_cues(&att.id).unwrap_or_default();
            }
            if !cues.is_empty() {
                if !prefer_chinese
                    || has_chinese(&cues)
                    || has_chinese(expected)
                    || subtitle_packs::explicit_choice(db, version)
                {
                    return Some(cues);
                }
                // A Japanese-only match can still be translated if no Chinese source is found.
                if let Some((_, chinese)) = subtitle_packs::matched_chinese(db, version) {
                    return Some(chinese);
                }
                existing = Some((5, cues));
            }
        }
        if !expected.is_empty()
            && existing.is_none()
            && (!automatic || db.subtitle_overlay(version, vec![]) != expected)
        {
            return None;
        }
        if automatic && current() {
            let work = self.get_version_metadata(version).ok()?.0;
            let fetched = self
                .provider
                .fetch_online_subtitles_for_work(&work, None)
                .await;
            if !current() || !subtitle_packs::automatic_for(db, version) {
                return None;
            }
            if fetched.is_ok_and(|n| n > 0) {
                let chinese = prefer_chinese
                    .then(|| subtitle_packs::matched_chinese(db, version))
                    .flatten();
                let matched = chinese.or_else(|| {
                    let att = lib.match_subtitle_for_version(version, false).ok()??;
                    let cues = lib.load_subtitle_cues(&att.id).ok()?;
                    let tier = if prefer_chinese && !has_chinese(&cues) {
                        5
                    } else {
                        subtitle_packs::preferred_tier(db, version, &att)
                    };
                    (!cues.is_empty()).then_some((tier, cues))
                });
                if let Some((tier, cues)) = matched {
                    if tier <= 1 {
                        return Some(cues);
                    }
                    existing = Some((tier, cues));
                }
            }
        }
        subtitle_packs::fetch_for_playback(
            db.clone(),
            version.to_owned(),
            existing,
            prefer_chinese,
            current,
        )
        .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        db::subtitles::SubtitleDocument,
        services::{
            recognition::{AutoRecognitionMode, RecognitionService, RecognitionSettings},
            subtitle_tasks::SubtitleTaskService,
        },
    };
    use wiremock::{
        matchers::{method, path},
        Mock, MockServer, ResponseTemplate,
    };

    async fn setup(
        hit: bool,
    ) -> (
        tempfile::TempDir,
        PlaybackService,
        SubtitleTaskService,
        MockServer,
    ) {
        let (root, pb) = super::super::subtitle_pipeline_tests::fixture();
        let server = MockServer::start().await;
        pb.provider.set_api_base(&server.uri()).unwrap();
        let db = &pb.db;
        // A site ID without a store number limits all requests to our loopback server.
        db.with_conn(|conn| {
            conn.execute("INSERT INTO work_sources(id,work_id,provider,source_work_id,refreshed_at)
                VALUES('site','w','asmr_one','12345','now')", [])?;
            // Use synthetic stream identities to isolate the lookup from filesystem scanning.
            conn.execute("UPDATE media_sources SET source_kind='online_provider', absolute_path=NULL, remote_file_id=id", [])?;
            Ok(())
        }).unwrap();
        db.set_setting("subtitle_packs_online", "true").unwrap();
        let tree = if hit {
            Mock::given(method("GET"))
                .and(path("/subtitle"))
                .respond_with(
                    ResponseTemplate::new(200).set_body_string("[00:00.01]抓取到的中文字幕"),
                )
                .mount(&server)
                .await;
            serde_json::json!([{"title":"测试.lrc","hash":"fixture",
                "mediaDownloadUrl":format!("{}/subtitle", server.uri())}])
        } else {
            serde_json::json!([])
        };
        Mock::given(method("GET"))
            .and(path("/api/tracks/12345"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(tree)
                    .set_delay(Duration::from_millis(150)),
            )
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/api/tags"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(serde_json::json!({"models":[{"name":"qwen3:4b"}]})),
            )
            .mount(&server)
            .await;
        Mock::given(method("POST"))
            .and(path("/api/chat"))
            .respond_with(|req: &wiremock::Request| {
                super::super::playback_tests::local_translation_response(req, "早上好")
            })
            .mount(&server)
            .await;
        let recognition =
            RecognitionService::new(db.clone(), root.path().join("d"), "subtitle-lookup");
        recognition
            .save_settings(RecognitionSettings {
                auto_recognition: AutoRecognitionMode::All,
                auto_translation: true,
                recognize_next: false,
                ollama_url: server.uri(),
                ..Default::default()
            })
            .unwrap();
        // A partial recognition cache must not be mistaken for a fetched subtitle.
        let cues = vec![SubtitleCueDto {
            index: 0,
            start_ms: 0,
            end_ms: 500,
            text: "おはよう".into(),
        }];
        let mut doc = SubtitleDocument::new(
            "a".into(),
            db.audio_subtitle_key("a").unwrap(),
            cues.clone(),
            false,
        );
        doc.completed_chunks.insert(0);
        db.save_subtitle_document(&doc).unwrap();
        pb.inner.lock().active_subtitle_cues = cues;
        let tasks =
            SubtitleTaskService::new(db.clone(), recognition, pb.clone(), pb.provider.clone());
        (root, pb, tasks, server)
    }

    async fn settle(pb: &PlaybackService, version: &str, ahead: bool) {
        let generation = pb.build_tick().session_generation;
        tokio::time::timeout(Duration::from_secs(5), async {
            while pb
                .subtitle_lookup(generation, version, ahead, false)
                .is_none()
            {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn slow_hit_wins_over_partial_asr_and_full_automation() {
        let (_root, pb, tasks, server) = setup(true).await;
        let generation = pb.build_tick().session_generation;
        pb.fetch_missing_subtitles("a", generation);
        assert!(pb.get_snapshot().unwrap().fetching_subtitles);
        let mut attempted = None;
        for _ in 0..3 {
            tasks.automatic_step(&mut attempted).await;
            assert!(attempted.is_none());
            assert_eq!(tasks.snapshot().state, "");
        }
        settle(&pb, "a", false).await;
        assert!(!pb.get_snapshot().unwrap().fetching_subtitles);
        tasks.automatic_step(&mut attempted).await;
        assert!(attempted.is_some());
        assert_eq!(pb.subtitle_context().2[0].text, "抓取到的中文字幕");
        assert_eq!(tasks.snapshot().state, "");
        let requests = server.received_requests().await.unwrap();
        assert_eq!(
            requests.iter().map(|r| r.url.path()).collect::<Vec<_>>(),
            ["/api/tracks/12345", "/subtitle"]
        );
        tasks.shutdown();
        pb.shutdown().await;
    }

    #[tokio::test]
    async fn original_only_tries_chinese_before_translation_but_preserves_manual_selection() {
        let (root, pb, tasks, server) = setup(true).await;
        let file = root.path().join("original.lrc");
        std::fs::write(&file, "[00:01.00]こんにちは").unwrap();
        pb.db.with_conn(|conn| {
            conn.execute("INSERT INTO attachments(id,work_id,version_id,attachment_type,title,absolute_path,created_at)
                VALUES('jp','w','a','subtitle','original.lrc',?1,'now')", [file.to_string_lossy().as_ref()])?;
            Ok(())
        }).unwrap();
        let original = LibraryService::new(pb.db.clone())
            .load_subtitle_cues("jp")
            .unwrap();
        pb.inner.lock().active_subtitle_cues = original.clone();
        let generation = pb.build_tick().session_generation;
        pb.fetch_missing_subtitles("a", generation);
        settle(&pb, "a", false).await;
        tasks.automatic_step(&mut None).await;
        assert_eq!(pb.subtitle_context().2[0].text, "抓取到的中文字幕");
        assert_eq!(tasks.snapshot().state, "");
        pb.reset_subtitle_lookups();
        pb.db.set_setting("subtitle_attachment:a", "jp").unwrap();
        pb.inner.lock().active_subtitle_cues = original.clone();
        pb.fetch_missing_subtitles("a", generation);
        settle(&pb, "a", false).await;
        assert_eq!(pb.subtitle_context().2, original);
        assert_eq!(server.received_requests().await.unwrap().len(), 2);
        tasks.shutdown();
        pb.shutdown().await;
    }

    #[tokio::test]
    async fn next_track_waits_for_its_own_result_without_changing_current_display() {
        let (_root, pb, tasks, server) = setup(true).await;
        let original = pb.subtitle_context().2;
        let generation = pb.build_tick().session_generation;
        assert!(pb.subtitle_lookup(generation, "b", true, true).is_none());
        assert!(pb.subtitle_lookup(generation, "b", true, true).is_none());
        assert!(!pb.get_snapshot().unwrap().fetching_subtitles);
        settle(&pb, "b", true).await;
        assert_eq!(
            pb.prepared_subtitles(generation, "b").unwrap()[0].text,
            "抓取到的中文字幕"
        );
        assert_eq!(pb.subtitle_context().2, original);
        assert_eq!(server.received_requests().await.unwrap().len(), 2);
        tasks.shutdown();
        pb.shutdown().await;
    }

    #[tokio::test]
    async fn miss_allows_one_translation_only_after_the_lookup() {
        let (_root, pb, tasks, server) = setup(false).await;
        let mut attempted = None;
        tasks.automatic_step(&mut attempted).await;
        assert!(attempted.is_none());
        settle(&pb, "a", false).await;
        assert_eq!(server.received_requests().await.unwrap().len(), 1);
        tasks.automatic_step(&mut attempted).await;
        tokio::time::timeout(Duration::from_secs(5), async {
            while tasks.snapshot().state == "running" {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        assert_eq!(
            tasks.snapshot().state,
            "completed",
            "{:?}",
            tasks.snapshot().error
        );
        tasks.automatic_step(&mut attempted).await;
        let requests = server.received_requests().await.unwrap();
        assert_eq!(requests[0].url.path(), "/api/tracks/12345");
        assert_eq!(
            requests
                .iter()
                .filter(|r| r.url.path() == "/api/chat")
                .count(),
            1
        );
        assert!(pb.subtitle_context().2[0].text.contains("早上好"));
        tasks.shutdown();
        pb.shutdown().await;
    }

    #[tokio::test]
    async fn stale_lookup_cannot_replace_manual_cues_or_unlock_a_new_attempt() {
        let (_root, pb, tasks, _server) = setup(true).await;
        let generation = pb.build_tick().session_generation;
        pb.fetch_missing_subtitles("a", generation);
        let selected = vec![SubtitleCueDto {
            index: 0,
            start_ms: 0,
            end_ms: 500,
            text: "手动选择".into(),
        }];
        pb.set_active_subtitle_cues_for_version(Some("a"), selected.clone());
        settle(&pb, "a", false).await;
        assert_eq!(pb.subtitle_context().2, selected);
        pb.reset_subtitle_lookups();
        assert!(pb.subtitle_lookup(generation, "b", true, true).is_none());
        pb.inner.lock().session_generation += 1;
        pb.fetch_missing_subtitles("a", generation + 1);
        assert!(pb.subtitle_lookup(generation, "a", false, false).is_none());
        settle(&pb, "a", false).await;
        assert_eq!(pb.subtitle_context().2, selected);
        tasks.shutdown();
        pb.shutdown().await;
    }
}
