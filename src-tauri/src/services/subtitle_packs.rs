//! Anonymous subtitle sources. Packs never replace attachments or
//! enter a library scan. Archive names are never used as filesystem paths.
mod catalog;
use super::library::{parse_subtitle_bytes, score_subtitle_track_match};
use crate::{
    db::Database,
    domain::{AppError, AppResult, AttachmentDto, ErrorCode, SubtitleCueDto},
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    fs::{self, File},
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::LazyLock,
    time::{Duration, Instant, SystemTime},
};
use zip::ZipArchive;

const ORIGIN: &str = "https://one.10071008.xyz/";
const ONLINE: &str = "subtitle_packs_online";
const MIB: usize = 1024 * 1024;
const RETRY_DELAY: Duration = Duration::from_secs(5 * 60);
const INDEX_TTL: Duration = Duration::from_secs(60 * 60);
// Order is significant. Match quality breaks ties within the same tier.
const KINDS: [(&str, &str); 10] = [
    ("local", "本地包"),
    ("official", "DLsite 官中 · YAAS"),
    ("fenghua", "风花雪月 · YAAS"),
    ("arctic", "北极 · YAAS"),
    ("manual", "来春屋·人工"),
    ("one", "ASMR.one 合集 · YAAS"),
    ("lrclib", "LRCLIB"),
    ("ai", "来春屋·AI"),
    ("github", "日中字幕库 · AI"),
    ("whisper", "Whisper · YAAS"),
];

fn tier(kind: &str) -> u8 {
    match kind {
        "local" => 0,
        "official" => 1,
        "fenghua" | "arctic" | "manual" => 2,
        "one" | "lrclib" => 3,
        _ => 4,
    }
}

pub(super) fn attachment_tier(item: &AttachmentDto) -> u8 {
    if item.remote_file_id.is_none() {
        return 0;
    }
    static AI: LazyLock<regex::Regex> = LazyLock::new(|| {
        regex::Regex::new(r"(?i)(?:^|[^a-z])(?:ai|whisper)(?:[^a-z]|$)|机翻|機翻|机器翻译").unwrap()
    });
    let text = format!(
        "{} {}",
        item.title,
        item.relative_path.as_deref().unwrap_or_default()
    );
    if AI.is_match(&text) {
        4
    } else if text.contains("官中") || text.contains("官方中文") {
        1
    } else if ["人工", "汉化组", "漢化組"]
        .iter()
        .any(|tag| text.contains(tag))
    {
        2
    } else {
        3
    }
}

pub(super) fn preferred_tier(db: &Database, version: &str, item: &AttachmentDto) -> u8 {
    if item.id.starts_with("pack:")
        || db
            .get_setting(&format!("subtitle_attachment:{version}"))
            .ok()
            .flatten()
            .as_ref()
            == Some(&item.id)
    {
        return 0;
    }
    attachment_tier(item)
}

fn invalid(msg: impl Into<String>) -> AppError {
    AppError::new(ErrorCode::InvalidInput, msg.into())
}

fn pack_code(input: &str) -> Option<String> {
    static CODE: LazyLock<regex::Regex> = LazyLock::new(|| {
        regex::Regex::new(r"(?i)(?:^|[^a-z0-9])(RJ|BJ|VJ)([0-9]{5,9})(?:[^a-z0-9]|$)").unwrap()
    });
    let m = CODE.captures(input)?;
    Some(format!("{}{:0>6}", m[1].to_ascii_uppercase(), &m[2]))
}

#[derive(Deserialize)]
struct Index {
    sources: Vec<Source>,
}

#[derive(Deserialize)]
struct Source {
    #[serde(default)]
    key: String,
    dir: String,
    #[serde(deserialize_with = "index_codes")]
    ids: HashSet<String>,
}

fn index_codes<'de, D: serde::Deserializer<'de>>(d: D) -> Result<HashSet<String>, D::Error> {
    Ok(Vec::<String>::deserialize(d)?
        .into_iter()
        .filter_map(|id| pack_code(&id))
        .collect())
}

fn urls(index: &Index, code: &str) -> BTreeMap<&'static str, String> {
    let mut result = BTreeMap::new();
    for source in &index.sources {
        let dir = source.dir.strip_prefix(ORIGIN).unwrap_or(&source.dir);
        let dir = dir.strip_prefix('/').unwrap_or(dir);
        if dir.is_empty()
            || !dir.ends_with('/')
            || dir.starts_with('/')
            || dir.contains("//")
            || !dir
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b"-_/".contains(&c))
            || !source.ids.contains(code)
        {
            continue;
        }
        let kind = if source.key == "manual" {
            "manual"
        } else {
            "ai"
        };
        result.insert(kind, format!("{ORIGIN}{dir}{code}.zip"));
    }
    result
}

pub fn enabled(db: &Database) -> bool {
    db.get_setting(ONLINE).ok().flatten().as_deref() == Some("true")
}

pub fn automatic_for(db: &Database, version: &str) -> bool {
    enabled(db) && db.get_setting(&key(version)).ok().flatten().as_deref() != Some("original")
}

pub(super) fn explicit_choice(db: &Database, version: &str) -> bool {
    [key(version), format!("subtitle_attachment:{version}")]
        .iter()
        .any(|k| db.get_setting(k).ok().flatten().is_some_and(|id| !id.is_empty()))
}

/// A bound Japanese original can outrank a second, Chinese attachment in
/// ordinary library matching. Check both without rebinding or editing either.
pub(super) fn matched_chinese(db: &Database, version: &str) -> Option<(u8, Vec<SubtitleCueDto>)> {
    let target = track(db, version).ok()?;
    let files = db.get_work_detail(&target.work).ok()?.attachments;
    let count = files.iter().filter(|a| a.attachment_type == "subtitle").count();
    let mut ranked: Vec<_> = files.iter()
        .filter(|a| a.attachment_type == "subtitle" && a.absolute_path.is_some() && a.availability == "available")
        .filter_map(|a| {
            let score = if a.version_id.as_deref() == Some(version) { i32::MAX } else {
                score_subtitle_track_match(&a.title, a.relative_path.as_deref(), &target.title,
                    &target.directory, target.tracks, count)
            };
            (score > 0).then_some((attachment_tier(a), std::cmp::Reverse(score), a))
        }).collect();
    ranked.sort_by_key(|(tier, score, _)| (*tier, *score));
    let library = super::library::LibraryService::new(db.clone());
    ranked.into_iter().find_map(|(tier, _, a)| {
        library.load_subtitle_cues(&a.id).ok()
            .filter(|cues| super::subtitle_tasks::has_chinese(cues))
            .map(|cues| (tier, cues))
    })
}

fn manual_key(code: &str, kind: &str) -> String {
    format!("subtitle_pack_fetched:{code}:{kind}")
}

fn available(db: &Database, code: &str, kind: &str) -> bool {
    kind == "local"
        || enabled(db)
        || db
            .get_setting(&manual_key(code, kind))
            .ok()
            .flatten()
            .as_deref()
            == Some("true")
}

// Site IDs and store numbers are not interchangeable, notably for BJ/VJ.
fn work_code(db: &Database, work: &str) -> AppResult<Option<String>> {
    let code = db.with_conn(|conn| {
        let (code, title): (Option<String>, String) =
            conn.query_row("SELECT rj_code,title FROM works WHERE id=?1", [work], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })?;
        if let Some(code) = code.as_deref().and_then(pack_code) {
            return Ok(Some(code));
        }
        Ok(crate::db::repo::imported_work_code(conn, work, &title)?
            .as_deref()
            .and_then(pack_code))
    })?;
    if code.is_some() {
        return Ok(code);
    }
    Ok(db
        .get_setting(&format!("subtitle_pack_work:{work}"))?
        .as_deref()
        .and_then(pack_code))
}

fn path(db: &Database, code: &str, kind: &str) -> PathBuf {
    let base = if kind == "local" {
        &db.data_dir
    } else {
        &db.cache_dir
    };
    base.join("subtitle-packs")
        .join(format!("{code}-{kind}.zip"))
}

fn archive(file: &Path) -> AppResult<ZipArchive<File>> {
    let file = File::open(file)?;
    if file.metadata()?.len() > (16 * MIB) as u64 {
        return Err(invalid("字幕包超过 16 MiB"));
    }
    let zip = ZipArchive::new(file).map_err(|_| invalid("无法打开 ZIP 字幕包"))?;
    if zip.len() > 512 {
        return Err(invalid("字幕包内文件过多"));
    }
    Ok(zip)
}

fn entries(zip: &mut ZipArchive<File>, code: &str) -> AppResult<Vec<String>> {
    let mut names = Vec::new();
    let mut total = 0;
    for i in 0..zip.len() {
        let entry = zip.by_index_raw(i).map_err(|_| invalid("字幕包目录无效"))?;
        let name = entry.name();
        if entry.is_dir()
            || entry.is_symlink()
            || name.len() > 1024
            || name.starts_with("__MACOSX/")
            || name.contains(['\\', ':'])
            || name.chars().any(char::is_control)
            || name.split('/').any(|p| matches!(p, "" | "." | ".."))
            || !matches!(
                name.rsplit('.')
                    .next()
                    .unwrap_or_default()
                    .to_ascii_lowercase()
                    .as_str(),
                "srt" | "vtt" | "lrc"
            )
            || pack_code(name).is_some_and(|owner| owner != code)
        {
            continue;
        }
        if entry.size() == 0 || entry.size() > (8 * MIB) as u64 {
            return Err(invalid("字幕包内文件大小无效"));
        }
        total += entry.size();
        if total > (32 * MIB) as u64 {
            return Err(invalid("解压后字幕过大"));
        }
        names.push(name.to_owned());
    }
    if names.is_empty() {
        return Err(invalid("字幕包内没有本作品的 LRC、SRT 或 VTT 字幕"));
    }
    Ok(names)
}

fn decode(zip: &mut ZipArchive<File>, name: &str) -> AppResult<Vec<SubtitleCueDto>> {
    let mut bytes = Vec::new();
    zip.by_name(name)
        .map_err(|_| invalid("字幕文件不可用"))?
        .take((8 * MIB + 1) as u64)
        .read_to_end(&mut bytes)?;
    if bytes.len() > 8 * MIB {
        return Err(invalid("字幕文件过大"));
    }
    let cues = parse_subtitle_bytes(&bytes, 0)?;
    if cues.is_empty() {
        return Err(invalid("字幕文件缺少可读取的时间轴"));
    }
    Ok(cues)
}

fn save(db: &Database, code: &str, kind: &str, input: impl Read) -> AppResult<()> {
    let target = path(db, code, kind);
    let folder = target.parent().unwrap();
    fs::create_dir_all(folder)?;
    let mut temp = tempfile::NamedTempFile::new_in(folder)?;
    let limit = (16 * MIB) as u64;
    if std::io::copy(&mut input.take(limit + 1), &mut temp)? > limit {
        return Err(invalid("字幕包超过 16 MiB"));
    }
    {
        let mut zip = archive(temp.path())?;
        if !entries(&mut zip, code)?
            .iter()
            .any(|name| decode(&mut zip, name).is_ok())
        {
            return Err(invalid("字幕包没有可读取的时间轴"));
        }
    }
    temp.persist(target)
        .map_err(|_| invalid("无法保存字幕包"))?;
    Ok(())
}

fn entry_id(kind: &str, code: &str, name: &str) -> String {
    format!(
        "pack:{kind}:{code}:{}",
        hex::encode(Sha256::digest(name.as_bytes()))
    )
}

pub fn read(db: &Database, id: &str) -> AppResult<Vec<SubtitleCueDto>> {
    let mut fields = id.split(':');
    let kind = fields.nth(1).unwrap_or_default();
    let code = fields.next().unwrap_or_default();
    if !KINDS.iter().any(|(key, _)| *key == kind)
        || pack_code(code).as_deref() != Some(code)
        || !available(db, code, kind)
    {
        return Err(invalid("此字幕来源未启用"));
    }
    let mut zip = archive(&path(db, code, kind))?;
    let name = entries(&mut zip, code)?
        .into_iter()
        .find(|n| entry_id(kind, code, n) == id)
        .ok_or_else(|| invalid("字幕包内容已变化，请重新选择"))?;
    decode(&mut zip, &name)
}

struct Track {
    work: String,
    code: Option<String>,
    title: String,
    directory: String,
    tracks: usize,
    below: u8,
    chinese_only: bool,
}

fn track(db: &Database, version: &str) -> AppResult<Track> {
    let mut track = db.with_conn(|conn| {
        Ok(conn.query_row(
            "SELECT w.id,w.rj_code,t.title,t.logical_dir_path,
            (SELECT COUNT(DISTINCT title) FROM tracks WHERE work_id=w.id)
            FROM track_versions v JOIN tracks t ON v.track_id=t.id JOIN works w ON w.id=t.work_id
            WHERE v.id=?1",
            [version],
            |r| {
                Ok(Track {
                    work: r.get(0)?,
                    code: r.get::<_, Option<String>>(1)?.and_then(|s| pack_code(&s)),
                    title: r.get(2)?,
                    directory: r.get(3)?,
                    tracks: r.get(4)?,
                    below: 5,
                    chinese_only: false,
                })
            },
        )?)
    })?;
    if track.code.is_none() {
        track.code = work_code(db, &track.work)?;
    }
    Ok(track)
}

#[derive(Serialize)]
pub struct Choice {
    id: String,
    title: String,
    #[serde(skip)]
    score: i32,
    #[serde(skip)]
    tier: u8,
}

fn choices(db: &Database, track: &Track) -> Vec<Choice> {
    let mut out = Vec::new();
    let Some(code) = &track.code else { return out };
    for (kind, label) in KINDS {
        let file = path(db, code, kind);
        if !file.is_file() || !available(db, code, kind) {
            continue;
        }
        let Ok(mut zip) = archive(&file) else {
            continue;
        };
        let Ok(names) = entries(&mut zip, code) else {
            continue;
        };
        for name in &names {
            let score = score_subtitle_track_match(
                name.rsplit('/').next().unwrap_or(name),
                Some(name),
                &track.title,
                &track.directory,
                track.tracks,
                names.len(),
            );
            out.push(Choice {
                id: entry_id(kind, code, name),
                title: format!("{label} · {name}"),
                score,
                tier: tier(kind),
            });
        }
    }
    out.sort_by_key(|choice| (choice.tier, std::cmp::Reverse(choice.score)));
    out
}

fn key(version: &str) -> String {
    format!("subtitle_pack:{version}")
}

pub fn best(
    db: &Database,
    version: &str,
    existing: Option<&AttachmentDto>,
) -> Option<AttachmentDto> {
    resolve(
        db,
        version,
        existing.map_or(5, |item| preferred_tier(db, version, item)),
        false,
    )
    .map(|(attachment, _)| attachment)
}

pub fn fallback_cues(db: &Database, version: &str) -> Option<Vec<SubtitleCueDto>> {
    resolve(db, version, 5, false).map(|(_, cues)| cues)
}

fn resolve(
    db: &Database,
    version: &str,
    below: u8,
    chinese_only: bool,
) -> Option<(AttachmentDto, Vec<SubtitleCueDto>)> {
    let saved = db
        .get_setting(&key(version))
        .ok()
        .flatten()
        .unwrap_or_default();
    if saved == "original" || (saved.is_empty() && below == 0) {
        return None;
    }
    let track = track(db, version).ok()?;
    let choices = choices(db, &track);
    let decode_choice = |c: &Choice| {
        read(db, &c.id)
            .ok()
            .filter(|cues| !chinese_only || super::subtitle_tasks::has_chinese(cues))
            .map(|cues| (c.id.clone(), c.title.clone(), cues))
    };
    let (id, title, cues) = choices
        .iter()
        .find(|c| c.id == saved)
        .and_then(decode_choice)
        .or_else(|| {
            // A disabled source or a replacement ZIP can hide the saved entry.
            // Follow the displayed automatic mode without forgetting that selection.
            if below == 0 || choices.is_empty()
                || (!enabled(db) && !db.subtitle_overlay(version, vec![]).is_empty())
            {
                return None;
            }
            choices
                .iter()
                .filter(|c| c.score > 0 && c.id != saved && c.tier < below)
                .find_map(decode_choice)
        })?;
    Some((
        AttachmentDto {
            id,
            title,
            work_id: track.work,
            version_id: Some(version.into()),
            attachment_type: "subtitle".into(),
            relative_path: None,
            absolute_path: None,
            remote_file_id: None,
            subtitle_offset_ms: 0,
            encoding: "auto".into(),
            availability: "available".into(),
        },
        cues,
    ))
}

// Automatic lookups share a normalized index. Failed requests cool down per
// URL, so an unavailable index cannot cause one request per track, and a
// missing ZIP cannot block other works or the other translation.
#[derive(Default)]
struct LookupCache {
    folder: PathBuf,
    index: Option<(SystemTime, Index)>,
    retry_after: HashMap<String, Instant>,
}

impl LookupCache {
    fn cached(&mut self, file: &Path) -> Option<&Index> {
        let meta = file.metadata().ok()?;
        let modified = meta.modified().ok()?;
        if meta.len() > (8 * MIB) as u64 || modified.elapsed().ok()? >= INDEX_TTL {
            return None;
        }
        if !self
            .index
            .as_ref()
            .is_some_and(|(stamp, _)| *stamp == modified)
        {
            let index = serde_json::from_slice(&fs::read(file).ok()?).ok()?;
            self.index = Some((modified, index));
        }
        self.index.as_ref().map(|(_, index)| index)
    }

    fn request<T>(
        &mut self,
        url: &str,
        force: bool,
        run: impl FnOnce() -> AppResult<T>,
    ) -> AppResult<T> {
        if !force && self.retry_after.contains_key(url) {
            return Err(invalid(
                "字幕源暂不可用，可点「多来源抓取」重试或导入 ZIP 字幕包",
            ));
        }
        let result = run();
        if result.is_err() {
            self.retry_after
                .insert(url.to_owned(), Instant::now() + RETRY_DELAY);
        } else {
            self.retry_after.remove(url);
        }
        result
    }

    fn legacy_urls<R: Read>(
        &mut self,
        code: &str,
        force: bool,
        get: &mut impl FnMut(&str, Option<serde_json::Value>) -> AppResult<R>,
    ) -> AppResult<BTreeMap<&'static str, String>> {
        let folder = self.folder.clone();
        let file = folder.join("index.json");
        let packages = if let Some(index) = if force { None } else { self.cached(&file) } {
            urls(index, code)
        } else {
            let url = format!("{ORIGIN}api/index.json");
            let (stamp, index) = self.request(&url, force, || {
                let mut bytes = Vec::new();
                get(&url, None)?
                    .take((8 * MIB + 1) as u64)
                    .read_to_end(&mut bytes)?;
                if bytes.len() > 8 * MIB {
                    return Err(invalid("字幕索引过大"));
                }
                let index: Index =
                    serde_json::from_slice(&bytes).map_err(|_| invalid("字幕索引格式无效"))?;
                fs::create_dir_all(&folder)?;
                let mut temp = tempfile::NamedTempFile::new_in(&folder)?;
                temp.write_all(&bytes)?;
                let stored = temp
                    .persist(&file)
                    .map_err(|_| invalid("无法保存字幕索引"))?;
                Ok((stored.metadata()?.modified()?, index))
            })?;
            let packages = urls(&index, code);
            self.index = Some((stamp, index));
            packages
        };
        Ok(packages)
    }

    fn collect<R: Read>(
        &mut self,
        db: &Database,
        code: &str,
        force: bool,
        targets: &[Track],
        current: impl Fn() -> bool,
        mut transport: impl FnMut(&str, Option<serde_json::Value>) -> AppResult<R>,
    ) -> AppResult<Report> {
        let active = || current() && (force || enabled(db));
        let mut get = |url: &str, payload| {
            if !active() {
                return Err(invalid("自动抓取字幕已关闭或音轨已切换"));
            }
            transport(url, payload)
        };
        if !active() {
            return Err(invalid("自动抓取字幕已关闭或音轨已切换"));
        }
        let folder = db.cache_dir.join("subtitle-packs");
        if self.folder != folder {
            *self = Self {
                folder,
                ..Self::default()
            };
        }
        let now = Instant::now();
        self.retry_after.retain(|_, until| *until > now);
        let mut pending: Vec<_> = targets.iter().collect();
        let mut report = Report::default();
        let mut failure = None;
        let mut legacy: Option<BTreeMap<&'static str, String>> = None;
        let mut hits: Option<Vec<catalog::Hit>> = None;
        let mut refreshed = false;
        let mut blocked = false;
        for (kind, _) in KINDS {
            if !active() {
                return Ok(Report::default());
            }
            if kind == "local" {
                continue;
            }
            pending.retain(|t| tier(kind) < t.below);
            if !targets.is_empty() && pending.is_empty() {
                break;
            }
            if !code.starts_with("RJ") && !matches!(kind, "manual" | "ai") {
                continue;
            }
            let existing = path(db, code, kind).is_file();
            let yaas = matches!(kind, "official" | "fenghua" | "arctic" | "one" | "whisper");
            let key = format!("{kind}:{code}");
            if (force || !existing)
                && !(yaas && blocked)
                && (force || !self.retry_after.contains_key(&key))
            {
                let found = (|| -> AppResult<bool> {
                    if yaas {
                        if hits.is_none() {
                            hits = Some(Vec::new());
                            hits = Some(self.request(catalog::YAAS, force, || {
                                catalog::search(code, &mut get)
                            })?);
                        }
                        let Some(item) = hits.as_ref().unwrap().iter().find(|h| h.kind == kind)
                        else {
                            return Ok(false);
                        };
                        let input = catalog::download(item, &mut get)?;
                        if !active() {
                            return Ok(false);
                        }
                        save(db, code, kind, input)?;
                    } else if matches!(kind, "manual" | "ai") {
                        if legacy.is_none() {
                            legacy = Some(BTreeMap::new());
                            legacy = Some(self.legacy_urls(code, force, &mut get)?);
                        }
                        let Some(url) = legacy.as_ref().unwrap().get(kind) else {
                            return Ok(false);
                        };
                        self.request(url, force, || {
                            let input = get(url, None)?;
                            if active() {
                                save(db, code, kind, input)?;
                            }
                            Ok(())
                        })?;
                    } else {
                        let bytes = if kind == "github" {
                            catalog::github(code, &mut get)?
                        } else {
                            catalog::lrclib(code, &mut get)?
                        };
                        let Some(bytes) = bytes else { return Ok(false) };
                        if !active() {
                            return Ok(false);
                        }
                        save(db, code, kind, bytes.as_slice())?;
                    }
                    if force {
                        db.set_setting(&manual_key(code, kind), "true")?;
                    }
                    Ok(true)
                })();
                match found {
                    Ok(true) => {
                        refreshed = true;
                        self.retry_after.remove(&key);
                    }
                    Ok(false) => {
                        if !matches!(kind, "manual" | "ai") {
                            self.retry_after.insert(key, Instant::now() + RETRY_DELAY);
                        }
                    }
                    Err(e) => {
                        if yaas && e.message.contains("403") {
                            blocked = true;
                            report.verification = true;
                            self.retry_after
                                .insert(catalog::YAAS.to_owned(), Instant::now() + RETRY_DELAY);
                        }
                        if !matches!(kind, "manual" | "ai") {
                            self.retry_after.insert(key, Instant::now() + RETRY_DELAY);
                        }
                        if failure.is_none() {
                            failure = Some(e);
                        }
                    }
                }
            }
            if !active() {
                return Ok(Report::default());
            }
            if !path(db, code, kind).is_file() || !available(db, code, kind) {
                continue;
            }
            report.count += 1;
            if !targets.is_empty() {
                if let Ok(mut zip) = archive(&path(db, code, kind)) {
                    if let Ok(names) = entries(&mut zip, code) {
                        pending.retain(|t| {
                            !names.iter().any(|n| {
                                score_subtitle_track_match(
                                    n.rsplit('/').next().unwrap_or(n),
                                    Some(n),
                                    &t.title,
                                    &t.directory,
                                    t.tracks,
                                    names.len(),
                                ) > 0
                                    && decode(&mut zip, n).is_ok_and(|cues| {
                                        !t.chinese_only || super::subtitle_tasks::has_chinese(&cues)
                                    })
                            })
                        });
                    }
                }
                if pending.is_empty() {
                    break;
                }
            }
        }
        if (report.count == 0 || (force && !refreshed)) && !report.verification {
            if let Some(e) = failure {
                return Err(e);
            }
        }
        Ok(report)
    }
}

#[derive(Default)]
pub struct Report {
    pub count: usize,
    pub verification: bool,
}

// Kept separate from the ASMR provider so requests never inherit its credentials.
fn get(url: &str, payload: Option<serde_json::Value>) -> AppResult<reqwest::blocking::Response> {
    static CLIENT: LazyLock<Result<reqwest::blocking::Client, reqwest::Error>> =
        LazyLock::new(|| {
            reqwest::blocking::Client::builder()
                .redirect(reqwest::redirect::Policy::none())
                .user_agent(concat!(
                    "ASMRplayer/",
                    env!("CARGO_PKG_VERSION"),
                    " (https://github.com/Mikuku-Kawaii/ASMRplayer)"
                ))
                .connect_timeout(Duration::from_secs(5))
                .timeout(Duration::from_secs(15))
                .build()
        });
    let client = CLIENT.as_ref().map_err(|_| invalid("无法连接字幕源"))?;
    let req = match payload {
        Some(body) => client.post(url).json(&body),
        None => client.get(url),
    };
    let response = req
        .send()
        .map_err(|_| invalid("无法连接字幕源，请重试或导入 ZIP 字幕包"))?;
    if response.status().as_u16() != 200 {
        return Err(invalid(format!(
            "字幕源返回 HTTP {}",
            response.status().as_u16()
        )));
    }
    Ok(response)
}

fn lookup(
    db: &Database,
    code: &str,
    force: bool,
    targets: &[Track],
    current: impl Fn() -> bool,
) -> AppResult<Report> {
    static CACHE: LazyLock<parking_lot::Mutex<LookupCache>> = LazyLock::new(Default::default);
    CACHE.lock().collect(db, code, force, targets, current, get)
}

pub fn fetch_work(db: &Database, work: &str, input: Option<&str>) -> AppResult<Option<Report>> {
    let known = work_code(db, work)?;
    let Some(code) = known.clone().or_else(|| input.and_then(pack_code)) else {
        return Ok(None);
    };
    let detail = db.get_work_detail(work)?;
    let tracks = detail
        .tracks
        .iter()
        .map(|t| &t.title)
        .collect::<HashSet<_>>()
        .len();
    // The site refresh is complete before this pass. Only readable, timed
    // attachments can rule out lower-priority sources for a particular track.
    let attachments: Vec<_> = detail
        .attachments
        .iter()
        .filter(|a| {
            a.attachment_type == "subtitle"
                && a.availability == "available"
                && a.absolute_path
                    .as_ref()
                    .and_then(|p| File::open(p).ok())
                    .and_then(|f| catalog::limited(f, 8 * MIB).ok())
                    .and_then(|b| parse_subtitle_bytes(&b, 0).ok())
                    .is_some_and(|c| !c.is_empty())
        })
        .collect();
    let targets: Vec<_> = detail
        .tracks
        .iter()
        .map(|t| {
            let below = attachments
                .iter()
                .filter(|a| {
                    a.version_id
                        .as_ref()
                        .is_some_and(|id| t.versions.iter().any(|v| v.id == *id))
                        || score_subtitle_track_match(
                            &a.title,
                            a.relative_path.as_deref(),
                            &t.title,
                            &t.logical_dir_path,
                            tracks,
                            attachments.len(),
                        ) > 0
                })
                .map(|a| attachment_tier(a))
                .min()
                .unwrap_or(5)
                .max(3);
            Track {
                work: work.into(),
                code: Some(code.clone()),
                title: t.title.clone(),
                directory: t.logical_dir_path.clone(),
                tracks,
                below,
                chinese_only: false,
            }
        })
        .collect();
    let result = lookup(db, &code, true, &targets, || true)?;
    if known.is_none() && result.count > 0 {
        db.set_setting(&format!("subtitle_pack_work:{work}"), &code)?;
    }
    Ok(Some(result))
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "camelCase")]
pub enum PackAction {
    Status,
    Enable { enabled: bool },
    Import { path: PathBuf },
    Select { id: String },
}

#[derive(Serialize)]
pub struct PackStatus {
    enabled: bool,
    code: Option<String>,
    selected: String,
    choices: Vec<Choice>,
    pub message: Option<String>,
}

pub fn preferences(
    db: &Database,
    version: Option<&str>,
    action: PackAction,
) -> AppResult<PackStatus> {
    if let Some(version) = version {
        return update(db, version, action);
    }
    match action {
        PackAction::Status => {}
        PackAction::Enable { enabled } => {
            db.set_setting(ONLINE, if enabled { "true" } else { "false" })?
        }
        _ => return Err(invalid("请先选择音轨")),
    }
    Ok(PackStatus {
        enabled: enabled(db),
        code: None,
        selected: String::new(),
        choices: vec![],
        message: None,
    })
}

fn update(db: &Database, version: &str, action: PackAction) -> AppResult<PackStatus> {
    let track = track(db, version)?;
    let code = || {
        track
            .code
            .as_deref()
            .ok_or_else(|| invalid("当前作品缺少 RJ、BJ 或 VJ 编号"))
    };
    let mut message = None;
    match action {
        PackAction::Status => {}
        PackAction::Enable { enabled } => {
            db.set_setting(ONLINE, if enabled { "true" } else { "false" })?
        }
        PackAction::Import { path } => {
            let code = code()?;
            let name = path
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or_default();
            if !name.to_ascii_lowercase().ends_with(".zip") || !path.is_file() {
                return Err(invalid("请选择 ZIP 字幕包"));
            }
            if pack_code(name).is_some_and(|owner| owner != code) {
                return Err(invalid("字幕包编号与当前作品不一致"));
            }
            save(db, code, "local", File::open(path)?)?;
            message = Some(format!("已导入 {code} 字幕包"));
        }
        PackAction::Select { id } => {
            if !id.is_empty() && id != "original" {
                if !choices(db, &track).iter().any(|entry| entry.id == id) {
                    return Err(invalid("字幕包与当前作品不匹配"));
                }
                read(db, &id)?;
            }
            db.set_setting(&key(version), &id)?;
        }
    }
    let choices = choices(db, &track);
    let selected = db
        .get_setting(&key(version))?
        .filter(|id| id == "original" || choices.iter().any(|c| c.id == *id))
        .unwrap_or_default();
    Ok(PackStatus {
        enabled: enabled(db),
        code: track.code,
        choices,
        selected,
        message,
    })
}

/// Keep a readable original as a fallback while looking for a Chinese version.
pub async fn fetch_for_playback(
    db: Database,
    version: String,
    existing: Option<(u8, Vec<SubtitleCueDto>)>,
    prefer_chinese: bool,
    current: impl Fn() -> bool + Send + 'static,
) -> Option<Vec<SubtitleCueDto>> {
    tokio::task::spawn_blocking(move || {
        if !current()
            || db.get_setting(&key(&version)).ok().flatten().as_deref() == Some("original")
        {
            return None;
        }
        let mut target = track(&db, &version).ok()?;
        let Some(code) = target.code.as_deref() else {
            return existing.map(|(_, cues)| cues);
        };
        target.below = existing.as_ref().map_or(5, |t| t.0);
        target.chinese_only = prefer_chinese;
        if let Some((_, cues)) = resolve(&db, &version, target.below, prefer_chinese) {
            return Some(cues);
        }
        if !enabled(&db) {
            return None;
        }
        let _ = lookup(&db, code, false, std::slice::from_ref(&target), &current);
        if !current() || !enabled(&db) {
            return None;
        }
        resolve(&db, &version, target.below, prefer_chinese)
            .map(|(_, cues)| cues)
            .or_else(|| existing.map(|(_, cues)| cues))
            .or_else(|| fallback_cues(&db, &version))
    })
    .await
    .ok()
    .flatten()
}

#[cfg(test)]
mod tests {
    use super::super::library::LibraryService;
    use super::*;
    use std::io::Cursor;
    use zip::{write::SimpleFileOptions, ZipWriter};

    fn target(title: &str) -> Track {
        Track {
            work: "test".into(),
            code: Some("RJ01001001".into()),
            title: title.into(),
            directory: String::new(),
            tracks: 2,
            below: 5,
            chinese_only: false,
        }
    }

    #[test]
    fn official_then_human_fill_tracks_before_ai_even_when_ai_title_is_exact() {
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("data"), &dir.path().join("cache"))
            .unwrap();
        let code = "RJ01001001";
        let mut all = LookupCache::default();
        let track1 = target("01 Introduction");
        let track2 = target("02 Main");
        let mut calls = Vec::new();
        let mut transport = |url: &str,
                             payload: Option<serde_json::Value>|
         -> AppResult<Cursor<Vec<u8>>> {
            calls.push(url.to_owned());
            let body = if url.ends_with("/search") {
                assert_eq!(payload.unwrap()["keywords"], code);
                serde_json::to_vec(&serde_json::json!({"code":200,"data":{"total":4,"content":[
                    {"name":"RJ010010010.zip","parent":"/guest/SP后端1[音声分区]/LRCs/DLSite 官中VTT","is_dir":false},
                    {"name":"RJ01001001.zip","parent":"/guest/SP后端1[音声分区]/LRCs/北极汉化组汉化LRC合集","is_dir":false},
                    {"name":"RJ01001001.zip","parent":"/guest/SP后端1[音声分区]/LRCs/DLSite 官中VTT/DLSite 官中VTT 8位数","is_dir":false},
                    {"name":"RJ01001001.zip","parent":"/guest/SP后端1[音声分区]/LRCs/whisper 3.7 AI汉化 LRC x5099","is_dir":false}
                ]}})).unwrap()
            } else if url.ends_with("/get") {
                let p = payload.unwrap();
                let path = p["path"].as_str().unwrap();
                assert!(path.ends_with("/RJ01001001.zip") && path.starts_with("/SP"));
                let key = if path.contains("官中") {
                    "official"
                } else if path.contains("北极") {
                    "human"
                } else {
                    panic!("AI not needed")
                };
                serde_json::to_vec(&serde_json::json!({"code":200,"data":{"size":200,"name":"RJ01001001.zip","raw_url":format!("https://alist-public-landing-p01.imoutoheaven.org/{key}")}})).unwrap()
            } else if url.ends_with("/official") {
                catalog::assemble(vec![("01.lrc".into(), b"[00:01.00]Official\n".to_vec())])?
            } else if url.ends_with("/human") {
                fixture()
            } else {
                panic!("unexpected {url}")
            };
            Ok(Cursor::new(body))
        };
        let report = all
            .collect(&db, code, true, &[track1, track2], || true, &mut transport)
            .unwrap();
        assert_eq!(report.count, 2);
        assert_eq!(calls.len(), 5);
        let ai = catalog::assemble(vec![(
            "01 Introduction.lrc".into(),
            b"[00:01.00]AI\n".to_vec(),
        )])
        .unwrap();
        save(&db, code, "ai", ai.as_slice()).unwrap();
        db.set_setting(ONLINE, "true").unwrap();
        let best = |name| {
            choices(&db, &target(name))
                .into_iter()
                .find(|c| c.score > 0)
                .unwrap()
                .id
        };
        assert!(best("01 Introduction").starts_with("pack:official:"));
        assert!(best("02 Main").starts_with("pack:arctic:"));
    }

    #[test]
    fn verification_does_not_prevent_exact_timed_album_or_download_unrelated_tracks() {
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("data"), &dir.path().join("cache"))
            .unwrap();
        let code = "RJ01001001";
        let mut cache = LookupCache::default();
        let report=cache.collect(&db,code,true,&[target("01")],||true,|url,_|{
            let body=if url.ends_with("/search") || url.starts_with(ORIGIN) {return Err(invalid("HTTP 403"))}
                else if url.contains("/v2/search?") {r#"[{"id":1,"albumName":"RJ010010010","trackName":"01","hasSyncedLyrics":true},{"id":2,"albumName":"RJ01001001","trackName":"01","hasSyncedLyrics":true},{"id":3,"albumName":"RJ01001001","trackName":"02","hasSyncedLyrics":false}]"#}
                else if url.ends_with("/get/2"){r#"{"id":2,"albumName":"RJ01001001","trackName":"01","syncedLyrics":"[00:01.00]Timed\n"}"#}
                else {panic!("unexpected {url}")};
            Ok(Cursor::new(body.as_bytes()))
        }).unwrap();
        assert!(report.verification);
        assert_eq!(report.count, 1);
        assert_eq!(
            read(&db, &entry_id("lrclib", code, "01.lrc")).unwrap()[0].text,
            "Timed"
        );
    }

    #[test]
    fn fallback_github_uses_only_the_exact_bilingual_directory() {
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("data"), &dir.path().join("cache"))
            .unwrap();
        let code = "RJ01001001";
        let mut cache = LookupCache::default();
        let report=cache.collect(&db,code,true,&[target("02")],||true,|url,_|{
            let text=if url.ends_with("/search"){r#"{"code":200,"data":{"total":0}}"#}
                else if url.starts_with(ORIGIN){r#"{"sources":[]}"#}
                else if url.contains("/v2/search?"){ "[]" }
                else if url.contains("/git/trees/"){r#"{"tree":[{"type":"blob","path":"RJ01001001/02.srt"},{"type":"blob","path":"RJ01001001/02.ja.srt"},{"type":"blob","path":"RJ01001001/../02.srt"},{"type":"blob","path":"RJ01001002/02.srt"}]}"#}
                else if url.ends_with("/RJ01001001/02.srt"){"1\n00:00:01,000 --> 00:00:02,000\nBoth\n\n"}
                else{panic!("unexpected {url}")};
            Ok(Cursor::new(text.as_bytes()))
        }).unwrap();
        assert_eq!(report.count, 1);
        assert_eq!(
            read(&db, &entry_id("github", code, "02.srt")).unwrap()[0].text,
            "Both"
        );
    }

    // Existing anonymous pack fixtures model only the legacy index.
    impl LookupCache {
        fn lookup<R: Read>(
            &mut self,
            db: &Database,
            code: &str,
            force: bool,
            active: impl Fn() -> bool,
            mut get: impl FnMut(&str) -> AppResult<R>,
        ) -> AppResult<usize> {
            self.collect(db, code, force, &[], active, |url, _| {
                let stub: &[u8] = if url.starts_with(catalog::YAAS) {
                    br#"{"code":200,"data":{"total":0}}"#
                } else if url.starts_with("https://api.github.com/") {
                    br#"{"tree":[]}"#
                } else if url.starts_with("https://lrclib.net/") {
                    b"[]"
                } else {
                    return catalog::limited(get(url)?, 16 * MIB).map(Cursor::new);
                };
                Ok(Cursor::new(stub.to_vec()))
            })
            .map(|r| r.count)
        }
    }

    #[test]
    fn code_and_index_follow_the_package_layout() {
        let data: Index = serde_json::from_str(
            r#"{"sources":[
            {"key":"manual","dir":"/subs/manual/","ids":["rj12345"]},
            {"key":"ai","dir":"packages/","ids":["RJ012345"]},
            {"key":"ai","dir":"https://other.invalid/","ids":["RJ012345"]},
            {"key":"ai","dir":"../","ids":["RJ012345"]}
        ]}"#,
        )
        .unwrap();
        assert_eq!(pack_code("rj12345_人工.zip").unwrap(), "RJ012345");
        assert_eq!(pack_code("VJ01023456").unwrap(), "VJ01023456");
        assert_eq!(pack_code("RJ1234567890"), None);
        let found = urls(&data, "RJ012345");
        assert_eq!(found["manual"], format!("{ORIGIN}subs/manual/RJ012345.zip"));
        assert_eq!(found["ai"], format!("{ORIGIN}packages/RJ012345.zip"));
        assert!(urls(&data, "BJ012345").is_empty());
    }

    fn fixture() -> Vec<u8> {
        let mut zip = ZipWriter::new(Cursor::new(Vec::new()));
        for name in [
            "../bad.lrc",
            "RJ999999/01.lrc",
            "readme.txt",
            "01.lrc",
            "02.lrc",
        ] {
            zip.start_file(name, SimpleFileOptions::default()).unwrap();
            write!(zip, "[00:01.00]测试{name}\n[00:04.00]结束\n").unwrap();
        }
        zip.finish().unwrap().into_inner()
    }

    #[test]
    fn index_failure_backs_off_and_explicit_refresh_recovers_without_losing_the_last_pack() {
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        db.set_setting(ONLINE, "true").unwrap();
        let mut cache = LookupCache::default();
        let code = "RJ012345";
        let index = br#"{"sources":[{"key":"manual","dir":"human/","ids":["rj12345"]}]}"#;
        let mut requests = Vec::new();
        let first = cache.lookup(
            &db,
            code,
            false,
            || true,
            |url| {
                requests.push(url.to_owned());
                Err::<&[u8], _>(invalid("HTTP 403"))
            },
        );
        assert!(first.is_err());
        let never = |_: &str| -> AppResult<&[u8]> { panic!("unexpected request") };
        assert!(cache
            .lookup(&db, "RJ012346", false, || true, never)
            .is_err());
        let bytes = fixture();
        let result = cache.lookup(
            &db,
            code,
            true,
            || true,
            |url| {
                requests.push(url.to_owned());
                Ok(if url.ends_with(".json") {
                    index.as_slice()
                } else {
                    bytes.as_slice()
                })
            },
        );
        assert_eq!(result.unwrap(), 1);
        assert_eq!(requests.len(), 3);
        assert_eq!(requests[2], format!("{ORIGIN}human/RJ012345.zip"));
        assert_eq!(cache.lookup(&db, code, false, || true, never).unwrap(), 1);
        assert_eq!(
            cache
                .lookup(&db, "RJ012346", false, || true, never)
                .unwrap(),
            0
        );
        let broken = cache.lookup(
            &db,
            code,
            true,
            || true,
            |url| {
                Ok(if url.ends_with(".json") {
                    index.as_slice()
                } else {
                    b"broken".as_slice()
                })
            },
        );
        assert!(broken.is_err());
        assert_eq!(fs::read(path(&db, code, "manual")).unwrap(), bytes);
        assert_eq!(
            read(&db, &entry_id("manual", code, "01.lrc")).unwrap()[0].text,
            "测试01.lrc"
        );
    }

    #[test]
    fn global_preference_and_manual_fetch_are_independent() {
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        assert!(!preferences(&db, None, PackAction::Status).unwrap().enabled);
        assert!(
            preferences(&db, None, PackAction::Enable { enabled: true })
                .unwrap()
                .enabled
        );
        assert!(automatic_for(&db, "v"));
        db.set_setting(&key("v"), "original").unwrap();
        assert!(!automatic_for(&db, "v"));
        assert!(
            !preferences(&db, None, PackAction::Enable { enabled: false })
                .unwrap()
                .enabled
        );
        let mut cache = LookupCache::default();
        let never = |_: &str| -> AppResult<&[u8]> { panic!("disabled lookup sent request") };
        let code = "RJ012345";
        assert!(cache.lookup(&db, code, false, || true, never).is_err());
        let index = br#"{"sources":[{"key":"manual","dir":"human/","ids":["RJ12345"]}]}"#;
        let bytes = fixture();
        let fetched = cache
            .lookup(
                &db,
                code,
                true,
                || true,
                |url| {
                    Ok(if url.ends_with(".json") {
                        index.as_slice()
                    } else {
                        bytes.as_slice()
                    })
                },
            )
            .unwrap();
        assert_eq!(fetched, 1);
        assert!(!enabled(&db));
        assert!(available(&db, code, "manual"));
        assert!(!available(&db, code, "ai"));
        assert!(!available(&db, "RJ012346", "manual"));
        assert!(!read(&db, &entry_id("manual", code, "01.lrc"))
            .unwrap()
            .is_empty());
    }

    #[test]
    fn switched_track_stops_before_sending_a_work_number() {
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        db.set_setting(ONLINE, "true").unwrap();
        let current = std::cell::Cell::new(true);
        let result = LookupCache::default().lookup(
            &db,
            "RJ012345",
            false,
            || current.get(),
            |url| {
                assert_eq!(url, format!("{ORIGIN}api/index.json"));
                current.set(false);
                Ok(
                    br#"{"sources":[{"key":"manual","dir":"human/","ids":["RJ012345"]}]}"#
                        .as_slice(),
                )
            },
        );
        assert_eq!(result.unwrap(), 0);
    }

    #[test]
    fn opt_in_fallback_selection_and_import_leave_originals_intact() {
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let lib = LibraryService::new(db.clone());
        let root = dir.path().join("RJ012345 测试");
        fs::create_dir(&root).unwrap();
        let audio = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../tests/fixtures/audio/stereo_lr_check.mp3");
        fs::copy(audio, root.join("01.mp3")).unwrap();
        lib.scan_and_import(&root.to_string_lossy(), "single_work", None)
            .unwrap();
        let detail = db
            .get_work_detail(&db.list_works("all", None).unwrap()[0].id)
            .unwrap();
        let version = &detail.tracks[0].versions[0].id;
        let active = || {
            lib.find_best_subtitle_for_version(version)
                .unwrap()
                .map(|att| lib.load_subtitle_cues(&att.id).unwrap()[0].text.clone())
        };
        let bytes = fixture();
        save(&db, "RJ012345", "manual", bytes.as_slice()).unwrap();
        assert_eq!(active(), None);
        let status = update(&db, version, PackAction::Enable { enabled: true }).unwrap();
        assert_eq!(status.choices.len(), 2);
        assert_eq!(active().unwrap(), "测试01.lrc");
        let other = status
            .choices
            .iter()
            .find(|c| c.title.ends_with("02.lrc"))
            .unwrap()
            .id
            .clone();
        update(&db, version, PackAction::Select { id: other.clone() }).unwrap();
        save(&db, "RJ012345", "local", bytes.as_slice()).unwrap();
        let local_only = update(&db, version, PackAction::Enable { enabled: false }).unwrap();
        assert_eq!(local_only.selected, "");
        assert_eq!(active().unwrap(), "测试01.lrc");
        let restored = update(&db, version, PackAction::Enable { enabled: true }).unwrap();
        assert_eq!(restored.selected, other);
        assert_eq!(active().unwrap(), "测试02.lrc");
        update(&db, version, PackAction::Select { id: String::new() }).unwrap();
        fs::write(root.join("01.lrc"), "[00:01.00]已有字幕\n[00:04.00]结束\n").unwrap();
        assert_eq!(active().unwrap(), "已有字幕");
        let id = status
            .choices
            .iter()
            .find(|c| c.title.ends_with("02.lrc"))
            .unwrap()
            .id
            .clone();
        update(&db, version, PackAction::Select { id }).unwrap();
        assert_eq!(active().unwrap(), "测试02.lrc");
        update(&db, version, PackAction::Enable { enabled: false }).unwrap();
        assert_eq!(active().unwrap(), "已有字幕");
        let path = dir.path().join("RJ012345_测试.zip");
        fs::write(&path, bytes).unwrap();
        let local = update(&db, version, PackAction::Import { path }).unwrap();
        assert_eq!(local.choices.len(), 2);
        assert!(save(&db, "RJ012345", "local", b"broken".as_slice()).is_err());
        update(
            &db,
            version,
            PackAction::Select {
                id: local.choices[0].id.clone(),
            },
        )
        .unwrap();
        assert_eq!(active().unwrap(), "测试01.lrc");
        update(
            &db,
            version,
            PackAction::Select {
                id: "original".into(),
            },
        )
        .unwrap();
        assert_eq!(active().unwrap(), "已有字幕");
        assert!(!dir.path().join("bad.lrc").exists());
    }
}
