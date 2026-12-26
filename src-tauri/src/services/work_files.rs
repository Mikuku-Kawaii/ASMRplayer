//! Read-only detail browser. Only a capability returned for this work can be
//! previewed. No shell commands, raw paths, provider URLs or HTML cross the API.
use crate::{
    commands::AppState,
    db::Database,
    domain::{AppError, AppResult, ErrorCode},
    providers::{
        parse_work_tree, AsmrOneProvider, MediaPurpose, ProviderMediaRef, PROVIDER_ASMR_ONE,
    },
};
use parking_lot::Mutex;
use serde::Serialize;
use std::{
    collections::{BTreeMap, BTreeSet, HashMap, VecDeque},
    path::{Path, PathBuf},
    time::Duration,
};
use tauri::{
    http::{header, Request, Response},
    Manager, State,
};
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use walkdir::WalkDir;

const TEXT_LIMIT: u64 = 8 * 1024 * 1024;
const IMAGE_LIMIT: u64 = 48 * 1024 * 1024;
const VIDEO_CHUNK: u64 = 4 * 1024 * 1024;

fn invalid(message: &str) -> AppError {
    AppError::new(ErrorCode::InvalidInput, message)
}
fn missing() -> AppError {
    AppError::new(ErrorCode::SourceNotFound, "文件不可用，请刷新作品文件。")
}

#[derive(Debug, Clone)]
enum Source {
    Local(PathBuf),
    Remote(ProviderMediaRef),
}
#[derive(Clone)]
struct Entry {
    source: Source,
    mime: &'static str,
    size: Option<u64>,
}
#[derive(Default)]
pub struct Catalog(Mutex<VecDeque<HashMap<String, Entry>>>);
impl Catalog {
    fn get(&self, key: &str) -> AppResult<Entry> {
        self.0
            .lock()
            .iter()
            .rev()
            .find_map(|set| set.get(key).cloned())
            .ok_or_else(missing)
    }
    fn publish(&self, data: Index) -> WorkFiles {
        let mut entries = HashMap::new();
        let mut files = Vec::new();
        for (path, entry) in data.files {
            let id = uuid::Uuid::new_v4().to_string();
            let kind = entry.mime.split('/').next().unwrap_or("other");
            files.push(FileInfo {
                id: id.clone(),
                kind,
                path,
                local: matches!(&entry.source, Source::Local(_)),
                size: entry.size,
            });
            if kind != "other" {
                entries.insert(id, entry);
            }
        }
        let mut history = self.0.lock();
        history.push_back(entries);
        if history.len() > 4 {
            history.pop_front();
        }
        WorkFiles {
            folders: data.folders.into_iter().collect(),
            files,
            partial: data.partial,
        }
    }
}

#[derive(Serialize)]
pub struct WorkFiles {
    folders: Vec<String>,
    files: Vec<FileInfo>,
    partial: bool,
}
#[derive(Serialize)]
struct FileInfo {
    id: String,
    path: String,
    kind: &'static str,
    size: Option<u64>,
    local: bool,
}

fn content_type(name: &str) -> Option<&'static str> {
    let ext = Path::new(name)
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or_default()
        .to_ascii_lowercase();
    Some(match ext.as_str() {
        "mp3" | "wav" | "flac" | "m4a" | "ogg" | "opus" | "part" => return None,
        "jpg" | "jpeg" | "jfif" => "image/jpeg",
        "png" | "apng" => "image/png",
        "bmp" => "image/bmp",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "avif" => "image/avif",
        "txt" | "md" | "markdown" | "srt" | "ass" | "ssa" | "lrc" | "vtt" | "csv" | "json"
        | "nfo" | "log" | "cue" | "tsv" => "text/plain",
        "mp4" | "m4v" => "video/mp4",
        "mov" => "video/quicktime",
        "webm" => "video/webm",
        "mkv" => "video/x-matroska",
        "avi" => "video/x-msvideo",
        "ogv" => "video/ogg",
        "wmv" => "video/x-ms-wmv",
        "flv" => "video/x-flv",
        "m2ts" | "ts" => "video/mp2t",
        _ => "other",
    })
}

#[derive(Default)]
struct Index {
    folders: BTreeSet<String>,
    files: BTreeMap<String, Entry>,
    partial: bool,
}
impl Index {
    fn add(&mut self, path: String, source: Source, size: Option<u64>) {
        let path = path.replace('\\', "/");
        let Some(mime) = content_type(&path) else {
            return;
        };
        if path.is_empty()
            || path
                .split('/')
                .any(|s| s == ".." || s == "." || s.is_empty())
        {
            return;
        }
        // A downloaded copy of a remote file wins over the network.
        if self
            .files
            .get(&path)
            .is_some_and(|e| matches!(e.source, Source::Local(_)))
        {
            return;
        }
        self.files.insert(path, Entry { source, size, mime });
    }
    fn scan(&mut self, library: &str, relative: &str) {
        let Ok(root) = Path::new(library).canonicalize() else {
            self.partial = true;
            return;
        };
        let direct = relative == "__root_direct__";
        let path = if direct || relative == "." {
            root.clone()
        } else {
            root.join(relative)
        };
        let Ok(folder) = path.canonicalize() else {
            self.partial = true;
            return;
        };
        if !folder.starts_with(&root) || !folder.is_dir() {
            self.partial = true;
            return;
        }
        let entries = WalkDir::new(&folder)
            .min_depth(1)
            .max_depth(if direct { 1 } else { 32 })
            .follow_links(false)
            .into_iter()
            .filter_entry(|e| !link(e));
        for result in entries {
            let Ok(entry) = result else {
                self.partial = true;
                continue;
            };
            let name = super::library::normalize_rel_path(&folder, entry.path());
            if entry.file_type().is_dir() {
                // Direct files were imported separately from each child work.
                if !direct {
                    self.folders.insert(name);
                }
            } else if entry.file_type().is_file() && content_type(&name).is_some() {
                let size = entry.metadata().ok().map(|m| m.len());
                self.add(name, Source::Local(entry.into_path()), size);
            }
        }
    }
    fn online(&mut self, source: &str, tree: &str) {
        match parse_work_tree(source, tree, &mut |path| {
            self.folders.insert(path.to_owned());
        }) {
            Ok(nodes) => {
                for node in nodes {
                    if node.node_type == "audio" {
                        continue;
                    }
                    let remote = ProviderMediaRef {
                        provider: PROVIDER_ASMR_ONE.into(),
                        source_work_id: source.into(),
                        remote_file_id: node.remote_file_id,
                        remote_relative_path: node.relative_path.clone(),
                    };
                    self.add(
                        node.relative_path,
                        Source::Remote(remote),
                        node.byte_size.and_then(|n| n.try_into().ok()),
                    );
                }
            }
            Err(_) => self.partial = true,
        }
    }
}

fn link(entry: &walkdir::DirEntry) -> bool {
    if entry.file_type().is_symlink() {
        return true;
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        // Junctions can lead into a different work or outside the library.
        if entry.file_type().is_dir() {
            return entry
                .metadata()
                .map(|m| m.file_attributes() & 0x400 != 0)
                .unwrap_or(true);
        }
    }
    false
}

fn index(db: &Database, work: &str) -> AppResult<Index> {
    // Release the DB before filesystem access (including removable drives).
    let (roots, trees, attached) = db.with_conn(|conn| {
        let mut st = conn.prepare(
            "SELECT r.absolute_path,e.relative_work_path FROM library_entries e
             JOIN library_roots r ON e.root_id=r.id WHERE e.work_id=?1",
        )?;
        let roots = st
            .query_map([work], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        let mut st = conn.prepare(
            "SELECT source_work_id,cached_tree_json FROM work_sources
             WHERE work_id=?1 AND provider=?2 AND length(cached_tree_json)>0",
        )?;
        let trees = st
            .query_map([work, PROVIDER_ASMR_ONE], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        let mut st = conn.prepare(
            "SELECT COALESCE(NULLIF(relative_path,''),title),absolute_path,source_work_id,
                    remote_file_id,byte_size FROM attachments WHERE work_id=?1 AND root_id IS NULL",
        )?;
        let attached = st
            .query_map([work], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, Option<String>>(1)?,
                    r.get::<_, Option<String>>(2)?,
                    r.get::<_, Option<String>>(3)?,
                    r.get::<_, Option<i64>>(4)?,
                ))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok((roots, trees, attached))
    })?;
    let mut data = Index::default();
    for (source, tree) in trees {
        data.online(&source, &tree);
    }
    for (name, absolute, source, file, bytes) in attached {
        if let Some(path) = absolute
            .as_deref()
            .filter(|p| !p.is_empty())
            .and_then(|p| Path::new(p).canonicalize().ok())
            .filter(|p| p.is_file())
        {
            if content_type(&path.to_string_lossy()) == content_type(&name) {
                let size = path.metadata().ok().map(|m| m.len());
                data.add(name, Source::Local(path), size);
                continue;
            }
        }
        if let (Some(source_work_id), Some(remote_file_id)) = (source, file) {
            if !data.files.contains_key(&name) {
                let remote = ProviderMediaRef {
                    provider: PROVIDER_ASMR_ONE.into(),
                    source_work_id,
                    remote_file_id,
                    remote_relative_path: name.clone(),
                };
                data.add(
                    name,
                    Source::Remote(remote),
                    bytes.and_then(|n| n.try_into().ok()),
                );
            }
        }
    }
    for (root, relative) in roots {
        data.scan(&root, &relative)
    }
    Ok(data)
}
#[tauri::command]
pub async fn list_work_files(
    state: State<'_, AppState>,
    catalog: State<'_, Catalog>,
    work_id: String,
) -> AppResult<WorkFiles> {
    let db = state.db.clone();
    let data = tokio::task::spawn_blocking(move || index(&db, &work_id))
        .await
        .map_err(|_| missing())??;
    Ok(catalog.publish(data))
}

#[derive(Clone, Copy)]
struct Slice {
    first: u64,
    last: u64,
    total: u64,
}
fn slice_for(range: &str, size: u64) -> Option<Slice> {
    let (first, last) = range.strip_prefix("bytes=")?.split_once('-')?;
    let end = size.checked_sub(1)?;
    let (first, last) = if first.is_empty() {
        (size.saturating_sub(last.parse::<u64>().ok()?), end)
    } else {
        (
            first.parse().ok()?,
            if last.is_empty() {
                end
            } else {
                last.parse::<u64>().ok()?.min(end)
            },
        )
    };
    (first <= last).then_some(Slice {
        first,
        last: last.min(first.saturating_add(VIDEO_CHUNK - 1)),
        total: size,
    })
}

async fn remote_get(
    provider: &AsmrOneProvider,
    reference: &ProviderMediaRef,
    range: Option<&str>,
) -> AppResult<reqwest::Response> {
    for refresh in [false, true] {
        let media = provider
            .resolve_media(reference, MediaPurpose::Play, refresh)
            .await?;
        let url = url::Url::parse(&media.url).map_err(|_| missing())?;
        if !matches!(url.scheme(), "https" | "http") {
            return Err(missing());
        }
        let mut request = provider
            .build_download_client()?
            .get(url)
            .timeout(Duration::from_secs(45));
        for (name, value) in media.headers {
            request = request.header(name, value);
        }
        if let Some(value) = range {
            request = request
                .header(header::RANGE, value)
                .header(header::ACCEPT_ENCODING, "identity");
        }
        let result = request.send().await.map_err(|_| {
            AppError::new(
                ErrorCode::NetworkUnavailable,
                "无法加载在线文件，请检查网络后重试。",
            )
        })?;
        if result.status().is_success() {
            return Ok(result);
        }
        if !matches!(result.status().as_u16(), 401 | 403 | 404) {
            break;
        }
    }
    Err(missing())
}
async fn remote_bytes(mut response: reqwest::Response, limit: u64) -> AppResult<Vec<u8>> {
    if response.content_length().is_some_and(|n| n > limit) {
        return Err(invalid("文件超过预览大小限制。"));
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| missing())? {
        if (bytes.len() + chunk.len()) as u64 > limit {
            return Err(invalid("文件超过预览大小限制。"));
        }
        bytes.extend_from_slice(&chunk);
    }
    Ok(bytes)
}
async fn local_file(path: &Path) -> AppResult<tokio::fs::File> {
    // Reject files or ancestor folders swapped for links after enumeration.
    if tokio::fs::canonicalize(path).await.map_err(|_| missing())? != path {
        return Err(missing());
    }
    tokio::fs::File::open(path).await.map_err(|_| missing())
}
async fn whole(provider: &AsmrOneProvider, source: &Source, limit: u64) -> AppResult<Vec<u8>> {
    match source {
        Source::Local(path) => {
            let file = local_file(path).await?;
            let mut data = Vec::new();
            file.take(limit + 1)
                .read_to_end(&mut data)
                .await
                .map_err(|_| missing())?;
            if data.len() as u64 > limit {
                return Err(invalid("文件超过预览大小限制。"));
            }
            Ok(data)
        }
        Source::Remote(remote) => {
            remote_bytes(remote_get(provider, remote, None).await?, limit).await
        }
    }
}

#[tauri::command]
pub async fn read_work_text(
    state: State<'_, AppState>,
    catalog: State<'_, Catalog>,
    id: String,
) -> AppResult<tauri::ipc::Response> {
    let entry = catalog.get(&id)?;
    if entry.mime != "text/plain" {
        return Err(invalid("请选择文本文件。"));
    }
    if entry.size.is_some_and(|n| n > TEXT_LIMIT) {
        return Err(invalid("文本预览最多支持 8 MB。"));
    }
    let data = whole(&state.provider, &entry.source, TEXT_LIMIT).await?;
    Ok(tauri::ipc::Response::new(data))
}

type Reply = Response<Vec<u8>>;
fn empty(status: u16) -> Reply {
    Response::builder().status(status).body(Vec::new()).unwrap()
}
fn payload(mime: &str, part: Option<Slice>, data: Vec<u8>, length: u64) -> Reply {
    let mut response = Response::builder()
        .header(header::CONTENT_TYPE, mime)
        .header(header::CONTENT_LENGTH, length)
        .header("X-Content-Type-Options", "nosniff")
        .header(header::CACHE_CONTROL, "private, no-store");
    if mime.starts_with("video/") {
        response = response.header(header::ACCEPT_RANGES, "bytes")
    }
    if let Some(s) = part {
        response = response.status(206).header(
            header::CONTENT_RANGE,
            format!("bytes {}-{}/{}", s.first, s.last, s.total),
        );
    }
    response.body(data).unwrap()
}
async fn binary(
    provider: &AsmrOneProvider,
    item: Entry,
    req: &Request<Vec<u8>>,
) -> AppResult<Reply> {
    let head = req.method() == "HEAD";
    if !head && req.method() != "GET" {
        return Ok(empty(405));
    }
    if item.mime.starts_with("image/") {
        if item.size.is_some_and(|n| n > IMAGE_LIMIT) {
            return Ok(empty(413));
        }
        if let Some(size) = item.size.filter(|_| head) {
            return Ok(payload(item.mime, None, Vec::new(), size));
        }
        let data = whole(provider, &item.source, IMAGE_LIMIT).await?;
        let length = data.len() as u64;
        return Ok(payload(
            item.mime,
            None,
            if head { Vec::new() } else { data },
            length,
        ));
    }
    if !item.mime.starts_with("video/") {
        return Ok(empty(415));
    }
    let mut file = None;
    let size = match &item.source {
        Source::Local(path) => {
            let f = local_file(path).await?;
            let length = f.metadata().await.map_err(|_| missing())?.len();
            file = Some(f);
            length
        }
        Source::Remote(reference) => match item.size.filter(|n| *n > 0) {
            Some(size) => size,
            None => {
                let res = remote_get(provider, reference, Some("bytes=0-0")).await?;
                res.headers()
                    .get(header::CONTENT_RANGE)
                    .and_then(|v| v.to_str().ok())
                    .and_then(|s| s.split_once('/'))
                    .and_then(|(_, n)| n.parse().ok())
                    .or_else(|| res.content_length())
                    .ok_or_else(missing)?
            }
        },
    };
    if head {
        return Ok(payload(item.mime, None, Vec::new(), size));
    }
    let requested = req
        .headers()
        .get(header::RANGE)
        .and_then(|x| x.to_str().ok());
    let Some(part) = slice_for(requested.unwrap_or("bytes=0-"), size) else {
        return Ok(Response::builder()
            .status(416)
            .header(header::CONTENT_RANGE, format!("bytes */{size}"))
            .body(Vec::new())
            .unwrap());
    };
    let length = part.last - part.first + 1;
    let data = if let Some(mut f) = file {
        f.seek(std::io::SeekFrom::Start(part.first)).await?;
        let mut buf = vec![0; length as usize];
        f.read_exact(&mut buf).await?;
        buf
    } else if let Source::Remote(r) = &item.source {
        let header = format!("bytes={}-{}", part.first, part.last);
        let res = remote_get(provider, r, Some(&header)).await?;
        if res.status() == 206 {
            let start = format!("bytes {}-", part.first);
            if !res
                .headers()
                .get(header::CONTENT_RANGE)
                .and_then(|v| v.to_str().ok())
                .is_some_and(|s| s.starts_with(&start))
            {
                return Err(missing());
            }
            remote_bytes(res, length).await?
        } else {
            // Non-seekable servers may still return a short clip in full.
            let data = remote_bytes(res, IMAGE_LIMIT).await?;
            data.get(part.first as usize..=part.last as usize)
                .ok_or_else(missing)?
                .to_vec()
        }
    } else {
        return Err(missing());
    };
    if data.len() as u64 != length {
        return Err(missing());
    }
    Ok(payload(
        item.mime,
        (requested.is_some() || length < size).then_some(part),
        data,
        length,
    ))
}

pub fn serve(
    ctx: tauri::UriSchemeContext<'_, tauri::Wry>,
    request: Request<Vec<u8>>,
    respond: tauri::UriSchemeResponder,
) {
    let app = ctx.app_handle();
    if ctx.webview_label() != "main" {
        respond.respond(empty(403));
        return;
    }
    let Some(state) = app.try_state::<AppState>() else {
        respond.respond(empty(503));
        return;
    };
    let Ok(file) = app
        .state::<Catalog>()
        .get(request.uri().path().trim_start_matches('/'))
    else {
        respond.respond(empty(404));
        return;
    };
    let provider = state.provider.clone();
    tauri::async_runtime::spawn(async move {
        let result = binary(&provider, file, &request)
            .await
            .unwrap_or_else(|_| empty(404));
        respond.respond(result);
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[tokio::test]
    async fn browse_imported_work_and_serve_only_listed_files() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().join("library");
        let work = root.join("A");
        fs::create_dir_all(work.join("Extras/空")).unwrap();
        fs::create_dir_all(root.join("B")).unwrap();
        fs::write(root.join("B/private.txt"), b"other work").unwrap();
        fs::write(root.join("cover.JPG"), b"cover").unwrap();
        fs::write(work.join("Extras/台本.txt"), b"sample").unwrap();
        fs::write(work.join("Extras/clip.MP4"), b"0123456789").unwrap();
        fs::write(work.join("notes.zip"), b"unsupported").unwrap();
        let db = Database::open_and_migrate(&temp.path().join("data"), &temp.path().join("cache"))
            .unwrap();
        db.with_conn(|c| {
            c.execute("INSERT INTO library_roots(id,absolute_path,display_name,created_at) VALUES('r',?1,'root','now')", [root.to_string_lossy().as_ref()])?;
            c.execute_batch("INSERT INTO works(id,title,created_at,updated_at) VALUES('w','sample','now','now');
                INSERT INTO library_entries(root_id,relative_work_path,work_id,dir_mtime_ms,last_seen_at)
                VALUES('r','A','w',0,'now');")?;
            Ok(())
        }).unwrap();
        let catalog = Catalog::default();
        let list = catalog.publish(index(&db, "w").unwrap());
        assert!(!list.partial);
        assert_eq!(list.folders, ["Extras", "Extras/空"]);
        assert_eq!(list.files.len(), 3);
        assert!(index(&db, "unknown").unwrap().files.is_empty());
        assert!(catalog.get("Extras/clip.MP4").is_err());
        let id = |kind: &str| {
            list.files
                .iter()
                .find(|f| f.kind == kind)
                .unwrap()
                .id
                .clone()
        };
        assert!(catalog.get(&id("other")).is_err());
        let provider = AsmrOneProvider::new(db);
        let text = catalog.get(&id("text")).unwrap();
        assert_eq!(whole(&provider, &text.source, 10).await.unwrap(), b"sample");
        assert!(whole(&provider, &text.source, 5).await.is_err());
        let clip = catalog.get(&id("video")).unwrap();
        let req = Request::builder()
            .header(header::RANGE, "bytes=2-5")
            .body(Vec::new())
            .unwrap();
        let reply = binary(&provider, clip.clone(), &req).await.unwrap();
        assert_eq!(reply.status(), 206);
        assert_eq!(reply.headers()[header::CONTENT_RANGE], "bytes 2-5/10");
        assert_eq!(reply.headers()[header::CONTENT_TYPE], "video/mp4");
        assert_eq!(reply.body(), b"2345");
        let invalid = Request::builder()
            .header(header::RANGE, "bytes=10-")
            .body(Vec::new())
            .unwrap();
        assert_eq!(
            binary(&provider, clip, &invalid).await.unwrap().status(),
            416
        );
        let mut direct = Index::default();
        direct.scan(&root.to_string_lossy(), "__root_direct__");
        assert!(direct.folders.is_empty());
        assert_eq!(direct.files.len(), 1);
        let file = &catalog.publish(direct).files[0];
        let get = Request::builder().body(Vec::new()).unwrap();
        let image = binary(&provider, catalog.get(&file.id).unwrap(), &get)
            .await
            .unwrap();
        assert_eq!(image.headers()[header::CONTENT_TYPE], "image/jpeg");
        assert_eq!(image.body(), b"cover");
        for _ in 0..4 {
            catalog.publish(Index::default());
        }
        assert!(catalog.get(&id("text")).is_err());
    }

    #[test]
    fn online_includes_empty_folders_and_prefers_downloaded_file() {
        let mut data = Index::default();
        data.online("123", r#"[{"type":"folder","title":"Extra","children":[
            {"title":"movie.mp4","size":42},{"title":"cover.png"},{"title":"script.srt"},
            {"type":"folder","title":"Bonus","children":[]},{"type":"audio","title":"sound.wav"}]}]"#);
        assert!(!data.partial);
        assert!(data.folders.contains("Extra/Bonus"));
        data.add(
            "Extra/cover.png".into(),
            Source::Local("cover.png".into()),
            Some(12),
        );
        let list = Catalog::default().publish(data);
        assert_eq!(list.files.len(), 3);
        assert!(list.files.iter().any(|f| f.kind == "image" && f.local));
        assert!(list
            .files
            .iter()
            .any(|f| f.kind == "video" && !f.local && f.size == Some(42)));
        assert!(list.files.iter().any(|f| f.kind == "text" && !f.local));
    }

    #[test]
    fn video_range_handles_suffix_limits_and_invalid_requests() {
        assert_eq!(slice_for("bytes=-5", 20).unwrap().first, 15);
        assert_eq!(slice_for("bytes=5-100", 20).unwrap().last, 19);
        assert_eq!(
            slice_for("bytes=10-", VIDEO_CHUNK * 3).unwrap().last,
            VIDEO_CHUNK + 9
        );
        for bad in ["bytes=-0", "bytes=2-1", "bytes=3-4,8-9", "bytes=-", "wrong"] {
            assert!(slice_for(bad, 10).is_none());
        }
        assert!(slice_for("bytes=0-", 0).is_none());
    }
}
