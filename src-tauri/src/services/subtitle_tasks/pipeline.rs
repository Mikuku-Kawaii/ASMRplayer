//! Playback jobs share one recognizer and one translation queue. The editable
//! document is owned by the track, never by an outstanding HTTP request.
use super::*;
use crate::domain::{MediaSourceDto, QueueItemDto};
use futures_util::{stream::FuturesUnordered, StreamExt};
use std::collections::{BTreeMap, BTreeSet};
use tokio::sync::Notify;

#[derive(Clone, Debug, PartialEq)]
pub(crate) struct AutomaticAttempt {
    generation: u64,
    lookup: u64,
    fetch_first: bool,
    version: String,
    settings: RecognitionSettings,
    next: Option<Next>,
}

#[derive(Clone, Debug, PartialEq)]
struct Next {
    id: String,
    version: String,
    preferred: Option<String>,
    position: i64,
    title: String,
    duration: Option<i64>,
}

impl From<QueueItemDto> for Next {
    fn from(item: QueueItemDto) -> Self {
        Self {
            id: item.id,
            version: item.version_id,
            preferred: item.preferred_source_id,
            position: if item.completed {
                0
            } else {
                item.position_ms.max(0)
            },
            title: item.track_title,
            duration: item.duration_ms,
        }
    }
}

#[derive(Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct LaneProgress {
    phase: String,
    completed: usize,
    total: usize,
    state: String,
    error: Option<String>,
    track_title: Option<String>,
}

#[derive(Clone, Copy, PartialEq)]
pub(super) enum Lane {
    Recognition,
    Translation,
    NextRecognition,
    NextTranslation,
}

impl SubtitleTaskService {
    pub(super) fn lane(&self, lane: Lane, progress: LaneProgress) {
        let mut task = self.task.lock();
        let snap = &mut task.snapshot;
        if lane == Lane::Recognition || (lane == Lane::Translation && snap.recognition.is_none()) {
            snap.phase = progress.phase.clone();
            snap.completed = progress.completed;
            snap.total = progress.total;
        }
        let slot = match lane {
            Lane::Recognition => &mut snap.recognition,
            Lane::Translation => &mut snap.translation,
            Lane::NextRecognition => &mut snap.next_recognition,
            Lane::NextTranslation => &mut snap.next_translation,
        };
        *slot = Some(progress);
    }
}

struct Document {
    doc: SubtitleDocument,
    expected: Vec<SubtitleCueDto>,
    done: bool,
    fresh: BTreeSet<usize>,
}

pub(super) struct Track {
    data: Mutex<Document>,
    changed: Notify,
    pub(super) version: String,
    generation: u64,
    lookup: u64,
    pub(super) settings: RecognitionSettings,
    pub(super) automatic: bool,
    follow_playback: bool,
    recognize: bool,
    translate: bool,
    source: Option<MediaSourceDto>,
    duration: i64,
    next: Option<Next>,
    pub(super) cancel: Arc<AtomicBool>,
}

impl Track {
    fn report(
        &self,
        service: &SubtitleTaskService,
        translation: bool,
        phase: &str,
        completed: usize,
        total: usize,
        state: &str,
        error: Option<String>,
    ) {
        let lane = match (self.next.is_some(), translation) {
            (false, false) => Lane::Recognition,
            (false, true) => Lane::Translation,
            (true, false) => Lane::NextRecognition,
            (true, true) => Lane::NextTranslation,
        };
        service.lane(
            lane,
            LaneProgress {
                phase: phase.into(),
                completed,
                total,
                state: state.into(),
                error,
                track_title: self.next.as_ref().map(|n| n.title.clone()),
            },
        );
    }

    pub(super) fn progress(
        &self,
        service: &SubtitleTaskService,
        phase: &str,
        count: usize,
        total: usize,
    ) {
        self.report(service, false, phase, count, total, "running", None);
    }

    fn position(&self, service: &SubtitleTaskService) -> i64 {
        if let Some(next) = &self.next {
            return next.position;
        }
        if service
            .playback
            .current_version_for_generation(self.generation)
            .as_deref()
            == Some(&self.version)
        {
            service.playback.build_tick().position_ms.max(0)
        } else {
            0
        }
    }

    pub(super) fn completed_in(&self, range: &std::ops::Range<usize>) -> usize {
        self.data
            .lock()
            .doc
            .completed_chunks
            .range(range.clone())
            .count()
    }
    pub(super) fn valid(&self, service: &SubtitleTaskService) -> bool {
        if self.cancel.load(Ordering::SeqCst) {
            return false;
        }
        if !self.automatic {
            return true;
        }
        let now = service.playback.build_tick();
        now.session_generation == self.generation
            && service.playback.subtitle_lookup(
                self.generation,
                &self.version,
                self.next.is_some(),
                false,
            ) == Some(self.lookup)
            && (now.state == "playing"
                || now.state == "paused" && self.settings.recognize_while_paused)
            && if let Some(next) = &self.next {
                service
                    .playback
                    .next_for_preparation(self.generation)
                    .map(Next::from)
                    .as_ref()
                    == Some(next)
            } else {
                service
                    .playback
                    .current_version_for_generation(self.generation)
                    .as_deref()
                    == Some(&self.version)
            }
    }

    fn publish(&self, service: &SubtitleTaskService, data: &mut Document) {
        if self.next.is_none() {
            service.publish(&data.doc, self.generation, &mut data.expected);
            service.set_review_pending(&self.version, data.doc.review_pending_count());
        }
    }

    // The lock only covers merging, persistence and ordered publication. Neither
    // decoding nor waiting for a provider can hold it.
    pub(super) fn commit_chunk(
        &self,
        service: &SubtitleTaskService,
        chunk: usize,
        total: usize,
        cues: Vec<(SubtitleCueDto, crate::domain::asr::AsrRecord)>,
        context_ms: i64,
    ) -> AppResult<()> {
        if !self.valid(service) {
            return Err(error("已取消识别"));
        }
        let mut data = self.data.lock();
        let Document { doc, fresh, .. } = &mut *data;
        if service.db.audio_subtitle_key(&self.version)? != doc.source_key {
            return Err(error("音源已变化，请重新开始识别"));
        }
        for (cue, record) in cues {
            doc.asr_records.insert(cue.index, record);
            doc.original.push(cue);
        }
        doc.original.sort_by_key(|c| c.start_ms);
        deduplicate_audio_overlap(doc);
        for cue in doc.original.iter().filter(|c| c.index / 1000 == chunk) {
            if let Some(record) = doc.asr_records.get_mut(&cue.index) {
                super::super::dialogue_review::finish_local_attempts(cue, record, context_ms);
            }
        }
        doc.completed_chunks.insert(chunk);
        doc.recognition_complete = doc.completed_chunks.len() == total;
        fresh.insert(chunk);
        service.db.save_subtitle_progress(doc, |doc| {
            phrasing::join_windows(doc, fresh, chunk, context_ms);
            super::super::subtitle_preferences::apply_rules(doc, &self.settings.preferences);
        })?;
        if doc.recognition_complete && self.next.is_none() {
            if let Ok(ctx) = service.subtitle_work_context(Some(&doc.version_id)) {
                service.playback.notify_affinity(&ctx.work_id);
            }
        }
        self.publish(service, &mut data);
        drop(data);
        self.changed.notify_one();
        Ok(())
    }

    pub(super) fn chunks(&self, total: usize) -> std::ops::Range<usize> {
        if let Some(next) = &self.next {
            if self.settings.next_recognition_seconds > 0 {
                return prefetch_chunks(
                    next.position,
                    self.settings.next_recognition_seconds,
                    total,
                );
            }
        }
        0..total
    }
    pub(super) fn choose_chunk(
        &self,
        service: &SubtitleTaskService,
        total: usize,
        forward_only: bool,
    ) -> Option<usize> {
        let position = self.position(service);
        let at = (position / CHUNK_MS) as usize;
        let range = self.chunks(total);
        let data = self.data.lock();
        let done = &data.doc.completed_chunks;
        // If the first words after a seek could belong to the preceding
        // window, resolve that one boundary before continuing far ahead.
        if self.next.is_none()
            && at > 0
            && at < total
            && done.contains(&at)
            && !done.contains(&(at - 1))
            && data.doc.original.iter().any(|cue| {
                cue.index / 1000 == at
                    && cue.start_ms <= at as i64 * CHUNK_MS + 480
                    && phrasing::waiting_for_neighbour(&data.doc, cue)
            })
        {
            return Some(at - 1);
        }
        let ahead = range.start.max(at.min(range.end))..range.end;
        let behind = range.start..at.min(range.end);
        ahead
            .chain(behind.take(if forward_only { 0 } else { usize::MAX }))
            .find(|i| !done.contains(i))
    }
}

impl SubtitleTaskService {
    pub(crate) async fn automatic_step(&self, attempted: &mut Option<AutomaticAttempt>) {
        let tick = self.playback.build_tick();
        if self.stopping.load(Ordering::SeqCst) {
            return;
        }
        // Do not start work for a paused session restored at application launch.
        // Clearing a stopped attempt lets playback resume from its saved chunks.
        if tick.state != "playing" {
            if attempted
                .as_ref()
                .is_some_and(|p| !p.settings.recognize_while_paused || tick.state != "paused")
            {
                *attempted = None;
            }
            return;
        }
        {
            let task = self.task.lock();
            if task.cancel.is_some() {
                if !task.snapshot.automatic {
                    *attempted = None;
                }
                return;
            }
            if task.snapshot.state == "cancelled" {
                *attempted = None;
            }
        }
        let generation = tick.session_generation;
        let Some(version) = self.playback.current_version_for_generation(generation) else {
            return;
        };
        let Ok(settings) = self.recognition.settings() else {
            return;
        };
        if *self.suppressed_generation.lock() == Some(generation)
            || settings.auto_recognition == AutoRecognitionMode::Off && !settings.auto_translation
        {
            *attempted = None;
            return;
        }
        // A pending lookup is not a failed attempt. Leave the plan retryable until
        // playback has published a match or exhausted the available sources.
        let fetch_first = super::super::subtitle_packs::enabled(&self.db);
        let Some(lookup) = self
            .playback
            .subtitle_lookup(generation, &version, false, fetch_first)
        else {
            return;
        };
        // A slow next track must not delay work on the current one.
        let next = self
            .next_target(generation, &version, &settings)
            .filter(|n| {
                self.playback
                    .subtitle_lookup(generation, &n.version, true, fetch_first)
                    .is_some()
            });
        let plan = AutomaticAttempt {
            generation,
            lookup,
            fetch_first,
            version: version.clone(),
            settings: settings.clone(),
            next,
        };
        if attempted.as_ref() == Some(&plan) {
            return;
        }
        *attempted = Some(plan.clone());
        if !fetch_first
            && settings.auto_recognition != AutoRecognitionMode::All
            && self.prepare(std::slice::from_ref(&version)).await.is_err()
        {
            return;
        }
        let cancel = Arc::new(AtomicBool::new(false));
        let Ok(current) = self.playback_track(&plan, None, cancel.clone()) else {
            return;
        };
        // A missing model on one track must not prevent translating another.
        let next = plan
            .next
            .as_ref()
            .and_then(|n| {
                self.playback_track(&plan, Some(n.clone()), Arc::new(AtomicBool::new(false)))
                    .ok()
            })
            .filter(|track| track.recognize || track.translate);
        let mut task = self.task.lock();
        if self.stopping.load(Ordering::SeqCst)
            || task.cancel.is_some()
            || *self.suppressed_generation.lock() == Some(generation)
            || !current.valid(self)
            || self.recognition.settings().ok().as_ref() != Some(&settings)
        {
            *attempted = None;
            return;
        }
        {
            let mut data = current.data.lock();
            if !fetch_first
                && settings.auto_recognition == AutoRecognitionMode::All
                && !data.doc.original.is_empty()
            {
                let Document { doc, expected, .. } = &mut *data;
                self.publish(doc, generation, expected);
            }
        }
        if !current.recognize && !current.translate && next.is_none() {
            return;
        }
        task.snapshot = SubtitleTaskSnapshot {
            automatic: true,
            version_id: Some(version),
            state: "running".into(),
            tracks_total: 1,
            phase: if current.recognize {
                "识别原文"
            } else if current.translate {
                "翻译字幕"
            } else {
                "下一首预识别"
            }
            .into(),
            ..Default::default()
        };
        task.cancel = Some(cancel.clone());
        drop(task);
        let svc = self.clone();
        tokio::spawn(async move {
            let work = svc.run_tracks(&current, next.as_ref());
            tokio::pin!(work);
            let outcome = loop {
                tokio::select! {
                    result = &mut work => break result,
                    _ = tokio::time::sleep(Duration::from_millis(200)) => {
                        let settings_changed = svc.recognition.settings().is_ok_and(|s| {
                            s.auto_recognition != settings.auto_recognition ||
                            s.preferences != settings.preferences ||
                            (!settings.auto_translation && s.auto_translation) ||
                            !s.recognize_while_paused && svc.playback.build_tick().state == "paused"
                        });
                        if !current.valid(&svc) || settings_changed || svc.stopping.load(Ordering::SeqCst) {
                            cancel.store(true, Ordering::SeqCst);
                        }
                        if let Some(n) = &next {
                            if cancel.load(Ordering::SeqCst) || !n.valid(&svc)
                                || svc.recognition.settings().is_ok_and(|s| !s.recognize_next || s.next_recognition_seconds != settings.next_recognition_seconds)
                            { n.cancel.store(true, Ordering::SeqCst); }
                        }
                    }
                }
            };
            let mut task = svc.task.lock();
            let cancelled = cancel.load(Ordering::SeqCst);
            task.snapshot.state = if cancelled {
                "cancelled"
            } else if outcome.is_err() {
                "failed"
            } else {
                "completed"
            }
            .into();
            task.snapshot.error = if cancelled {
                None
            } else {
                outcome.err().map(|e| e.message)
            };
            task.snapshot.tracks_completed = usize::from(task.snapshot.state == "completed");
            task.cancel = None;
        });
    }

    fn next_target(
        &self,
        generation: u64,
        current: &str,
        settings: &RecognitionSettings,
    ) -> Option<Next> {
        if !settings.recognize_next || settings.auto_recognition == AutoRecognitionMode::Off {
            return None;
        }
        let item = self.playback.next_for_preparation(generation)?;
        if item.version_id == current {
            return None;
        }
        // Give playback first use of remote bandwidth. Local files can be
        // prepared as soon as playback has enough subtitles.
        if !item.has_local {
            let tick = self.playback.build_tick();
            if tick.duration_ms?.saturating_sub(tick.position_ms) > 60_000 {
                return None;
            }
        }
        Some(item.into())
    }

    fn playback_track(
        &self,
        plan: &AutomaticAttempt,
        next: Option<Next>,
        cancel: Arc<AtomicBool>,
    ) -> AppResult<Arc<Track>> {
        let version = next.as_ref().map_or(&plan.version, |n| &n.version);
        let mut settings = plan.settings.clone();
        settings.full_text_review = false;
        settings.preferences = settings
            .preferences
            .for_work(&self.subtitle_work_context(Some(version))?.work_id);
        let (_, _, expected, active) = self.playback.subtitle_context();
        let lookup = if next.is_some() {
            self.playback
                .subtitle_lookup(plan.generation, version, true, false)
                .ok_or_else(|| error("正在抓取下一首字幕"))?
        } else {
            plan.lookup
        };
        // With discovery enabled even "all" must not replace a usable external
        // subtitle with a previously recognized transcript.
        let mut doc = if plan.fetch_first {
            let cues = if next.is_some() {
                self.playback
                    .prepared_subtitles(plan.generation, version)
                    .unwrap_or_default()
            } else {
                expected.clone()
            };
            self.document_from_cues(version, cues)?
        } else {
            self.task_document(version, &settings, true)?
        };
        let duration = next
            .as_ref()
            .map_or_else(|| self.playback.build_tick().duration_ms, |n| n.duration)
            .unwrap_or(0);
        let needs_audio = if doc.recognition_complete {
            false
        } else if plan.fetch_first {
            // An unreadable attachment is a miss, not a reason to suppress ASR.
            settings.auto_recognition != AutoRecognitionMode::Off
                && !doc.source_key.starts_with("external:")
                && doc.reference_subtitles.is_empty()
        } else {
            self.automatic_recognition_allowed(&doc, &settings)?
        };
        let mut recognize = needs_audio
            && self
                .recognition
                .require_engine_for(&settings.preferences.recognition_engine)
                .is_ok();
        if let Some(n) = &next {
            if settings.next_recognition_seconds > 0 {
                let total = if duration > 0 {
                    ((duration + CHUNK_MS - 1) / CHUNK_MS) as usize
                } else {
                    usize::MAX
                };
                recognize &= prefetch_chunks(n.position, settings.next_recognition_seconds, total)
                    .any(|i| !doc.completed_chunks.contains(&i));
            }
        }
        let source = if recognize {
            let preferred = next.as_ref().and_then(|n| n.preferred.as_ref());
            if next.is_none() && active.is_some() {
                active
            } else {
                self.playback
                    .list_sources_for_version(version)?
                    .into_iter()
                    .find(|s| {
                        s.availability == "available" && preferred.is_none_or(|id| id == &s.id)
                    })
            }
        } else {
            None
        };
        recognize &= source.is_some();
        let key = super::super::subtitle_preferences::translation_key(&settings);
        let matches = doc.translation_key == key;
        let translate = settings.auto_translation
            && (next.is_none() || settings.next_translation != "off")
            && !has_chinese_translation_source(&doc)
            && !(matches
                && settings.structured_cloud()
                && doc
                    .translation_failures
                    .values()
                    .any(|r| r == refusal_reason(&settings)))
            && (recognize
                || doc.original.iter().any(|c| {
                    doc.can_translate_cue(c)
                        && !doc.translation_corrections.contains_key(&c.index)
                        && doc.trusted_reference(c.index).is_none()
                        && (!matches
                            || doc.translation_for_cue(c).is_none()
                                && !doc.translation_failures.contains_key(&c.index))
                        && eligible_range(&next, &settings, c)
                }));
        if translate && !matches {
            doc.clear_automatic_translations();
            doc.translation_key = key;
        }
        if recognize || translate {
            doc.prepare_dialogue_only();
            super::super::subtitle_preferences::apply_rules(&mut doc, &settings.preferences);
        }
        Ok(Arc::new(Track {
            version: version.clone(),
            generation: plan.generation,
            lookup,
            automatic: true,
            follow_playback: true,
            data: Mutex::new(Document {
                doc,
                expected: if next.is_some() { vec![] } else { expected },
                done: !recognize,
                fresh: BTreeSet::new(),
            }),
            changed: Notify::new(),
            recognize,
            translate,
            source,
            duration,
            settings,
            next,
            cancel,
        }))
    }
}

fn eligible_range(
    next: &Option<Next>,
    settings: &RecognitionSettings,
    cue: &SubtitleCueDto,
) -> bool {
    next.as_ref().is_none_or(|n| {
        settings.next_translation == "all"
            || (cue.end_ms > n.position && cue.start_ms < n.position + 60_000)
    })
}

impl SubtitleTaskService {
    /// The manual "translate" action can start from empty audio too. Keep
    /// recognition-only and full transcript review as explicit manual actions.
    #[allow(clippy::too_many_arguments)]
    pub(super) async fn stream_manual(
        &self,
        doc: SubtitleDocument,
        generation: u64,
        expected: Vec<SubtitleCueDto>,
        source: Option<MediaSourceDto>,
        duration: i64,
        settings: RecognitionSettings,
        cancel: Arc<AtomicBool>,
        follow_playback: bool,
    ) -> AppResult<()> {
        let recognize = !doc.recognition_complete && (follow_playback || doc.original.is_empty());
        let track = Arc::new(Track {
            version: doc.version_id.clone(),
            generation,
            lookup: 0,
            automatic: false,
            follow_playback,
            recognize,
            translate: true,
            source,
            duration,
            settings,
            next: None,
            cancel,
            changed: Notify::new(),
            data: Mutex::new(Document {
                doc,
                expected,
                done: !recognize,
                fresh: Default::default(),
            }),
        });
        self.run_tracks(&track, None).await
    }

    async fn run_tracks(&self, current: &Arc<Track>, next: Option<&Arc<Track>>) -> AppResult<()> {
        // join! intentionally lets the other lane finish after a refusal, timeout
        // or worker error. No unbounded channel of raw audio or stale requests.
        let audio = async {
            let first = self.audio_pass(current, next.is_some(), None).await;
            let backfill = first.is_ok()
                && current.recognize
                && next.is_some()
                && !current.data.lock().doc.recognition_complete;
            if !backfill {
                current.finish_audio(self, &first);
            }
            let ahead = if let Some(n) = next {
                let result = self.audio_pass(n, false, Some(current.clone())).await;
                n.finish_audio(self, &result);
                result
            } else {
                Ok(())
            };
            if backfill {
                let result = self.audio_pass(current, false, None).await;
                current.finish_audio(self, &result);
                result?;
            }
            first.and(ahead)
        };
        let translation = async {
            current.translate_all(self).await?;
            if let Some(n) = next {
                n.translate_all(self).await?;
            }
            Ok(())
        };
        let (a, t) = tokio::join!(audio, translation);
        a.and(t)
    }

    async fn audio_pass(
        &self,
        track: &Arc<Track>,
        forward_only: bool,
        priority: Option<Arc<Track>>,
    ) -> AppResult<()> {
        if !track.recognize || !track.valid(self) {
            return Ok(());
        }
        let source = track
            .source
            .as_ref()
            .ok_or_else(|| error("音源尚未就绪，请开始播放后重试"))?;
        let (uri, headers) = self.analysis_source(source, &track.cancel).await?;
        let svc = self.clone();
        let track = track.clone();
        tokio::task::spawn_blocking(move || {
            let duration = if track.duration > 0 {
                track.duration
            } else {
                probe_duration(&uri, &headers, &track.cancel)?
            };
            let doc = track.data.lock().doc.clone();
            let pass = Pass {
                track: &track,
                forward_only,
                priority,
            };
            svc.recognize(
                doc,
                track.generation,
                vec![],
                &uri,
                &headers,
                duration,
                track.automatic,
                &track.cancel,
                &track.settings.preferences,
                Some(pass),
            )
            .map(|_| ())
        })
        .await
        .map_err(|_| error("识别任务异常结束，已保存片段可继续"))?
    }

    pub(super) async fn analysis_source(
        &self,
        source: &MediaSourceDto,
        cancel: &AtomicBool,
    ) -> AppResult<(String, Vec<(String, String)>)> {
        if let Some(path) = &source.absolute_path {
            if path.ends_with(".part") || !std::path::Path::new(path).is_file() {
                return Err(error("本地音源不可用"));
            }
            return Ok((path.clone(), Vec::new()));
        }
        let media = ProviderMediaRef {
            provider: source.provider.clone().unwrap_or_else(|| "asmr_one".into()),
            source_work_id: source.source_work_id.clone().unwrap_or_default(),
            remote_file_id: source.remote_file_id.clone().unwrap_or_default(),
            remote_relative_path: source.remote_relative_path.clone().unwrap_or_default(),
        };
        let resolved = tokio::select! {
            result=self.provider.resolve_media(&media,MediaPurpose::Play,false)=>result?,
            _=wait_cancel(cancel)=>return Err(error("已取消"))
        };
        Ok((resolved.url, resolved.headers))
    }
}

pub(super) struct Pass<'a> {
    pub track: &'a Track,
    forward_only: bool,
    priority: Option<Arc<Track>>,
}

impl Pass<'_> {
    pub(super) fn chunk(&self, service: &SubtitleTaskService, total: usize) -> Option<usize> {
        if let Some(current) = &self.priority {
            // Seeking into a hole while preparing the next track returns the
            // recognizer to the current track at the very next chunk boundary.
            let position = current.position(service);
            let data = current.data.lock();
            if current.recognize
                && !data.doc.recognition_complete
                && !data
                    .doc
                    .completed_chunks
                    .contains(&((position / CHUNK_MS) as usize))
            {
                return None;
            }
        }
        self.track.choose_chunk(service, total, self.forward_only)
    }
}

impl Track {
    fn finish_audio(&self, svc: &SubtitleTaskService, result: &AppResult<()>) {
        let mut data = self.data.lock();
        data.done = true;
        if self.recognize {
            let mut task = svc.task.lock();
            if !self.automatic && task.snapshot.tracks_total == 1 {
                task.stop_timer();
            }
            let progress = if self.next.is_some() {
                &mut task.snapshot.next_recognition
            } else {
                &mut task.snapshot.recognition
            };
            let progress = progress.get_or_insert_with(|| LaneProgress {
                phase: "识别原文".into(),
                track_title: self.next.as_ref().map(|n| n.title.clone()),
                ..Default::default()
            });
            progress.state = if self.cancel.load(Ordering::SeqCst) {
                "cancelled"
            } else if result.is_err() {
                "failed"
            } else {
                "completed"
            }
            .into();
            progress.error = result.as_ref().err().map(|e| e.message.clone());
        }
        drop(data);
        self.changed.notify_one();
    }

    fn translation_allowed(&self, svc: &SubtitleTaskService) -> bool {
        if !self.valid(svc) {
            return false;
        }
        if !self.follow_playback {
            return true;
        }
        let tick = svc.playback.build_tick();
        if tick.session_generation != self.generation
            || !(tick.state == "playing"
                || tick.state == "paused" && self.settings.recognize_while_paused)
        {
            return false;
        }
        svc.recognition.settings().is_ok_and(|s| {
            s.auto_translation
                && s.translation_provider == self.settings.translation_provider
                && (self.next.is_none()
                    || (s.recognize_next && s.next_translation == self.settings.next_translation))
        })
    }

    fn translation_progress(
        &self,
        svc: &SubtitleTaskService,
        data: &Document,
        state: &str,
        message: Option<String>,
    ) {
        let mut completed = 0;
        let mut total = 0;
        for cue in &data.doc.original {
            if eligible_range(&self.next, &self.settings, cue) && data.doc.can_translate_cue(cue) {
                total += 1;
                completed += usize::from(data.doc.translation_for_cue(cue).is_some());
            }
        }
        self.report(svc, true, "翻译字幕", completed, total, state, message);
    }

    async fn translate_all(&self, svc: &SubtitleTaskService) -> AppResult<()> {
        if !self.translate {
            return Ok(());
        }
        self.translation_progress(svc, &self.data.lock(), "running", None);
        let result = tokio::select! {
            result=self.translate_ready(svc)=>result,
            _=async {
                while self.translation_allowed(svc) { tokio::time::sleep(Duration::from_millis(100)).await; }
            }=>Err(error("已取消"))
        };
        let cancelled = !self.translation_allowed(svc);
        let state = if cancelled {
            "cancelled"
        } else if result.is_err() {
            "failed"
        } else {
            "completed"
        };
        self.translation_progress(
            svc,
            &self.data.lock(),
            state,
            if cancelled {
                None
            } else {
                result.as_ref().err().map(|e| e.message.clone())
            },
        );
        if cancelled && self.follow_playback && !self.cancel.load(Ordering::SeqCst) {
            Ok(())
        } else {
            result
        }
    }

    async fn translate_ready(&self, svc: &SubtitleTaskService) -> AppResult<()> {
        let settings = &self.settings;
        let limit = if settings.translation_provider == "ollama" {
            settings.local_concurrency
        } else {
            settings.cloud_concurrency
        };
        let mut pending = FuturesUnordered::new();
        let mut sent = BTreeMap::new();
        let mut checked = !self.follow_playback;
        let mut failures = 0;
        let mut first_error = None;
        loop {
            if !self.translation_allowed(svc) {
                return Err(error("已取消"));
            }
            let done = {
                let mut data = self.data.lock();
                self.translate_sounds(svc, &mut data)?;
                while first_error.is_none() && pending.len() < limit {
                    let batch = self.batch(&data, self.position(svc), &sent);
                    if batch.is_empty() {
                        break;
                    }
                    let ids = batch.iter().map(|line| line.id).collect::<Vec<_>>();
                    let context = translation_context(&data.doc, &ids);
                    for line in &batch {
                        sent.insert(line.id, line.text.clone());
                    }
                    pending.push(async move {
                        let result = match settings.translation_provider.as_str() {
                            "ollama" | "gemini" | "openai" => {
                                svc.recognition
                                    .translate_structured_batch(settings, &batch, &context)
                                    .await
                            }
                            "deepseek" => {
                                svc.recognition
                                    .translate_deepseek_batch(settings, &batch, &context)
                                    .await
                            }
                            _ => Err(error("请选择翻译服务")),
                        };
                        (batch, result)
                    });
                }
                self.translation_progress(svc, &data, "running", None);
                data.done
            };
            if pending.is_empty() {
                if let Some(err) = first_error {
                    return Err(err);
                }
                if done {
                    break;
                }
            }
            if !pending.is_empty() && !checked {
                // Startup/service probing belongs exclusively to this lane.
                svc.recognition
                    .prepare_translation_service(settings)
                    .await?;
                svc.recognition.require_translation().await?;
                checked = true;
                if !self.translation_allowed(svc) {
                    return Err(error("已取消"));
                }
            }
            let (batch, result) = tokio::select! {
                Some(pair) = pending.next(), if !pending.is_empty() => pair,
                _ = self.changed.notified() => continue,
            };
            if !self.translation_allowed(svc) {
                return Err(error("已取消"));
            }
            // Do not issue any new requests after failure. Already dispatched
            // batches may finish out of order; keep their valid translations.
            match self.merge_result(svc, &batch, result) {
                Ok(items) => failures += items,
                Err(err) => {
                    first_error.get_or_insert(err);
                }
            }
        }
        if failures > 0 {
            return Err(error(&format!("已保存可用译文，仍有 {failures} 句未通过翻译检查；后续句子已继续处理，可增量重试待翻译句子")));
        }
        Ok(())
    }

    fn batch(
        &self,
        data: &Document,
        position: i64,
        sent: &BTreeMap<usize, String>,
    ) -> Vec<TranslationLine> {
        let doc = &data.doc;
        let start = if self.automatic {
            let after = doc.original.partition_point(|c| c.start_ms <= position);
            if after > 0 && doc.original[after - 1].end_ms > position {
                after - 1
            } else {
                after
            }
        } else {
            0
        };
        // Finish a forward batch before returning to skipped cues behind the cursor.
        for range in [start..doc.original.len(), 0..start] {
            let result = collect_translation_batch(doc, range, |cue, text| {
                eligible_range(&self.next, &self.settings, cue)
                    && !(self.automatic && doc.translation_failures.contains_key(&cue.index))
                    && (data.done || !phrasing::waiting_for_neighbour(doc, cue))
                    && sent.get(&cue.index).is_none_or(|old| old != text)
            });
            if !result.is_empty() {
                return result;
            }
        }
        vec![]
    }

    fn translate_sounds(&self, svc: &SubtitleTaskService, data: &mut Document) -> AppResult<()> {
        let doc = &mut data.doc;
        let mut changed = false;
        for cue in &doc.original {
            if eligible_range(&self.next, &self.settings, cue)
                && doc.translation_for_cue(cue).is_none()
                && doc.can_translate_cue(cue)
            {
                if let Some(sound) =
                    super::super::speech_segments::non_speech_translation(doc.original_text(cue))
                {
                    doc.translations.insert(cue.index, sound.to_owned());
                    changed = true;
                }
            }
        }
        if changed {
            svc.db.save_subtitle_progress(doc, |_| {})?;
            self.publish(svc, data);
        }
        Ok(())
    }

    fn merge_result(
        &self,
        svc: &SubtitleTaskService,
        batch: &[TranslationLine],
        result: AppResult<BTreeMap<usize, String>>,
    ) -> AppResult<usize> {
        let mut data = self.data.lock();
        let doc = &mut data.doc;
        if self.follow_playback
            && doc.source_key.starts_with("sensevoice:")
            && svc.db.audio_subtitle_key(&self.version)? != doc.source_key
        {
            return Err(error("音源已变化，请重新载入音轨"));
        }
        let mut missing = 0;
        // Recheck after merging any edits made while the request was in flight.
        svc.db.save_subtitle_progress(doc, |doc| {
            for line in batch {
                let id = line.id;
                if !doc.can_translate(id)
                    || doc.translation_text(id).is_some()
                    || !doc
                        .original
                        .iter()
                        .any(|c| c.index == id && doc.dialogue_text(c) == line.text)
                {
                    continue;
                }
                match &result {
                    Err(err) => {
                        let reason = if err.code == ErrorCode::TranslationBlocked {
                            refusal_reason(&self.settings)
                        } else {
                            "翻译请求失败"
                        };
                        doc.translation_failures.insert(id, reason.into());
                    }
                    Ok(values) => {
                        if let Some(text) = values.get(&id) {
                            const NOTE: &str = "译文含无法确认的原文片段，请听音核对。";
                            if text.contains("〔原文不清〕") {
                                let note = &mut doc.model_reviews.entry(id).or_default().note;
                                if note.is_empty() {
                                    *note = NOTE.into();
                                }
                            } else if let Some(review) = doc.model_reviews.get_mut(&id) {
                                if review.note == NOTE {
                                    review.note.clear();
                                }
                            }
                            doc.translations.insert(id, text.clone());
                            doc.translation_failures.remove(&id);
                        } else {
                            doc.translation_failures
                                .insert(id, "返回缺失或未通过结构与完整性检查".into());
                            missing += 1;
                        }
                    }
                }
            }
        })?;
        self.publish(svc, &mut data);
        result.map(|_| missing)
    }
}
