use crate::domain::SubtitleCueDto;
#[path = "lyrics_http.rs"]
mod lyrics_http;
use parking_lot::{Mutex, RwLock};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Duration;

pub const DEFAULT_AMLL_PORT: u16 = 23330;
fn winisland_config() -> Option<PathBuf> {
    // Unit tests create short-lived cache roots and may share the real
    // Windows profile. Never redirect WinIsland to any of those roots.
    if cfg!(test) {
        return None;
    }
    std::env::var_os("USERPROFILE")
        .map(|home| PathBuf::from(home).join(".winisland").join("config.toml"))
}

pub fn has_winisland_config() -> bool {
    winisland_config().is_some_and(|path| path.is_file())
}
const MAX_AMLL_CLIENTS: usize = 8;
// Covers handshake workers as well as established sockets.
struct ConnectionSlot(Arc<AtomicUsize>);
impl ConnectionSlot {
    fn acquire(count: &Arc<AtomicUsize>) -> Option<Self> {
        count
            .fetch_update(Ordering::AcqRel, Ordering::Relaxed, |n| {
                (n < MAX_AMLL_CLIENTS).then_some(n + 1)
            })
            .ok()?;
        Some(Self(count.clone()))
    }
}
impl Drop for ConnectionSlot {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}
type WsClient = tokio::sync::mpsc::Sender<Arc<Vec<u8>>>;

// Keep network I/O off mpv's event loop. Slow consumers reconnect with a
// fresh document instead of accumulating an unbounded backlog of old lines.
async fn pump_ws(
    stream: TcpStream,
    mut frames: tokio::sync::mpsc::Receiver<Arc<Vec<u8>>>,
    _slot: ConnectionSlot,
) -> std::io::Result<()> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::time::timeout;
    stream.set_nonblocking(true)?;
    let mut stream = tokio::net::TcpStream::from_std(stream)?;
    let limit = Duration::from_secs(3);
    loop {
        tokio::select! {
            frame = frames.recv() => {
                let Some(frame) = frame else { return Ok(()) };
                timeout(limit, stream.write_all(&frame)).await??;
            }
            ready = stream.readable() => {
                ready?;
                let mut first = [0];
                match stream.try_read(&mut first) {
                    Ok(0) => return Ok(()),
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => continue,
                    Err(e) => return Err(e),
                    _ => {}
                }
                // A one-way feed accepts only masked, unfragmented control frames.
                if !matches!(first[0], 0x88..=0x8a) { return Ok(()); }
                let size = timeout(limit, stream.read_u8()).await??;
                if !(128..=253).contains(&size) { return Ok(()); }
                let mut payload = vec![0; 4 + (size & 127) as usize];
                timeout(limit, stream.read_exact(&mut payload)).await??;
                if first[0] != 0x8a {
                    let mut reply = vec![if first[0] == 0x89 { 0x8a } else { 0x88 }, size & 127];
                    reply.extend(payload[4..].iter().enumerate().map(|(i,b)| *b ^ payload[i%4]));
                    timeout(limit, stream.write_all(&reply)).await??;
                    if first[0] == 0x88 { return Ok(()); }
                }
            }
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct AmllTrackState {
    pub version_id: Option<String>,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub record_id: u32,
    pub duration_ms: i64,
    pub position_ms: i64,
    pub is_playing: bool,
    pub cues: Vec<SubtitleCueDto>,
    pub active_cue_text: Option<String>,
    pub lrc_text: String,
    pub ttml_text: String,
}

/// The listener belongs to the sharing option, not to the lifetime of mpv.
/// A blocked port leaves local files usable, without pointing users at another app.
#[derive(Default)]
pub struct LyricsServer {
    pub hub: Arc<AmllBroadcastHub>,
    _stop: Option<tokio::sync::oneshot::Sender<()>>,
}

impl LyricsServer {
    pub fn bind(port: u16) -> std::io::Result<Self> {
        let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, port))?;
        listener.set_nonblocking(true)?;
        let hub = Arc::new(AmllBroadcastHub {
            port: listener.local_addr()?.port(),
            ..Default::default()
        });
        let owner = hub.clone();
        let (stop, mut stopped) = tokio::sync::oneshot::channel();
        crate::domain::spawn_bg_task(async move {
            let Ok(listener) = tokio::net::TcpListener::from_std(listener) else {
                return;
            };
            loop {
                let accepted = tokio::select! {
                    _ = &mut stopped => break,
                    pair = listener.accept() => pair,
                };
                let Ok((stream, _)) = accepted else { break };
                let Ok(stream) = stream.into_std() else {
                    continue;
                };
                if stream.set_nonblocking(false).is_err() {
                    continue;
                }
                // Client writes never run on the async listener.
                owner.prune_disconnected_clients();
                let Some(slot) = ConnectionSlot::acquire(&owner.connections) else {
                    continue;
                };
                let hub = owner.clone();
                tokio::task::spawn_blocking(move || {
                    AmllBroadcastHub::handle_incoming_connection(hub, stream, slot)
                });
            }
        });
        Ok(Self {
            hub,
            _stop: Some(stop),
        })
    }
}

#[derive(Default)]
pub struct AmllBroadcastHub {
    state: RwLock<AmllTrackState>,
    ws_clients: Mutex<Vec<WsClient>>,
    connections: Arc<AtomicUsize>,
    pub port: u16,
}

impl AmllBroadcastHub {
    fn handle_incoming_connection(hub: Arc<Self>, mut stream: TcpStream, slot: ConnectionSlot) {
        let _ = stream.set_read_timeout(Some(Duration::from_secs(3)));
        let _ = stream.set_write_timeout(Some(Duration::from_secs(3)));
        let _ = stream.set_nodelay(true);

        let mut buf = [0u8; 8192];
        let mut n = 0;
        let deadline = std::time::Instant::now() + Duration::from_secs(3);
        while !buf[..n].windows(4).any(|bytes| bytes == b"\r\n\r\n") {
            if n == buf.len() || std::time::Instant::now() >= deadline {
                return;
            }
            match stream.read(&mut buf[n..]) {
                Ok(0) | Err(_) => return,
                Ok(count) => n += count,
            }
        }
        let req_str = String::from_utf8_lossy(&buf[..n]);
        let mut parts = req_str.lines().next().unwrap_or("").split_whitespace();
        let method = parts.next();
        let raw_path = parts.next().unwrap_or("/");
        let mut ws_key = None;
        let mut is_upgrade = false;
        let mut host = None;
        let mut origin = None;
        for line in req_str.lines().skip(1).take_while(|line| !line.is_empty()) {
            if let Some((k, v)) = line.split_once(':') {
                match k.trim().to_ascii_lowercase().as_str() {
                    "upgrade" => is_upgrade = v.trim().eq_ignore_ascii_case("websocket"),
                    "sec-websocket-key" => ws_key = Some(v.trim()),
                    "host" if host.is_none() => host = Some(v.trim()),
                    "origin" if origin.is_none() => origin = Some(v.trim()),
                    "host" | "origin" => return,
                    _ => {}
                }
            }
        }
        let local = format!("127.0.0.1:{}", hub.port);
        let name = format!("localhost:{}", hub.port);
        if method != Some("GET")
            || !(host == Some(&local) || host == Some(&name))
            || origin.is_some_and(|o| o != format!("http://{}", host.unwrap_or_default()))
        {
            write_http_response(&mut stream, "403 Forbidden", "text/plain", b"");
            return;
        }

        if is_upgrade {
            if let Some(key) = ws_key {
                let accept = compute_websocket_accept(key);
                let handshake = format!(
                    "HTTP/1.1 101 Switching Protocols\r\n\
                     Upgrade: websocket\r\n\
                     Connection: Upgrade\r\n\
                     Sec-WebSocket-Accept: {}\r\n\r\n",
                    accept
                );
                if stream.write_all(handshake.as_bytes()).is_ok() {
                    let (tx, rx) = tokio::sync::mpsc::channel(24);
                    let snap = {
                        // Register under the snapshot lock so even a simultaneous
                        // seek or privacy switch is queued after this snapshot.
                        let guard = hub.state.read();
                        hub.ws_clients.lock().push(tx);
                        guard.clone()
                    };
                    for msg in build_amll_track_messages(&snap)
                        .into_iter()
                        .chain([build_amll_progress_message(&snap)])
                    {
                        if stream.write_all(&encode_ws_text_frame(&msg)).is_err() {
                            return;
                        }
                    }
                    crate::domain::spawn_bg_task(async move {
                        let _ = pump_ws(stream, rx, slot).await;
                    });
                }
            }
            return;
        }

        lyrics_http::serve(&hub, &mut stream, raw_path);
    }

    fn prune_disconnected_clients(&self) {
        self.ws_clients.lock().retain(|client| !client.is_closed());
    }

    fn broadcast_ws_message(&self, json_text: &str) {
        let mut clients = self.ws_clients.lock();
        if clients.is_empty() {
            return;
        }
        let frame = Arc::new(encode_ws_text_frame(json_text));
        clients.retain(|client| client.try_send(frame.clone()).is_ok());
    }

    /// Replace a track once. Position changes share its timed document.
    pub fn publish(&self, state: AmllTrackState) {
        let mut guard = self.state.write();
        *guard = state;
        if !self.ws_clients.lock().is_empty() {
            for msg in build_amll_track_messages(&guard) {
                self.broadcast_ws_message(&msg);
            }
            self.broadcast_ws_message(&build_amll_progress_message(&guard));
        }
    }

    pub fn update_progress(&self, position_ms: i64, is_playing: bool) -> Option<String> {
        let mut guard = self.state.write();
        guard.position_ms = position_ms.max(0);
        let changed = guard.is_playing != is_playing;
        guard.is_playing = is_playing;
        guard.active_cue_text = current_line(&guard.cues, guard.position_ms).map(str::to_owned);
        if !self.ws_clients.lock().is_empty() {
            if changed {
                self.broadcast_ws_message(if is_playing {
                    r#"{"type":"onResumed"}"#
                } else {
                    r#"{"type":"onPaused"}"#
                });
            }
            self.broadcast_ws_message(&build_amll_progress_message(&guard));
        }
        guard.active_cue_text.clone()
    }
}

/// Match the desktop lyrics' hold-last-line behaviour, including seeks into gaps.
pub fn current_line(cues: &[SubtitleCueDto], position_ms: i64) -> Option<&str> {
    let past = cues.partition_point(|cue| cue.start_ms <= position_ms);
    past.checked_sub(1).map(|i| cues[i].text.as_str())
}

// Retain the older on-disk integration separately from the opt-in live outputs.
#[derive(Default)]
pub struct WinIslandSync {
    last: Mutex<Option<u64>>,
    winisland_was_online: AtomicBool,
}

impl WinIslandSync {
    pub fn update(
        &self,
        cache_dir: &Path,
        title: &str,
        artist: &str,
        album: &str,
        cues: &[SubtitleCueDto],
    ) -> bool {
        use std::hash::{DefaultHasher, Hash, Hasher};
        if !has_winisland_config() {
            return false;
        }
        let mut hash = DefaultHasher::new();
        (title, artist, album).hash(&mut hash);
        for cue in cues {
            (cue.start_ms, cue.end_ms, &cue.text).hash(&mut hash);
        }
        let signature = hash.finish();
        let mut last = self.last.lock();
        if *last == Some(signature) {
            return false;
        }
        let dir = cache_dir.join("smtc_lrc");
        if !cues.is_empty() {
            let text = format_cues_as_lrc(title, artist, album, cues);
            if write_smtc_lrc_files(&dir, title, artist, &text).is_err() {
                return false;
            }
        }
        *last = Some(signature);
        self.sync_winisland_config(&dir, !cues.is_empty())
    }

    pub fn clear_on_stop(&self, cache_dir: &Path) {
        if self.last.lock().take().is_some() {
            let _ = self.sync_winisland_config(&cache_dir.join("smtc_lrc"), false);
        }
    }

    /// Syncs `%USERPROFILE%\.winisland\config.toml` when present on the system so WinIsland
    /// automatically loads local `.lrc` subtitles exported by ASMR Player without failing on NetEase.
    fn sync_winisland_config(&self, smtc_lrc_dir: &Path, has_subtitles: bool) -> bool {
        let Some(cfg_path) = winisland_config() else {
            return false;
        };
        if !cfg_path.is_file() {
            return false;
        }
        let Ok(content) = std::fs::read_to_string(&cfg_path) else {
            return false;
        };

        let clean_dir = smtc_lrc_dir
            .to_string_lossy()
            .trim_start_matches(r"\\?\")
            .replace('\\', "\\\\");
        let desired_dir_line = format!("lyrics_local_dir = \"{}\"", clean_dir);

        let mut lines: Vec<String> = content.lines().map(|s| s.to_string()).collect();
        let mut modified = false;

        // 1. Ensure both "com.asmrplayer.desktop" and "asmr.player.desktop" are in smtc_apps if smtc_apps exists
        if content.contains("com.asmrplayer.desktop")
            && !content.contains("\"asmr.player.desktop\"")
        {
            if let Some(idx) = lines
                .iter()
                .position(|l| l.contains("\"com.asmrplayer.desktop\""))
            {
                lines.insert(idx + 1, "    \"asmr.player.desktop\",".to_string());
                modified = true;
            }
        }

        // 2. Ensure lyrics_local_dir is set to our smtc_lrc_dir
        if let Some(dir_idx) = lines
            .iter()
            .position(|l| l.trim_start().starts_with("lyrics_local_dir"))
        {
            if lines[dir_idx].trim() != desired_dir_line {
                lines[dir_idx] = desired_dir_line;
                modified = true;
            }
        } else if let Some(mode_idx) = lines
            .iter()
            .position(|l| l.trim_start().starts_with("lyrics_mode"))
        {
            lines.insert(mode_idx + 1, desired_dir_line);
            modified = true;
        }

        // 3. Switch lyrics_mode to "lrc" when playing a subtitled ASMR track, and restore "online" when not
        if let Some(mode_idx) = lines
            .iter()
            .position(|l| l.trim_start().starts_with("lyrics_mode"))
        {
            let cur_line = lines[mode_idx].trim();
            if has_subtitles {
                if cur_line.contains("\"online\"") {
                    self.winisland_was_online.store(true, Ordering::Relaxed);
                }
                if cur_line != "lyrics_mode = \"lrc\"" {
                    lines[mode_idx] = "lyrics_mode = \"lrc\"".to_string();
                    modified = true;
                }
            } else if self.winisland_was_online.swap(false, Ordering::Relaxed)
                && cur_line == "lyrics_mode = \"lrc\""
            {
                lines[mode_idx] = "lyrics_mode = \"online\"".to_string();
                modified = true;
            }
        }

        if modified {
            let new_content = format!("{}\n", lines.join("\n"));
            let _ = std::fs::write(&cfg_path, new_content.as_bytes());
        }
        modified
    }
}

pub fn find_active_cue_at(cues: &[SubtitleCueDto], pos_ms: i64) -> Option<String> {
    if cues.is_empty() || pos_ms < 0 {
        return None;
    }
    cues.iter()
        .find(|c| pos_ms >= c.start_ms && pos_ms <= c.end_ms)
        .map(|c| c.text.trim().replace('\n', " "))
        .filter(|s| !s.is_empty())
}

pub fn format_lrc_timestamp(ms: i64) -> String {
    let clamped = ms.max(0);
    let total_secs = clamped / 1000;
    let mins = total_secs / 60;
    let secs = total_secs % 60;
    let hundredths = (clamped % 1000) / 10;
    format!("{:02}:{:02}.{:02}", mins, secs, hundredths)
}

pub fn format_ttml_timestamp(ms: i64) -> String {
    let clamped = ms.max(0);
    let total_secs = clamped / 1000;
    let hours = total_secs / 3600;
    let mins = (total_secs % 3600) / 60;
    let secs = total_secs % 60;
    let millis = clamped % 1000;
    if hours > 0 {
        format!("{:02}:{:02}:{:02}.{:03}", hours, mins, secs, millis)
    } else {
        format!("{:02}:{:02}.{:03}", mins, secs, millis)
    }
}

pub fn format_cues_as_lrc(
    title: &str,
    artist: &str,
    album: &str,
    cues: &[SubtitleCueDto],
) -> String {
    let mut out = String::with_capacity(cues.len() * 48 + 128);
    out.push_str(&format!("[ti:{}]\n", title.replace(['\r', '\n', ']'], " ")));
    if !artist.trim().is_empty() {
        out.push_str(&format!(
            "[ar:{}]\n",
            artist.replace(['\r', '\n', ']'], " ")
        ));
    }
    if !album.trim().is_empty() {
        out.push_str(&format!("[al:{}]\n", album.replace(['\r', '\n', ']'], " ")));
    }
    for (idx, cue) in cues.iter().enumerate() {
        let single_line = cue
            .text
            .lines()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join(" / ");
        if single_line.is_empty() {
            continue;
        }
        out.push_str(&format!(
            "[{}]{}\n",
            format_lrc_timestamp(cue.start_ms),
            single_line
        ));
        // Emit a clearing line if there is a gap > 600ms before the next cue
        let next_start = cues.get(idx + 1).map(|n| n.start_ms).unwrap_or(i64::MAX);
        if cue.end_ms > cue.start_ms && next_start.saturating_sub(cue.end_ms) > 600 {
            out.push_str(&format!("[{}]\n", format_lrc_timestamp(cue.end_ms)));
        }
    }
    out
}

fn escape_xml(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

pub fn format_cues_as_ttml(
    title: &str,
    artist: &str,
    album: &str,
    cues: &[SubtitleCueDto],
) -> String {
    let mut out = String::with_capacity(cues.len() * 120 + 256);
    out.push_str("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    out.push_str("<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" xmlns:amll=\"http://www.example.com/ns/amll\">\n");
    out.push_str("  <head>\n    <metadata>\n");
    out.push_str(&format!(
        "      <ttm:title>{}</ttm:title>\n",
        escape_xml(title)
    ));
    out.push_str(&format!(
        "      <amll:meta key=\"musicName\" value=\"{}\"/>\n",
        escape_xml(title)
    ));
    if !artist.trim().is_empty() {
        out.push_str(&format!(
            "      <amll:meta key=\"artists\" value=\"{}\"/>\n",
            escape_xml(artist)
        ));
    }
    if !album.trim().is_empty() {
        out.push_str(&format!(
            "      <amll:meta key=\"album\" value=\"{}\"/>\n",
            escape_xml(album)
        ));
    }
    out.push_str("    </metadata>\n  </head>\n  <body>\n    <div>\n");
    for cue in cues {
        let single_line = cue
            .text
            .lines()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join(" / ");
        if single_line.is_empty() {
            continue;
        }
        let begin = format_ttml_timestamp(cue.start_ms);
        let end = format_ttml_timestamp(cue.end_ms.max(cue.start_ms + 500));
        let escaped = escape_xml(&single_line);
        out.push_str(&format!(
            "      <p begin=\"{}\" end=\"{}\"><span begin=\"{}\" end=\"{}\">{}</span></p>\n",
            begin, end, begin, end, escaped
        ));
    }
    out.push_str("    </div>\n  </body>\n</tt>\n");
    out
}

fn sanitize_filename_stem(raw: &str) -> String {
    let s: String = raw
        .chars()
        .map(|c| {
            if matches!(
                c,
                '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' | '\r' | '\n'
            ) {
                '_'
            } else {
                c
            }
        })
        .collect();
    let trimmed = s.trim().trim_matches('.');
    if trimmed.is_empty() {
        "track".to_string()
    } else {
        trimmed.to_string()
    }
}

pub fn write_smtc_lrc_files(
    smtc_lrc_dir: &Path,
    clean_title: &str,
    artist: &str,
    lrc_text: &str,
) -> std::io::Result<PathBuf> {
    std::fs::create_dir_all(smtc_lrc_dir)?;
    let safe_title = sanitize_filename_stem(clean_title);
    let primary_path = smtc_lrc_dir.join(format!("{}.lrc", safe_title));
    std::fs::write(&primary_path, lrc_text.as_bytes())?;

    if !artist.trim().is_empty() {
        let safe_artist = sanitize_filename_stem(artist);
        let combo_path = smtc_lrc_dir.join(format!("{} - {}.lrc", safe_artist, safe_title));
        let _ = std::fs::write(&combo_path, lrc_text.as_bytes());
    }
    Ok(primary_path)
}

fn build_amll_track_messages(state: &AmllTrackState) -> Vec<String> {
    let music_info = serde_json::json!({
        "type": "setMusicInfo",
        "musicId": state.version_id.as_deref().unwrap_or("asmr-active"),
        "musicName": state.title,
        "albumId": state.album,
        "albumName": state.album,
        "artists": [
            {
                "id": state.artist,
                "name": state.artist
            }
        ],
        "duration": state.duration_ms.max(0)
    })
    .to_string();

    let lines_json: Vec<serde_json::Value> = state
        .cues
        .iter()
        .map(|c| {
            let line_text = c
                .text
                .lines()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .collect::<Vec<_>>()
                .join(" / ");
            serde_json::json!({
                "startTime": c.start_ms.max(0),
                "endTime": c.end_ms.max(c.start_ms + 500),
                "words": [
                    {
                        "startTime": c.start_ms.max(0),
                        "endTime": c.end_ms.max(c.start_ms + 500),
                        "word": line_text
                    }
                ],
                "translatedLyric": "",
                "romanLyric": "",
                "isBG": false,
                "isDuet": false
            })
        })
        .collect();

    let set_lyric = serde_json::json!({
        "type": "setLyric",
        "lines": lines_json,
        "lrc": state.lrc_text,
        "ttml": state.ttml_text
    })
    .to_string();

    let play_state = if state.is_playing {
        r#"{"type":"onResumed"}"#.to_string()
    } else {
        r#"{"type":"onPaused"}"#.to_string()
    };

    vec![music_info, set_lyric, play_state]
}

fn build_amll_progress_message(state: &AmllTrackState) -> String {
    serde_json::json!({
        "type": "onPlayProgress",
        "progress": state.position_ms.max(0),
        "duration": state.duration_ms.max(0),
        "isPlaying": state.is_playing,
        "currentLine": state.active_cue_text
    })
    .to_string()
}

fn write_http_response(stream: &mut TcpStream, status: &str, content_type: &str, body: &[u8]) {
    let header = format!(
        "HTTP/1.1 {}\r\n\
         Content-Type: {}\r\n\
         Content-Length: {}\r\n\
         Cache-Control: no-store\r\n\
         X-Content-Type-Options: nosniff\r\n\
         Content-Security-Policy: default-src 'none'; connect-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors 'self'\r\n\
         Connection: close\r\n\r\n",
        status,
        content_type,
        body.len()
    );
    let _ = stream.write_all(header.as_bytes());
    let _ = stream.write_all(body);
}

fn encode_ws_text_frame(text: &str) -> Vec<u8> {
    let payload = text.as_bytes();
    let len = payload.len();
    let mut frame = Vec::with_capacity(len + 10);
    frame.push(0x81); // FIN + Text opcode
    if len < 126 {
        frame.push(len as u8);
    } else if len <= 65535 {
        frame.push(126);
        frame.extend_from_slice(&(len as u16).to_be_bytes());
    } else {
        frame.push(127);
        frame.extend_from_slice(&(len as u64).to_be_bytes());
    }
    frame.extend_from_slice(payload);
    frame
}

/// Computes RFC 6455 `Sec-WebSocket-Accept` = Base64(SHA-1(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")).
fn compute_websocket_accept(key: &str) -> String {
    let mut input = Vec::with_capacity(key.len() + 36);
    input.extend_from_slice(key.trim().as_bytes());
    input.extend_from_slice(b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11");
    let digest = sha1_digest(&input);
    base64_encode(&digest)
}

fn sha1_digest(data: &[u8]) -> [u8; 20] {
    let mut h0: u32 = 0x67452301;
    let mut h1: u32 = 0xEFCDAB89;
    let mut h2: u32 = 0x98BADCFE;
    let mut h3: u32 = 0x10325476;
    let mut h4: u32 = 0xC3D2E1F0;

    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut msg = data.to_vec();
    msg.push(0x80);
    while (msg.len() % 64) != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());

    for chunk in msg.chunks_exact(64) {
        let mut w = [0u32; 80];
        for (i, word) in chunk.chunks_exact(4).enumerate() {
            w[i] = u32::from_be_bytes([word[0], word[1], word[2], word[3]]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }

        let mut a = h0;
        let mut b = h1;
        let mut c = h2;
        let mut d = h3;
        let mut e = h4;

        for (i, &wi) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5A827999u32),
                20..=39 => (b ^ c ^ d, 0x6ED9EBA1u32),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDCu32),
                _ => (b ^ c ^ d, 0xCA62C1D6u32),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(wi);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }

        h0 = h0.wrapping_add(a);
        h1 = h1.wrapping_add(b);
        h2 = h2.wrapping_add(c);
        h3 = h3.wrapping_add(d);
        h4 = h4.wrapping_add(e);
    }

    let mut out = [0u8; 20];
    out[0..4].copy_from_slice(&h0.to_be_bytes());
    out[4..8].copy_from_slice(&h1.to_be_bytes());
    out[8..12].copy_from_slice(&h2.to_be_bytes());
    out[12..16].copy_from_slice(&h3.to_be_bytes());
    out[16..20].copy_from_slice(&h4.to_be_bytes());
    out
}

fn base64_encode(bytes: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity((bytes.len() + 2) / 3 * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 0x3F) as usize] as char);
        out.push(TABLE[((n >> 12) & 0x3F) as usize] as char);
        if chunk.len() > 1 {
            out.push(TABLE[((n >> 6) & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
        if chunk.len() > 2 {
            out.push(TABLE[(n & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn client_slots_are_bounded_and_released_after_disconnect() {
        let count = Arc::new(AtomicUsize::new(0));
        for _ in 0..1000 {
            let slots: Vec<_> = (0..MAX_AMLL_CLIENTS)
                .map(|_| ConnectionSlot::acquire(&count).unwrap())
                .collect();
            assert!(ConnectionSlot::acquire(&count).is_none());
            drop(slots);
            assert_eq!(count.load(Ordering::Relaxed), 0);
        }
    }

    #[tokio::test]
    async fn closed_clients_are_reaped_even_when_playback_is_paused() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let server = LyricsServer::bind(0).unwrap();
        let hub = &server.hub;
        for _ in 0..12 {
            let mut peer = tokio::net::TcpStream::connect(("127.0.0.1", hub.port))
                .await
                .unwrap();
            peer.write_all(format!("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n", hub.port).as_bytes()).await.unwrap();
            tokio::time::timeout(Duration::from_secs(4), async {
                let mut received = Vec::new();
                while !received.ends_with(b"\r\n\r\n") {
                    received.push(peer.read_u8().await.unwrap());
                }
                assert!(received.starts_with(b"HTTP/1.1 101"));
                peer.write_all(&[0x89, 0x81, 1, 2, 3, 4, b'a' ^ 1])
                    .await
                    .unwrap();
                while !received.ends_with(&[0x8a, 1, b'a']) {
                    received.push(peer.read_u8().await.unwrap());
                }
                drop(peer);
                while hub.connections.load(Ordering::Relaxed) != 0 {
                    tokio::task::yield_now().await;
                }
            })
            .await
            .unwrap();
            hub.prune_disconnected_clients();
            assert!(hub.ws_clients.lock().is_empty());
        }
    }

    #[test]
    fn playback_tests_never_use_the_desktop_winisland_config() {
        assert!(winisland_config().is_none());
    }

    #[test]
    fn progress_only_updates_retain_subtitle_documents_without_disk_writes() {
        let dir = tempfile::tempdir().unwrap();
        let cues = vec![SubtitleCueDto {
            index: 0,
            start_ms: 0,
            end_ms: 10000,
            text: "subtitle".into(),
        }];
        let hub = AmllBroadcastHub {
            state: RwLock::new(AmllTrackState {
                version_id: Some("v".into()),
                title: "Track".into(),
                cues: cues.clone(),
                lrc_text: "retained document".into(),
                ..Default::default()
            }),
            ws_clients: Mutex::new(Vec::new()),
            connections: Arc::new(AtomicUsize::new(0)),
            port: 0,
        };
        let original = hub.state.read().lrc_text.as_ptr();
        for position in 0..1000 {
            hub.update_progress(position, true);
        }
        assert_eq!(hub.state.read().lrc_text.as_ptr(), original);
        assert_eq!(hub.state.read().position_ms, 999);
        assert_eq!(
            hub.state.read().active_cue_text.as_deref(),
            Some("subtitle")
        );
        assert!(!dir.path().join("smtc_lrc").exists());
    }

    #[test]
    fn test_websocket_accept_rfc6455_vector() {
        let key = "dGhlIHNhbXBsZSBub25jZQ==";
        assert_eq!(
            compute_websocket_accept(key),
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
        );
    }

    #[test]
    fn test_format_cues_as_lrc_and_ttml() {
        let cues = vec![
            SubtitleCueDto {
                index: 0,
                start_ms: 1250,
                end_ms: 3500,
                text: "あ、来た来た！".into(),
            },
            SubtitleCueDto {
                index: 1,
                start_ms: 5000,
                end_ms: 8200,
                text: "待ってたよ～っ♪".into(),
            },
        ];

        let lrc = format_cues_as_lrc("01トラック", "御子柴泉", "ゼロ距離", &cues);
        assert!(lrc.contains("[ti:01トラック]"));
        assert!(lrc.contains("[ar:御子柴泉]"));
        assert!(lrc.contains("[00:01.25]あ、来た来た！"));
        assert!(lrc.contains("[00:03.50]\n"));
        assert!(lrc.contains("[00:05.00]待ってたよ～っ♪"));

        let ttml = format_cues_as_ttml("01トラック", "御子柴泉", "ゼロ距離", &cues);
        assert!(ttml.contains("<p begin=\"00:01.250\" end=\"00:03.500\">"));
        assert!(ttml.contains("あ、来た来た！"));
        assert_eq!(
            find_active_cue_at(&cues, 2000).as_deref(),
            Some("あ、来た来た！")
        );
        assert_eq!(find_active_cue_at(&cues, 4000), None);
    }
}
