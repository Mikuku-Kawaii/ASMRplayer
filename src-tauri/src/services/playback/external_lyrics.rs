//! One current document for file, browser and API consumers. Update the
//! small plain-text output only on line changes, never rewrite LRC on ticks.
use super::PlaybackService;
use crate::db::Database;
use crate::domain::{AppError, AppResult, ErrorCode, SubtitleCueDto};
use crate::player::amll::{
    current_line, format_cues_as_ttml, format_lrc_timestamp, AmllTrackState, LyricsServer,
    DEFAULT_AMLL_PORT,
};
use crate::services::desktop_lyrics::{LyricsLanguageMode, LyricsSettings};
use serde::Serialize;
use std::fs;
use std::hash::{DefaultHasher, Hash, Hasher};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use tauri::Emitter;
use tempfile::NamedTempFile;

const KEY: &str = "external_lyrics_enabled";
const CURRENT: &str = "ASMR Player.lrc";
const LINE: &str = "current.txt";

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LyricsSyncStatus {
    enabled: bool,
    directory: String,
    text_file: String,
    local_url: Option<String>,
    state: &'static str,
    can_add_to_brim_deck: bool,
    revision: u64,
}

pub(super) struct LyricTrack<'a> {
    pub version: &'a str,
    pub title: &'a str,
    pub artist: &'a str,
    pub album: &'a str,
    pub duration_ms: i64,
    pub cues: &'a [SubtitleCueDto],
}

pub(super) struct ExternalLyrics {
    folder: PathBuf,
    status: LyricsSyncStatus,
    written: Option<u64>,
    server: LyricsServer,
    last_line: Option<String>,
    version: Option<String>,
}

fn brimdeck_dir() -> Option<PathBuf> {
    std::env::var_os("LOCALAPPDATA").map(|dir| PathBuf::from(dir).join("BrimDeck"))
}

impl ExternalLyrics {
    pub(super) fn is_enabled(&self) -> bool {
        self.status.enabled
    }

    pub(super) fn new(db: &Database) -> Self {
        let folder = db.cache_dir.join("live_lyrics");
        let enabled = db.get_setting(KEY).ok().flatten().as_deref() == Some("true");
        let mut sync = Self {
            status: LyricsSyncStatus {
                enabled,
                directory: folder.to_string_lossy().trim_start_matches(r"\\?\").into(),
                text_file: folder
                    .join(LINE)
                    .to_string_lossy()
                    .trim_start_matches(r"\\?\")
                    .into(),
                local_url: None,
                state: "idle",
                can_add_to_brim_deck: brimdeck_dir().is_some_and(|dir| {
                    dir.join("settings.json").is_file() && !dir.join("local-lyrics.json").exists()
                }),
                revision: 0,
            },
            folder,
            written: None,
            server: LyricsServer::default(),
            last_line: None,
            version: None,
        };
        // Remove a leftover from an interrupted session, never the directory
        // or any other files the user may have placed in it.
        if sync.remove().is_err() {
            sync.status.state = "error";
        }
        if enabled {
            sync.start_server();
        }
        sync
    }

    fn start_server(&mut self) {
        if self.status.local_url.is_some() {
            return;
        }
        // Each test owns its listener. Never bind a user's configured port.
        let port = if cfg!(test) {
            0
        } else {
            std::env::var("ASMR_AMLL_PORT")
                .ok()
                .and_then(|s| s.parse().ok())
                .unwrap_or(DEFAULT_AMLL_PORT)
        };
        if let Ok(server) = LyricsServer::bind(port) {
            self.status.local_url = Some(format!("http://127.0.0.1:{}", server.hub.port));
            self.server = server;
            self.written = None;
        }
    }

    fn write_line(&mut self, line: Option<String>) -> io::Result<()> {
        let text = line.unwrap_or_default();
        if self.last_line.as_ref() == Some(&text) {
            return Ok(());
        }
        write_atomic(&self.folder, LINE, text.as_bytes())?;
        self.last_line = Some(text);
        Ok(())
    }

    fn remove(&mut self) -> io::Result<()> {
        if self.version.take().is_some() {
            self.server.hub.publish(AmllTrackState::default());
        }
        self.written = None;
        let removed = match fs::remove_file(self.folder.join(CURRENT)) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            result => result,
        };
        if self.status.enabled || self.folder.join(LINE).exists() {
            self.write_line(None)?;
        }
        removed
    }

    fn publish(
        &mut self,
        track: &LyricTrack<'_>,
        language: LyricsLanguageMode,
        position: i64,
        playing: bool,
    ) -> io::Result<()> {
        let mut key = DefaultHasher::new();
        (
            track.version,
            track.title,
            track.artist,
            track.album,
            track.duration_ms,
            language as u8,
        )
            .hash(&mut key);
        for cue in track.cues {
            (cue.start_ms, cue.end_ms, cue.text.as_str()).hash(&mut key);
        }
        let key = key.finish();
        let path = self.folder.join(CURRENT);
        if self.written == Some(key) && path.is_file() && self.folder.join(LINE).is_file() {
            let line = self.server.hub.update_progress(position, playing);
            return self.write_line(line);
        }
        let mut cues: Vec<_> = track
            .cues
            .iter()
            .filter_map(|cue| {
                let text = line_text(&cue.text, language);
                (!text.is_empty()).then(|| SubtitleCueDto {
                    text,
                    ..cue.clone()
                })
            })
            .collect();
        cues.sort_by_key(|cue| cue.start_ms);
        let mut bytes = Vec::new();
        write_document(&mut bytes, track, &cues)?;
        write_atomic(&self.folder, CURRENT, &bytes)?;
        let line = current_line(&cues, position).map(str::to_owned);
        if !self.folder.join(LINE).is_file() {
            self.last_line = None;
        }
        self.write_line(line.clone())?;
        self.server.hub.publish(AmllTrackState {
            version_id: Some(track.version.into()),
            title: track.title.into(),
            artist: track.artist.into(),
            album: track.album.into(),
            record_id: ((key as u32) & 0x7fff_ffff).max(1),
            position_ms: position,
            duration_ms: track.duration_ms,
            is_playing: playing,
            active_cue_text: line,
            lrc_text: String::from_utf8(bytes).expect("LRC is written as UTF-8"),
            ttml_text: format_cues_as_ttml(track.title, track.artist, track.album, &cues),
            cues,
        });
        self.version = Some(track.version.into());
        self.written = Some(key);
        Ok(())
    }

    fn change_state(&mut self, state: &'static str) -> Option<LyricsSyncStatus> {
        if self.status.state == state {
            return None;
        }
        self.status.state = state;
        self.status.revision += 1;
        Some(self.status.clone())
    }
}

// Retain the chosen desktop language, falling back to the only available
// text for a monolingual cue, as in subtitleDisplay.ts.
fn line_text(text: &str, mode: LyricsLanguageMode) -> String {
    let lines: Vec<_> = text
        .lines()
        .flat_map(|row| row.split("//"))
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect();
    let chinese = |s: &str| {
        s.chars().any(|c| matches!(c, '\u{3400}'..='\u{4dbf}' | '\u{4e00}'..='\u{9fff}' | '\u{f900}'..='\u{faff}' | '\u{20000}'..='\u{323af}'))
        && !s.chars().any(|c| matches!(c, '\u{3040}'..='\u{30ff}' | '\u{ff66}'..='\u{ff9f}'))
    };
    if mode == LyricsLanguageMode::Bilingual || lines.len() < 2 {
        return lines.join(" / ");
    }
    let selected: Vec<_> = lines
        .iter()
        .copied()
        .filter(|s| chinese(s) == (mode == LyricsLanguageMode::Chinese))
        .collect();
    if selected.is_empty() {
        lines.join(" / ")
    } else {
        selected.join(" / ")
    }
}

fn write_atomic(folder: &Path, name: &str, contents: &[u8]) -> io::Result<()> {
    fs::create_dir_all(folder)?;
    let mut file = NamedTempFile::new_in(folder)?;
    file.write_all(contents)?;
    file.persist(folder.join(name)).map_err(|e| e.error)?;
    Ok(())
}

fn write_document(
    mut out: impl Write,
    track: &LyricTrack<'_>,
    cues: &[SubtitleCueDto],
) -> io::Result<()> {
    for (tag, value) in [
        ("ti", track.title),
        ("ar", track.artist),
        ("al", track.album),
    ] {
        // Preserve bracketed suffixes (used by BrimDeck's BareTitle match).
        if !value.trim().is_empty() {
            writeln!(out, "[{tag}:{}]", value.replace(['\r', '\n'], " "))?;
        }
    }
    if track.duration_ms > 0 {
        writeln!(out, "[length:{}]", format_lrc_timestamp(track.duration_ms))?;
    }
    for cue in cues {
        // No end markers: like desktop lyrics, hold the last sentence in gaps.
        let text = &cue.text;
        if !text.is_empty() {
            writeln!(
                out,
                "[{}]{}",
                format_lrc_timestamp(cue.start_ms),
                text.replace('[', "［").replace(']', "］")
            )?;
        }
    }
    Ok(())
}

impl PlaybackService {
    pub fn lyrics_sync_status(&self) -> LyricsSyncStatus {
        self.external_lyrics.lock().status.clone()
    }

    pub fn set_lyrics_sync(&self, enabled: bool) -> AppResult<LyricsSyncStatus> {
        {
            let mut sync = self.external_lyrics.lock();
            if enabled {
                fs::create_dir_all(&sync.folder)?;
                if !sync.folder.join(LINE).is_file() {
                    sync.last_line = None;
                    sync.write_line(None)?;
                }
            }
            self.db
                .set_setting(KEY, if enabled { "true" } else { "false" })?;
            sync.status.enabled = enabled;
            if enabled {
                sync.start_server();
            }
            sync.status.revision += 1;
        }
        if enabled {
            self.get_smtc_display_state()?;
        } else {
            self.sync_external_lyrics(None);
        }
        Ok(self.lyrics_sync_status())
    }

    pub fn refresh_lyrics_language(&self) {
        if self.lyrics_sync_status().enabled {
            let _ = self.get_smtc_display_state();
        }
    }

    // The audio event carries no document. Only advance the published version.
    pub(super) fn update_external_position(&self) {
        let mut sync = self.external_lyrics.lock();
        if !sync.is_enabled() || sync.written.is_none() {
            return;
        }
        let (position, playing) = {
            let player = self.inner.lock();
            if player.smtc_mode != "full"
                || player.current_version_id != sync.version
                || *self.shutdown_signal.borrow()
            {
                return;
            }
            (player.position_ms.max(0), player.state == "playing")
        };
        let line = sync.server.hub.update_progress(position, playing);
        if sync.write_line(line).is_err() {
            let changed = sync.change_state("error");
            drop(sync);
            self.emit_lyrics_sync(changed);
        }
    }

    pub(super) fn sync_external_lyrics(&self, track: Option<LyricTrack<'_>>) {
        let mut sync = self.external_lyrics.lock();
        if !sync.status.enabled
            && sync.status.local_url.is_none()
            && sync.written.is_none()
            && sync.status.state == "idle"
        {
            return;
        }
        // Metadata can finish loading after a track change or privacy toggle.
        // Only compare under the player lock. All I/O happens after release.
        let (position, playing);
        let state = {
            let player = self.inner.lock();
            position = player.position_ms.max(0);
            playing = player.state == "playing";
            if !sync.status.enabled || *self.shutdown_signal.borrow() {
                "idle"
            } else if player.smtc_mode != "full" {
                "private"
            } else if player.current_version_id.is_none()
                || !matches!(
                    player.state.as_str(),
                    "playing" | "paused" | "resolving" | "buffering" | "loading"
                )
            {
                "idle"
            } else {
                let Some(ref track) = track else { return };
                if player.current_version_id.as_deref() != Some(track.version)
                    || player.active_subtitle_cues != track.cues
                {
                    return;
                }
                if track.cues.is_empty() {
                    "noSubtitles"
                } else {
                    "published"
                }
            }
        };
        let state = match track.filter(|_| state == "published") {
            Some(track) => {
                let result = LyricsSettings::read(&self.db).and_then(|prefs| {
                    sync.publish(
                        &track,
                        prefs.language_mode.unwrap_or(LyricsLanguageMode::Bilingual),
                        position,
                        playing,
                    )
                    .map_err(Into::into)
                });
                if result.is_err() {
                    let _ = sync.remove();
                    "error"
                } else {
                    state
                }
            }
            None if sync.version.is_some() || sync.status.state == "error" => {
                if sync.remove().is_err() {
                    "error"
                } else {
                    state
                }
            }
            None => state,
        };
        if !sync.status.enabled || *self.shutdown_signal.borrow() {
            sync.server = LyricsServer::default();
            sync.status.local_url = None;
        }
        let changed = sync.change_state(state);
        drop(sync);
        self.emit_lyrics_sync(changed);
    }

    fn emit_lyrics_sync(&self, changed: Option<LyricsSyncStatus>) {
        if let Some(status) = changed {
            if let Some(app) = self.app_handle.lock().as_ref() {
                let _ = app.emit("lyrics-sync:status", status);
            }
        }
    }

    pub fn add_lyrics_to_brim_deck(&self) -> AppResult<LyricsSyncStatus> {
        let mut sync = self.external_lyrics.lock();
        if !sync.status.enabled {
            return Err(AppError::new(
                ErrorCode::InvalidInput,
                "请先开启外部歌词同步。",
            ));
        }
        let dir = brimdeck_dir()
            .filter(|p| p.join("settings.json").is_file())
            .ok_or_else(|| {
                AppError::new(
                    ErrorCode::SourceNotFound,
                    "请先启动一次 BrimDeck，再添加歌词文件夹。",
                )
            })?;
        fs::create_dir_all(&sync.folder)?;
        register_new_library(&dir, &sync.status.directory)?;
        sync.status.can_add_to_brim_deck = false;
        sync.status.revision += 1;
        Ok(sync.status.clone())
    }
}

// Explicit first-time setup only. Never edit an existing BrimDeck index or
// preferences. Its reader loads folders on startup and watches them itself.
fn register_new_library(brim: &Path, folder: &str) -> AppResult<()> {
    let mut file = NamedTempFile::new_in(brim)?;
    let index = serde_json::json!({"v":1,"folders":[folder],"seq":0,"files":[],"none":[],"chosen":{},"off":[]});
    file.write_all(index.to_string().as_bytes())?;
    file.persist_noclobber(brim.join("local-lyrics.json"))
        .map_err(|err| {
            if err.error.kind() == io::ErrorKind::AlreadyExists {
                AppError::new(
                    ErrorCode::InvalidInput,
                    "BrimDeck 已有本地歌词库，请复制路径后在「本地歌词」中添加文件夹。",
                )
            } else {
                err.error.into()
            }
        })?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::providers::AsmrOneProvider;

    fn cues() -> Vec<SubtitleCueDto> {
        vec![
            SubtitleCueDto {
                index: 0,
                start_ms: 1250,
                end_ms: 2000,
                text: "テストです\n测试字幕".into(),
            },
            SubtitleCueDto {
                index: 1,
                start_ms: 5830,
                end_ms: 6100,
                text: "第二句".into(),
            },
        ]
    }

    fn sample(cues: &[SubtitleCueDto]) -> LyricTrack<'_> {
        LyricTrack {
            version: "test",
            title: "01. Sample [stereo]",
            artist: "Voice / Test",
            album: "[RJ123] Demo",
            duration_ms: 65120,
            cues,
        }
    }

    #[test]
    fn language_and_clock_match_the_desktop_without_empty_gap_rows() {
        let mut bytes = vec![];
        let mut chinese = cues();
        for cue in &mut chinese {
            cue.text = line_text(&cue.text, LyricsLanguageMode::Chinese);
        }
        write_document(&mut bytes, &sample(&chinese), &chinese).unwrap();
        assert_eq!(String::from_utf8(bytes).unwrap(),
            "[ti:01. Sample [stereo]]\n[ar:Voice / Test]\n[al:[RJ123] Demo]\n[length:01:05.12]\n[00:01.25]测试字幕\n[00:05.83]第二句\n");
        assert_eq!(
            line_text("中文 // テスト", LyricsLanguageMode::Original),
            "テスト"
        );
        assert_eq!(
            line_text("字幕\n下一行", LyricsLanguageMode::Original),
            "字幕 / 下一行"
        );
        assert_eq!(
            line_text("テスト\n中文", LyricsLanguageMode::Bilingual),
            "テスト / 中文"
        );
    }

    #[test]
    fn first_connection_never_replaces_a_brimdeck_library_or_settings() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("local-lyrics.json");
        let settings = dir.path().join("settings.json");
        fs::write(&settings, "unchanged").unwrap();
        register_new_library(dir.path(), "C:\\example\\台本").unwrap();
        let index: serde_json::Value = serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();
        assert_eq!(index["folders"], serde_json::json!(["C:\\example\\台本"]));
        fs::write(&path, "existing library").unwrap();
        assert!(register_new_library(dir.path(), "other").is_err());
        assert_eq!(fs::read_to_string(path).unwrap(), "existing library");
        assert_eq!(fs::read_to_string(settings).unwrap(), "unchanged");
    }

    #[tokio::test]
    async fn follows_metadata_and_subtitle_changes_and_removes_only_its_own_file() {
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("data"), &dir.path().join("cache"))
            .unwrap();
        let pb = PlaybackService::new(db.clone(), AsmrOneProvider::new(db.clone()));
        let folder = db.cache_dir.join("live_lyrics");
        let file = folder.join(CURRENT);
        {
            let mut player = pb.inner.lock();
            player.current_version_id = Some("a".into());
            player.current_track_title = Some("01. Sample [stereo].wav".into());
            player.current_work_title = Some("Voice / Test".into());
            player.duration_ms = Some(65120);
            player.active_subtitle_cues = cues();
            player.state = "playing".into();
        }
        let smtc = pb.get_smtc_display_state().unwrap();
        assert!(!file.exists());
        assert_eq!(pb.set_lyrics_sync(true).unwrap().state, "published");
        let content = fs::read_to_string(&file).unwrap();
        assert!(content.contains(&format!("[ti:{}]\n[ar:{}]", smtc.title, smtc.artist)));
        assert!(content.contains("テストです / 测试字幕"));
        let modified = fs::metadata(&file).unwrap().modified().unwrap();
        pb.inner.lock().state = "paused".into();
        pb.inner.lock().position_ms = 5000;
        pb.get_smtc_display_state().unwrap();
        assert_eq!(modified, fs::metadata(&file).unwrap().modified().unwrap());
        db.set_setting("desktop_lyrics_v1", r#"{"languageMode":"chinese"}"#)
            .unwrap();
        pb.refresh_lyrics_language();
        assert!(!fs::read_to_string(&file).unwrap().contains("テスト"));
        let unrelated = folder.join("other.lrc");
        fs::write(&unrelated, "keep").unwrap();
        pb.inner.lock().current_version_id = Some("b".into());
        pb.inner.lock().active_subtitle_cues.clear();
        pb.get_smtc_display_state().unwrap();
        assert!(!file.exists());
        assert_eq!(pb.lyrics_sync_status().state, "noSubtitles");
        let mut replacement = cues();
        replacement[0].text = "新版本".into();
        pb.set_active_subtitle_cues_for_version(Some("b"), replacement);
        pb.sync_external_lyrics(Some(sample(&cues())));
        assert!(fs::read_to_string(&file).unwrap().contains("新版本"));
        for mode in ["privacy", "disabled"] {
            pb.set_smtc_mode(mode).unwrap();
            assert!(!file.exists());
            assert_eq!(pb.lyrics_sync_status().state, "private");
            pb.set_smtc_mode("full").unwrap();
            assert!(file.exists());
        }
        pb.inner.lock().state = "stopped".into();
        pb.get_smtc_display_state().unwrap();
        assert!(!file.exists());
        pb.inner.lock().state = "playing".into();
        pb.get_smtc_display_state().unwrap();
        assert!(file.exists());
        pb.set_lyrics_sync(false).unwrap();
        assert!(!file.exists());
        pb.set_lyrics_sync(true).unwrap();
        pb.shutdown().await;
        assert!(!file.exists());
        assert_eq!(fs::read_to_string(unrelated).unwrap(), "keep");
        fs::write(&file, "interrupted").unwrap();
        let restored = ExternalLyrics::new(&db);
        assert!(restored.status.enabled);
        assert!(!file.exists());
    }

    #[tokio::test]
    async fn file_http_and_websocket_share_one_clock_and_revoke_the_document() {
        use std::time::Duration;
        use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt};
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("data"), &dir.path().join("cache"))
            .unwrap();
        let pb = PlaybackService::new(db.clone(), AsmrOneProvider::new(db.clone()));
        assert!(pb.lyrics_sync_status().local_url.is_none());
        let status = pb.set_lyrics_sync(true).unwrap();
        let base = status.local_url.unwrap();
        let text = PathBuf::from(&status.text_file);
        let lrc = PathBuf::from(&status.directory).join(CURRENT);
        assert_eq!(fs::read_to_string(&text).unwrap(), "");
        let http = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(5))
            .build()
            .unwrap();
        let get = |path: &str| http.get(format!("{base}{path}")).send();
        {
            let mut player = pb.inner.lock();
            player.current_version_id = Some("v".into());
            player.current_track_title = Some("演示 音轨.flac".into());
            player.current_work_title = Some("Voice".into());
            player.duration_ms = Some(65120);
            player.active_subtitle_cues = cues();
            player.position_ms = 1250;
            player.state = "playing".into();
        }
        let smtc = pb.get_smtc_display_state().unwrap();
        let first = "テストです / 测试字幕";
        assert_eq!(fs::read_to_string(&text).unwrap(), first);
        assert_eq!(
            get("/current.txt").await.unwrap().text().await.unwrap(),
            first
        );
        assert_eq!(
            get("/lyrics.lrc").await.unwrap().text().await.unwrap(),
            fs::read_to_string(&lrc).unwrap()
        );
        assert!(get("/lyrics.ttml")
            .await
            .unwrap()
            .text()
            .await
            .unwrap()
            .contains("00:01.250"));
        let page = get("/overlay").await.unwrap();
        assert_eq!(page.headers()["cache-control"], "no-store");
        assert!(page.text().await.unwrap().contains("textContent"));
        for (name, value) in [("origin", "https://example.org"), ("host", "example.org")] {
            let r = http
                .get(format!("{base}/now.json"))
                .header(name, value)
                .send()
                .await
                .unwrap();
            assert_eq!(r.status(), 403);
        }
        assert_eq!(
            http.post(format!("{base}/now.json"))
                .send()
                .await
                .unwrap()
                .status(),
            403
        );
        let modified = fs::metadata(&text).unwrap().modified().unwrap();
        pb.inner.lock().position_ms = 4700; // hold the line in the gap
        pb.update_external_position();
        assert_eq!(modified, fs::metadata(&text).unwrap().modified().unwrap());
        let state = get("/now.json")
            .await
            .unwrap()
            .json::<serde_json::Value>()
            .await
            .unwrap();
        assert_eq!(state["activeCue"], first);
        assert_eq!(state["positionMs"], 4700);
        assert_eq!(state["title"], smtc.title);
        assert_eq!(state["isPlaying"], true);
        assert!(state.get("lrc").is_none());

        let addr = base.trim_start_matches("http://");
        let mut socket = tokio::net::TcpStream::connect(addr).await.unwrap();
        socket.write_all(format!("GET /ws HTTP/1.1\r\nHost: {addr}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").as_bytes()).await.unwrap();
        let mut stream = tokio::io::BufReader::new(socket);
        let mut header = String::new();
        while !header.ends_with("\r\n\r\n") {
            assert_ne!(stream.read_line(&mut header).await.unwrap(), 0);
        }
        assert!(header.starts_with("HTTP/1.1 101"));
        async fn frame(
            stream: &mut tokio::io::BufReader<tokio::net::TcpStream>,
        ) -> serde_json::Value {
            tokio::time::timeout(Duration::from_secs(5), async {
                assert_eq!(stream.read_u8().await.unwrap(), 0x81);
                let len = match stream.read_u8().await.unwrap() {
                    126 => stream.read_u16().await.unwrap() as usize,
                    127 => stream.read_u64().await.unwrap() as usize,
                    short => short as usize,
                };
                let mut bytes = vec![0; len];
                stream.read_exact(&mut bytes).await.unwrap();
                serde_json::from_slice(&bytes).unwrap()
            })
            .await
            .unwrap()
        }
        assert_eq!(frame(&mut stream).await["type"], "setMusicInfo");
        assert_eq!(frame(&mut stream).await["type"], "setLyric");
        assert_eq!(frame(&mut stream).await["type"], "onResumed");
        assert_eq!(frame(&mut stream).await["currentLine"], first);
        pb.inner.lock().position_ms = 6000;
        pb.update_external_position();
        assert_eq!(frame(&mut stream).await["currentLine"], "第二句");
        assert_eq!(fs::read_to_string(&text).unwrap(), "第二句");
        pb.inner.lock().state = "paused".into();
        pb.inner.lock().position_ms = 1690;
        pb.get_smtc_display_state().unwrap();
        assert_eq!(frame(&mut stream).await["type"], "onPaused");
        assert_eq!(frame(&mut stream).await["currentLine"], first);
        db.set_setting("desktop_lyrics_v1", r#"{"languageMode":"chinese"}"#)
            .unwrap();
        pb.refresh_lyrics_language();
        assert_eq!(
            get("/current.txt").await.unwrap().text().await.unwrap(),
            "测试字幕"
        );
        assert_eq!(fs::read_to_string(&text).unwrap(), "测试字幕");
        assert!(!get("/lyrics.lrc")
            .await
            .unwrap()
            .text()
            .await
            .unwrap()
            .contains("テスト"));
        pb.set_smtc_mode("privacy").unwrap();
        assert_eq!(fs::read_to_string(&text).unwrap(), "");
        assert!(!lrc.exists());
        assert_eq!(get("/current.txt").await.unwrap().text().await.unwrap(), "");
        let state = get("/now.json")
            .await
            .unwrap()
            .json::<serde_json::Value>()
            .await
            .unwrap();
        assert_eq!(state["title"], "");
        assert_eq!(state["activeCue"], serde_json::Value::Null);
        pb.set_smtc_mode("full").unwrap();
        assert!(lrc.exists());
        pb.set_active_subtitle_cues_for_version(Some("v"), Vec::new());
        assert_eq!(get("/lyrics.lrc").await.unwrap().text().await.unwrap(), "");
        assert_eq!(fs::read_to_string(&text).unwrap(), "");
        assert!(pb.set_lyrics_sync(false).unwrap().local_url.is_none());
        tokio::time::timeout(Duration::from_secs(3), async {
            while get("/current.txt").await.is_ok() {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        pb.shutdown().await;
    }

    #[cfg(windows)]
    #[test]
    #[ignore = "requires PowerShell 7 with .NET 10+ and ASMR_TEST_BRIMDECK_CORE"]
    fn installed_brimdeck_matches_and_reloads_the_export_offline() {
        let core = std::env::var_os("ASMR_TEST_BRIMDECK_CORE").unwrap();
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("data"), dir.path()).unwrap();
        let mut sync = ExternalLyrics::new(&db);
        register_new_library(dir.path(), &sync.status.directory).unwrap();
        let cues = cues();
        let track = sample(&cues);
        sync.publish(&track, LyricsLanguageMode::Bilingual, 0, true)
            .unwrap();
        let mut chinese = cues.clone();
        for cue in &mut chinese {
            cue.text = line_text(&cue.text, LyricsLanguageMode::Chinese);
        }
        write_document(
            fs::File::create(dir.path().join("replacement")).unwrap(),
            &track,
            &chinese,
        )
        .unwrap();
        let script =
            Path::new(env!("CARGO_MANIFEST_DIR")).join("../scripts/test-brimdeck-lyrics.ps1");
        let result = std::process::Command::new("pwsh")
            .args(["-NoProfile", "-File"])
            .arg(script)
            .arg(core)
            .arg(dir.path())
            .status()
            .unwrap();
        assert!(result.success());
    }
}
