//! Share a bounded playback prefix with the optional loudness meter.
use super::*;
use crate::player::stream_cache::{read_prefix, CachedAudio, Target};
use crate::services::speech_engine::decode_level_preview;
use std::sync::atomic::AtomicBool;

const MAX_PREFIX: usize = 4 * 1024 * 1024;

#[derive(Default)]
pub(super) struct PreviewState {
    current: Option<Arc<AtomicBool>>,
    next: Option<Arc<AtomicBool>>,
    // Associated exclusively with the existing, source-checked prefetch entry.
    pub(super) next_gain: Option<f64>,
    pub(super) next_audio: Option<Arc<CachedAudio>>,
    pub(super) current_bytes: Option<Arc<[u8]>>,
}

impl PreviewState {
    pub(super) fn clear_next(&mut self) {
        if let Some(job) = self.next.take() {
            job.store(true, Ordering::Release);
        }
        self.next_audio = None;
        self.next_gain = None;
    }

    pub(super) fn cancel_current(&mut self) {
        if let Some(job) = self.current.take() {
            job.store(true, Ordering::Release);
        }
    }

    pub(super) fn cancel(&mut self) {
        self.current_bytes = None;
        for job in [self.current.take(), self.next.take()]
            .into_iter()
            .flatten()
        {
            job.store(true, Ordering::Release);
        }
    }

    fn start(&mut self, next: bool) -> Arc<AtomicBool> {
        let slot = if next {
            &mut self.next
        } else {
            &mut self.current
        };
        let flag = Arc::new(AtomicBool::new(false));
        if let Some(old) = slot.replace(flag.clone()) {
            old.store(true, Ordering::Release);
        }
        flag
    }
}

// Use the median of active 100 ms blocks. One bump or a long silent intro
// must not determine the whole track's gain. This is an estimate, not LUFS.
fn estimate(samples: &[f32]) -> Option<f64> {
    let mut levels = Vec::with_capacity(60);
    for block in samples.chunks_exact(3200) {
        let energy = block.iter().map(|&x| f64::from(x).powi(2)).sum::<f64>() / 1600.0;
        if energy.is_finite() && energy >= 1e-4 {
            levels.push(10.0 * energy.log10());
        }
    }
    if levels.len() < 6 {
        return None;
    }
    levels.sort_by(f64::total_cmp);
    Some((-23.0 - levels[levels.len() / 2]).clamp(-6.0, 3.0))
}

// Use average bitrate when available. Unknown/VBR sources have a bounded
// format-based budget, not a promise of a sample-exact ten seconds.
fn prefix_limit(src: &MediaSourceDto, duration_ms: Option<i64>, next: bool) -> usize {
    let seconds = if next { 10 } else { 6 };
    let rate = match (src.byte_size, duration_ms) {
        (Some(size), Some(ms)) if size > 0 && ms > 0 => size as f64 * 1000.0 / ms as f64,
        _ => match src.format.to_ascii_lowercase().as_str() {
            "mp3" | "ogg" | "opus" | "aac" | "m4a" => 40_000.0,
            "wav" | "wave" | "aif" | "aiff" => 192_000.0,
            _ => 160_000.0,
        },
    };
    ((rate * seconds as f64) as usize)
        .saturating_add(8192)
        .min(MAX_PREFIX)
}

impl PlaybackService {
    pub(super) fn refresh_track_level(&self) {
        let state = self.inner.lock();
        if !state.file_loaded_for_gen && state.state != "loading" {
            return;
        }
        let Some(source) = state.active_source.clone() else {
            return;
        };
        let (generation, duration) = (state.session_generation, state.duration_ms);
        drop(state);
        self.request_level(generation, source, None, duration, false);
    }

    pub(super) fn request_level(
        &self,
        generation: u64,
        source: MediaSourceDto,
        target: Option<Target>,
        duration: Option<i64>,
        next: bool,
    ) {
        let cancel = {
            let mut state = self.inner.lock();
            let cfg = &state.dsp_config;
            let warm = next && source.source_kind == "online_provider";
            if generation != state.session_generation
                || (!warm && (cfg.master_bypass || !cfg.track_normalization))
                || (!next && cfg.track_gain_db.is_some())
                || *self.shutdown_signal.borrow()
            {
                return;
            }
            state.preview.start(next)
        };
        let service = self.clone();
        spawn_bg_task(async move {
            let level = service
                .measure_opening(&source, target, duration, cancel.clone(), generation, next)
                .await;
            if cancel.load(Ordering::Acquire) || *service.shutdown_signal.borrow() {
                return;
            }
            if next {
                let mut state = service.inner.lock();
                if state.session_generation == generation
                    && !cancel.load(Ordering::Acquire)
                    && state
                        .prefetched_next
                        .as_ref()
                        .is_some_and(|(v, s, _, _)| *v == source.version_id && *s == source.id)
                {
                    state.preview.next_gain = level;
                }
            } else if let Some(db) = level {
                service.apply_level(generation, &source, db, &cancel).await;
            }
        });
    }

    async fn measure_opening(
        &self,
        source: &MediaSourceDto,
        target: Option<Target>,
        duration: Option<i64>,
        cancel: Arc<AtomicBool>,
        generation: u64,
        next: bool,
    ) -> Option<f64> {
        if cancel.load(Ordering::Acquire) {
            return None;
        }
        let local = if source.source_kind == "online_provider" {
            None
        } else {
            let path = source.absolute_path.as_deref()?;
            if path.ends_with(".part") {
                return None;
            }
            Some(std::path::PathBuf::from(path))
        };
        let cached = if !next && local.is_none() {
            self.inner.lock().preview.current_bytes.clone()
        } else {
            None
        };
        let bytes = if cached.is_some() {
            cached
        } else if local.is_none() {
            let target = match target {
                Some(t) => t,
                None => {
                    let resolved = self
                        .provider
                        .resolve_media(
                            &ProviderMediaRef {
                                provider: source.provider.clone()?,
                                source_work_id: source.source_work_id.clone()?,
                                remote_file_id: source.remote_file_id.clone()?,
                                remote_relative_path: source
                                    .remote_relative_path
                                    .clone()
                                    .unwrap_or_default(),
                            },
                            MediaPurpose::Play,
                            false,
                        )
                        .await
                        .ok()?;
                    (resolved.url, resolved.headers)
                }
            };
            if cancel.load(Ordering::Acquire) {
                return None;
            }
            let client = self.provider.build_download_client().ok()?;
            let (bytes, playable) = read_prefix(
                &client,
                &target,
                prefix_limit(source, duration, next),
                &cancel,
            )
            .await?;
            if next {
                let mut state = self.inner.lock();
                if generation != state.session_generation
                    || cancel.load(Ordering::Acquire)
                    || !state
                        .prefetched_next
                        .as_ref()
                        .is_some_and(|(v, s, _, _)| *v == source.version_id && *s == source.id)
                {
                    return None;
                }
                // Playback needn't wait for a separate decoder to finish.
                state.preview.next_audio = playable;
                if !state.dsp_config.track_normalization || state.dsp_config.master_bypass {
                    return None;
                }
            }
            Some(bytes)
        } else {
            None
        };
        tokio::task::spawn_blocking(move || {
            if cancel.load(Ordering::Acquire) {
                return None;
            }
            let temp = tempfile::tempdir().ok()?;
            let path = if let Some(bytes) = bytes {
                let file = temp.path().join("opening.bin");
                std::fs::write(&file, bytes).ok()?;
                file
            } else {
                local?
            };
            let pcm = decode_level_preview(&path, &temp.path().join("level.pcm"), &cancel).ok()?;
            estimate(&pcm)
        })
        .await
        .ok()?
    }

    async fn apply_level(
        &self,
        generation: u64,
        source: &MediaSourceDto,
        db: f64,
        cancel: &AtomicBool,
    ) {
        let _load = self.load_operation.lock().await;
        let valid = |state: &PlaybackStateInner| {
            !cancel.load(Ordering::Acquire)
                && generation == state.session_generation
                && !*self.shutdown_signal.borrow()
                && state.dsp_config.track_normalization
                && !state.dsp_config.master_bypass
                && state.current_version_id.as_ref() == Some(&source.version_id)
                && state
                    .active_source
                    .as_ref()
                    .is_some_and(|s| s.id == source.id)
        };
        let mut config = {
            let state = self.inner.lock();
            if !valid(&state) {
                return;
            }
            state.dsp_config.clone()
        };
        config.track_gain_db = Some(db);
        let graph = build_lavfi_graph(&config);
        if self.mpv.set_audio_filters(&graph).await.is_err() {
            return;
        }
        {
            let mut state = self.inner.lock();
            if !valid(&state) {
                return;
            }
            state.dsp_config.track_gain_db = Some(db);
            state.audio_telemetry.active_filter_graph = graph;
            state.audio_telemetry.active_dsp_summary = summarize_dsp_chain(&config);
        }
        self.emit_snapshot();
    }

    pub async fn set_track_normalization(&self, enabled: bool) -> AppResult<PlaybackSnapshot> {
        let mut config = self.inner.lock().dsp_config.clone();
        config.track_normalization = enabled;
        if enabled {
            config.master_bypass = false;
        }
        self.update_dsp_config(config, None).await?;
        self.get_snapshot()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::{
        matchers::{header, method},
        Mock, MockServer, ResponseTemplate,
    };

    #[test]
    fn silent_or_unrepresentative_openings_do_not_request_a_boost() {
        assert_eq!(estimate(&[0.0; 3200]), None);
        assert_eq!(estimate(&vec![0.001; 3200 * 60]), None);
        let mut blocks = vec![0.0; 3200 * 60];
        blocks[0..3200].fill(0.9);
        assert_eq!(estimate(&blocks), None);
        blocks[3200..32000].fill(0.02);
        assert_eq!(estimate(&blocks), Some(3.0));
        blocks.fill(0.4);
        assert_eq!(estimate(&blocks), Some(-6.0));
    }

    #[tokio::test]
    async fn online_prefix_is_bounded_even_if_server_ignores_range_and_decodes_in_stereo() {
        let fixture = include_bytes!("../../../../tests/fixtures/audio/stereo_lr_check.mp3");
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(header("range", "bytes=0-40959"))
            .respond_with(ResponseTemplate::new(200).set_body_bytes(fixture.to_vec()))
            .expect(1)
            .mount(&server)
            .await;
        let cancel = AtomicBool::new(false);
        let (bytes, playable) = read_prefix(
            &reqwest::Client::builder().no_proxy().build().unwrap(),
            &(server.uri(), vec![]),
            40960,
            &cancel,
        )
        .await
        .unwrap();
        assert_eq!(bytes.len(), 40960);
        assert!(playable.is_none());
        let tmp = tempfile::tempdir().unwrap();
        let input = tmp.path().join("opening.bin");
        std::fs::write(&input, bytes).unwrap();
        let samples = decode_level_preview(&input, &tmp.path().join("level.pcm"), &cancel).unwrap();
        assert!(
            (5 * 32000..=6 * 32000).contains(&samples.len()),
            "{}",
            samples.len()
        );
        assert_eq!(estimate(&samples), Some(-6.0));
    }

    #[test]
    fn matching_is_opt_in_and_measurements_are_never_persisted_in_a_profile() {
        let mut cfg = DspConfigDto {
            track_normalization: true,
            track_gain_db: Some(-6.0),
            limiter_enabled: false,
            ..DspConfigDto::default()
        };
        let graph = build_lavfi_graph(&cfg);
        assert!(graph.contains("aeval=") && graph.contains("alimiter="));
        let mut saved = serde_json::to_value(&cfg).unwrap();
        assert_eq!(saved["trackNormalization"], true);
        assert!(saved.get("trackGainDb").is_none());
        saved.as_object_mut().unwrap().remove("trackNormalization");
        let legacy: DspConfigDto = serde_json::from_value(saved).unwrap();
        assert!(!legacy.track_normalization && legacy.track_gain_db.is_none());
        cfg.master_bypass = true;
        assert!(build_lavfi_graph(&cfg).is_empty());
    }
}
