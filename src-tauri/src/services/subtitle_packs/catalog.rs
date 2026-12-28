use super::{invalid, pack_code, AppResult, MIB};
use serde_json::{json, Value};
use std::io::{Cursor, Read, Write};
use zip::{write::SimpleFileOptions, ZipWriter};

pub(super) const YAAS: &str = "https://alist-public.imoutoheaven.org";
const ROOT: &str = "/SP后端1[音声分区]/LRCs";
const REPO: &str = "jiangdaolia/subtitle-library";
const LRCLIB: &str = "https://lrclib.net/api";
const MAX_FILES: usize = 64;

pub(super) fn limited(input: impl Read, limit: usize) -> AppResult<Vec<u8>> {
    let mut bytes = Vec::new();
    input.take((limit + 1) as u64).read_to_end(&mut bytes)?;
    if bytes.len() > limit {
        return Err(invalid("字幕源响应过大"));
    }
    Ok(bytes)
}

pub(super) fn parse(input: impl Read) -> AppResult<Value> {
    serde_json::from_slice(&limited(input, 2 * MIB)?).map_err(|_| invalid("字幕源格式无效"))
}

#[derive(Clone, Debug)]
pub(super) struct Hit {
    pub kind: &'static str,
    path: String,
}

fn safe(name: &str) -> bool {
    !matches!(name, "" | "." | "..")
        && name.len() <= 512
        && !name.contains(['/', '\\', ':'])
        && !name.chars().any(char::is_control)
}

fn hit(row: &Value, code: &str) -> Option<Hit> {
    let name = row["name"].as_str()?;
    if !safe(name)
        || !name.to_ascii_lowercase().ends_with(".zip")
        || !name.get(..code.len())?.eq_ignore_ascii_case(code)
        || pack_code(name).as_deref() != Some(code)
        || row["is_dir"].as_bool() != Some(false)
        || row["size"].as_u64().is_some_and(|n| n > (16 * MIB) as u64)
    {
        return None;
    }
    let parent = row["parent"].as_str()?;
    let parent = parent.strip_prefix("/guest").unwrap_or(parent);
    let sub = parent.strip_prefix(ROOT)?.strip_prefix('/')?;
    if !sub.split('/').all(safe) {
        return None;
    }
    let kind = match sub.split('/').next()? {
        "DLSite 官中VTT" => "official",
        "风花雪月汉化组音声LRC合集" => "fenghua",
        "北极汉化组汉化LRC合集" => "arctic",
        s if s.starts_with("ASMR.One LRC [") => "one",
        s if s.starts_with("whisper ") && s.contains("AI汉化 LRC") => "whisper",
        _ => return None,
    };
    Some(Hit {
        kind,
        path: format!("{parent}/{name}"),
    })
}

pub(super) fn search<R: Read>(
    code: &str,
    get: &mut impl FnMut(&str, Option<Value>) -> AppResult<R>,
) -> AppResult<Vec<Hit>> {
    // OpenList ranks fuzzy matches before exact hits for some six-digit IDs.
    let mut hits = Vec::new();
    for page in 1..=4 {
        let data = parse(get(
            &format!("{YAAS}/api/fs/search"),
            Some(json!({
                "parent":ROOT, "keywords":code, "scope":0, "page":page, "per_page":100
            })),
        )?)?;
        if data["code"] != 200 {
            return Err(invalid("YAAS 检索失败"));
        }
        let result = &data["data"];
        if result["total"] == 0 {
            break;
        }
        let rows = result["content"]
            .as_array()
            .ok_or_else(|| invalid("YAAS 索引无效"))?;
        hits.extend(rows.iter().filter_map(|row| hit(row, code)));
        if rows.len() < 100 || result["total"].as_u64().unwrap_or(0) <= page * 100 {
            break;
        }
    }
    Ok(hits)
}

fn allowed_url(raw: &str) -> bool {
    let Ok(url) = url::Url::parse(raw) else {
        return false;
    };
    let host = url.host_str().unwrap_or_default();
    let node = host
        .strip_prefix("alist-public-landing-p")
        .and_then(|s| s.strip_suffix(".imoutoheaven.org"));
    url.scheme() == "https"
        && url.username().is_empty()
        && url.password().is_none()
        && url.port().is_none()
        && (host == "alist-public.imoutoheaven.org"
            || node.is_some_and(|n| n.len() == 2 && n.bytes().all(|b| b.is_ascii_digit())))
}

#[test]
fn untrusted_zip_urls_are_rejected() {
    for url in [
        "http://alist-public.imoutoheaven.org/sub",
        "https://alist-public-landing-p01.imoutoheaven.org.invalid/sub",
        "https://127.0.0.1/file",
        "https://u@alist-public.imoutoheaven.org/",
    ] {
        assert!(!allowed_url(url));
    }
}

pub(super) fn download<R: Read>(
    item: &Hit,
    get: &mut impl FnMut(&str, Option<Value>) -> AppResult<R>,
) -> AppResult<R> {
    let meta = parse(get(
        &format!("{YAAS}/api/fs/get"),
        Some(json!({"path":item.path})),
    )?)?;
    let file = &meta["data"];
    if meta["code"] != 200
        || file["name"].as_str() != item.path.rsplit('/').next()
        || file["size"].as_u64().unwrap_or(u64::MAX) > (16 * MIB) as u64
    {
        return Err(invalid("YAAS 文件信息无效"));
    }
    let raw = file["raw_url"]
        .as_str()
        .filter(|v| allowed_url(v))
        .ok_or_else(|| invalid("YAAS 地址无效"))?;
    // Use only the server-provided URL. No redirects or challenge handling.
    get(raw, None)
}

pub(super) fn assemble(files: Vec<(String, Vec<u8>)>) -> AppResult<Vec<u8>> {
    let mut zip = ZipWriter::new(Cursor::new(Vec::new()));
    let mut total = 0;
    for (name, data) in files {
        total += data.len();
        if total > 32 * MIB || data.len() > 8 * MIB {
            return Err(invalid("字幕文件过大"));
        }
        zip.start_file(name, SimpleFileOptions::default())
            .map_err(|_| invalid("无法打包字幕"))?;
        zip.write_all(&data)?;
    }
    Ok(zip
        .finish()
        .map_err(|_| invalid("无法打包字幕"))?
        .into_inner())
}

pub(super) fn github<R: Read>(
    code: &str,
    get: &mut impl FnMut(&str, Option<Value>) -> AppResult<R>,
) -> AppResult<Option<Vec<u8>>> {
    let base = format!("https://api.github.com/repos/{REPO}/git/trees/main?recursive=1");
    let tree = parse(get(&base, None)?)?;
    let items = tree["tree"]
        .as_array()
        .ok_or_else(|| invalid("日中字幕库索引无效"))?;
    let prefix = format!("{code}/");
    let mut files = vec![];
    let mut left = 32 * MIB;
    for item in items {
        let Some(name) = item["path"].as_str().and_then(|p| p.strip_prefix(&prefix)) else {
            continue;
        };
        if item["type"] != "blob"
            || !safe(name)
            || !name.ends_with(".srt")
            || name.ends_with(".ja.srt")
            || item["size"].as_u64().unwrap_or(0) > (8 * MIB) as u64
        {
            continue;
        }
        if files.len() >= MAX_FILES {
            break;
        }
        let url = format!(
            "https://raw.githubusercontent.com/{REPO}/main/{code}/{}",
            urlencoding::encode(name)
        );
        let bytes = limited(get(&url, None)?, left.min(8 * MIB))?;
        left -= bytes.len();
        if !bytes.is_empty() {
            files.push((name.to_owned(), bytes));
        }
    }
    if files.is_empty() {
        return Ok(None);
    }
    assemble(files).map(Some)
}

// Only request timed spoken tracks in an exact RJ album. No broad title searches.
pub(super) fn lrclib<R: Read>(
    code: &str,
    get: &mut impl FnMut(&str, Option<Value>) -> AppResult<R>,
) -> AppResult<Option<Vec<u8>>> {
    let data = parse(get(&format!("{LRCLIB}/v2/search?q={code}"), None)?)?;
    let items = data.as_array().ok_or_else(|| invalid("LRCLIB 索引无效"))?;
    let mut files = vec![];
    let mut names = std::collections::HashSet::new();
    for row in items.iter().take(20) {
        let (Some(id), Some(name)) = (row["id"].as_u64(), row["trackName"].as_str()) else {
            continue;
        };
        if row["albumName"] != code
            || row["hasSyncedLyrics"] != true
            || row["instrumental"] == true
            || !safe(name)
            || !names.insert(name)
        {
            continue;
        }
        let record = parse(get(&format!("{LRCLIB}/get/{id}"), None)?)?;
        if record["albumName"] != code || record["id"] != id || record["trackName"] != name {
            continue;
        }
        if let Some(text) = record["syncedLyrics"]
            .as_str()
            .filter(|s| !s.trim().is_empty())
        {
            files.push((format!("{name}.lrc"), text.as_bytes().to_vec()));
        }
    }
    if files.is_empty() {
        return Ok(None);
    }
    assemble(files).map(Some)
}
