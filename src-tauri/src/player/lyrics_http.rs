//! Read-only views of the one published document. Never fetch a remote lyric,
//! open a path supplied by the caller, or send a library id in an API response.
use super::{write_http_response, AmllBroadcastHub, AmllTrackState};
use serde_json::json;
use std::net::TcpStream;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::domain::SubtitleCueDto;
    #[test]
    fn lrclib_only_matches_current_metadata_duration_and_record() {
        let doc = AmllTrackState {
            title: "演示 + 音轨".into(),
            artist: "Sample Voice".into(),
            record_id: 41,
            album: "Work".into(),
            duration_ms: 65120,
            lrc_text: "[00:01.00]示例".into(),
            cues: vec![SubtitleCueDto {
                index: 0,
                start_ms: 1000,
                end_ms: 2000,
                text: "示例".into(),
            }],
            ..Default::default()
        };
        let query = url::form_urlencoded::Serializer::new(String::new())
            .append_pair("track_name", &doc.title)
            .append_pair("artist_name", "sample voice")
            .finish();
        for path in [
            format!("/api/get?{query}&duration=65"),
            format!("/api/get-cached?{query}&duration=67.12"),
            "/api/get/41".into(),
        ] {
            let (status, _, body) = response(&doc, 0, &path);
            assert_eq!(status, OK);
            let value: serde_json::Value = serde_json::from_str(&body).unwrap();
            assert_eq!(value["plainLyrics"], "示例");
            assert_eq!(value["syncedLyrics"], doc.lrc_text);
            assert_eq!(value["id"], 41);
        }
        for url in [
            "/api/get/40".into(),
            "/api/get".into(),
            format!("/api/get?{query}&duration=68"),
            format!("/api/get?{query}&duration=nan"),
            format!("/api/get?{query}&album_name=Other"),
            format!("/api/get?{}", query.replace("sample", "other")),
        ] {
            let (status, _, body) = response(&doc, 0, &url);
            assert_eq!(status, MISSING);
            assert!(!body.contains("示例"));
        }
        assert!(response(&doc, 0, "/api/search?q=音轨+voice")
            .2
            .contains("示例"));
        assert_eq!(response(&doc, 0, "/api/search?q=other").2, "[]");
        assert_eq!(response(&doc, 0, "/api/search").2, "[]");
        assert_eq!(
            response(&AmllTrackState::default(), 0, "/api/search?q=音轨").2,
            "[]"
        );
        assert_eq!(response(&doc, 0, "/invalid").0, MISSING);
    }
}

const TEXT: &str = "text/plain; charset=utf-8";
const JSON: &str = "application/json; charset=utf-8";
const OK: &str = "200 OK";
const MISSING: &str = "404 Not Found";
const OVERLAY: &str = include_str!("lyrics_overlay.html");
type Response = (&'static str, &'static str, String);

pub(super) fn serve(hub: &AmllBroadcastHub, stream: &mut TcpStream, target: &str) {
    let (status, mime, body) = response(&hub.state.read(), hub.port, target);
    // A slow reader must never hold a lock on the playback clock.
    write_http_response(stream, status, mime, body.as_bytes());
}

fn response(s: &AmllTrackState, port: u16, target: &str) -> Response {
    let (path, query) = target.split_once('?').unwrap_or((target, ""));
    match path {
        "/overlay" => (OK, "text/html; charset=utf-8", OVERLAY.into()),
        "/current.txt" => (OK, TEXT, s.active_cue_text.clone().unwrap_or_default()),
        "/lyrics.lrc" | "/lrc" => (OK, TEXT, s.lrc_text.clone()),
        "/v1/lyrics/get" | "/get" | "/api/v1/lyrics/get" | "/lyrics.ttml" => {
            if s.ttml_text.is_empty() {
                (MISSING, TEXT, String::new())
            } else {
                (OK, "application/xml; charset=utf-8", s.ttml_text.clone())
            }
        }
        "/v1/lyrics/search" | "/search" | "/api/v1/lyrics/search" => {
            let mut candidates = vec![];
            if !s.cues.is_empty() {
                candidates.push(json!({
                    "id": s.version_id.as_deref().unwrap_or("asmr-active"),
                    "musicNames": [s.title], "artistNames": [s.artist], "album": s.album, "score": 100
                }));
            }
            (OK, JSON, json!({"candidates": candidates}).to_string())
        }
        "/api/get" | "/api/get-cached" | "/api/search" => lrclib(s, path, query),
        _ if path.starts_with("/api/get/") => lrclib(s, path, query),
        "/" | "/status" | "/now.json" => {
            let mut info = json!({
                "title": s.title, "artist": s.artist, "album": s.album, "isPlaying": s.is_playing,
                "durationMs": s.duration_ms, "positionMs": s.position_ms, "activeCue": s.active_cue_text,
                "cueCount": s.cues.len()
            });
            if path != "/now.json" {
                info["protocol"] = json!("AMLL-Local-Bridge");
                info["port"] = json!(port);
                info["lrc"] = json!(s.lrc_text);
            }
            (OK, JSON, info.to_string())
        }
        _ => (MISSING, TEXT, String::new()),
    }
}

// LRCLIB v1 read operations. A lookup for another player/track must miss,
// even when this app happens to have an active document.
fn lrclib(s: &AmllTrackState, path: &str, query: &str) -> Response {
    let search = path == "/api/search";
    let found = !s.cues.is_empty()
        && if let Some(id) = path.strip_prefix("/api/get/") {
            id.parse::<u32>().ok() == Some(s.record_id)
        } else {
            matches_track(s, query, search)
        };
    if !found {
        return if search {
            (OK, JSON, "[]".into())
        } else {
            (
                MISSING,
                JSON,
                json!({"code":404,"name":"TrackNotFound","message":"Track not found"}).to_string(),
            )
        };
    }
    let record = json!({
        "id": s.record_id, "name": s.title, "trackName": s.title, "artistName": s.artist,
        "albumName": s.album, "duration": s.duration_ms as f64 / 1000.0, "instrumental": false,
        "plainLyrics": s.cues.iter().map(|cue| cue.text.as_str()).collect::<Vec<_>>().join("\n"),
        "syncedLyrics": s.lrc_text
    });
    (
        OK,
        JSON,
        if search { json!([record]) } else { record }.to_string(),
    )
}

fn matches_track(s: &AmllTrackState, query: &str, search: bool) -> bool {
    let fields =
        url::form_urlencoded::parse(query.as_bytes()).collect::<std::collections::HashMap<_, _>>();
    let field = |name: &str| fields.get(name).map(|v| v.trim()).unwrap_or("");
    let normalize = |v: &str| {
        v.split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
            .to_lowercase()
    };
    let title = normalize(&s.title);
    let artist = normalize(&s.artist);
    let album = normalize(&s.album);
    let requested_title = normalize(field("track_name"));
    let requested_artist = normalize(field("artist_name"));
    let requested_album = normalize(field("album_name"));
    let keywords = normalize(field("q"));
    if let Some(duration) = fields.get("duration") {
        let Ok(seconds) = duration.parse::<f64>() else {
            return false;
        };
        if !seconds.is_finite()
            || seconds <= 0.0
            || s.duration_ms == 0
            || (seconds * 1000.0 - s.duration_ms as f64).abs() > 2000.0
        {
            return false;
        }
    }
    if search {
        let all = format!("{title} {artist} {album}");
        (!requested_title.is_empty() || !keywords.is_empty())
            && title.contains(&requested_title)
            && artist.contains(&requested_artist)
            && album.contains(&requested_album)
            && keywords.split_whitespace().all(|word| all.contains(word))
    } else {
        !requested_title.is_empty()
            && title == requested_title
            && artist == requested_artist
            && (requested_album.is_empty() || album == requested_album)
    }
}
