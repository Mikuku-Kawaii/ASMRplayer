# Haas-ja-v1.5 on Windows

The `haas_ja` engine runs Japanese recognition offline in its own `models/haas-ja-v1.5-int8` directory. It does not depend on a user Python installation, a GPU or another installed model. The desktop app explicitly downloads and verifies the files in [assets.json](assets.json) before installing them.

- [Haas-ja-v1.5 ONNX](https://huggingface.co/third-intelligence/Haas-ja-v1.5-ONNX/tree/c456bae7792f550169e40c6141ce311f112795c7/Haas-ja-v1.5-int8) supplies the offline encoder, native decoder weights, mel filters and tokenizer.
- [Haas-ASR](https://github.com/third-intelligence/Haas-ASR/tree/e8764a8b01a3db66b1260eb43b424c3a3536828a/ondevice/common) supplies the unchanged preprocessing and decoder modules. The worker uses the pinned decoder's joint and emission callbacks. Review those interfaces before updating either revision.
- The runtime uses Windows x64 embedded Python, NumPy and ONNX Runtime. The host loads the worker from the application build. Audio is supplied as 16 kHz mono float32 samples over a local pipe.

The worker keeps the ONNX session and weights alive for a task. Each request starts with a fresh decoder in verbatim mode. Timestamps use the frame at which the joint produced a token and its predicted duration. The current frame step is 80 ms. A silent gap or sentence ending can delimit phrases. If decoder padding would place the final timestamp outside the supplied audio, the host retains the transcript with the original region timing.

The Windows host sends Haas one playback block at a time, up to 20 seconds. This keeps sentences that cross the other engines' 12-second cut in one decoder pass. Recognition aligned to a Chinese subtitle stays within the reference interval for the initial pass. On blocks longer than 12 seconds with reliable phrase times, the host checks the first or last phrase if it comes within 480 ms of an edge and audio continues beyond that edge. Each check uses the configured context within the 20-second request limit. Conflicting or unanchored speech remains available for review on that phrase only. The check never moves a neighbouring phrase into the current block. Previously saved transcripts are unchanged.

Phrase boundaries use the decoder's actual token frames. Sentence punctuation and complete Japanese endings can separate adjacent sentences even after a brief pause. Commas, particles, and quoted speech can keep clauses together during a breath. A pause of at least 960 ms starts a new phrase. Phrases longer than 6.4 seconds or 36 characters can split at a measured pause or comma. The worker checks that the resulting text still covers the transcript.

The host can also join two directly adjacent decoder windows in the same recognition job. It requires a Japanese continuation, reliable times on both sides, a gap of at most 480 ms and a combined length within the above limits. It retains both windows' evidence and review flags. Reference subtitles, previous jobs and edited or translated lines are excluded.

## Verification

Run `python -B -m unittest discover -s src-tauri/native/haas` from the repository root to exercise segmentation with synthetic token events only.

Run `cargo test --locked --manifest-path src-tauri/Cargo.toml services::asr_quality::tests` for the host's window sizes, timestamp ownership, bounded retries and cancellation checks.

The ignored Rust test `haas_install_and_recognize_synthetic_pcm` expects the verified downloads under `ASMR_HAAS_TEST_ASSETS`, arranged by the relative names in the manifest. It uses a temporary database and model directory. Run it with `cargo test --locked --manifest-path src-tauri/Cargo.toml haas_install_and_recognize_synthetic_pcm -- --ignored`. It exercises installation, a real model probe, repeated PCM requests, cancellation and deletion. It does not evaluate speech accuracy.
