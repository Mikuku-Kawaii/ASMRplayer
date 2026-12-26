//! Build one ordinary playback queue. No source resolution or audio IO here.
use super::file_preferences::{self, Continuation, Effects, FilePreferences, Format};
use crate::db::Database;
use crate::domain::{AppError, AppResult, ErrorCode, WorkDetailDto};
use regex::Regex;
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashMap, HashSet},
    sync::LazyLock,
};

#[derive(Default, Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct WorkOrder {
    pub mode: Option<Continuation>,
    pub order: Vec<String>,
    pub included: Vec<String>,
    pub excluded: Vec<String>,
}

#[derive(Clone, Debug)]
struct Clip {
    id: String,
    title: String,
    duration: Option<i64>,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Folder {
    key: String,
    path: String,
    format: String,
    count: usize,
    auto_count: usize,
    automatic: bool,
    reason: &'static str,
    #[serde(skip)]
    clips: Vec<Clip>,
    #[serde(skip)]
    logical: Vec<String>,
    #[serde(skip)]
    effect: Effects,
    #[serde(skip)]
    dry: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Preview {
    pub settings: WorkOrder,
    pub default_mode: Continuation,
    pub folders: Vec<Folder>,
}

fn fold(s: &str) -> String {
    let mut out = String::new();
    for c in s.chars() {
        match c {
            '！'..='～' => out.push(char::from_u32(c as u32 - 0xfee0).unwrap()),
            '①'..='⑳' => out.push_str(&(c as u32 - 0x245f).to_string()),
            'Ⅰ'..='Ⅻ' => out.push_str(&(c as u32 - 0x215f).to_string()),
            'ⅰ'..='ⅻ' => out.push_str(&(c as u32 - 0x216f).to_string()),
            _ => out.push(c),
        }
    }
    out.to_lowercase()
}

static ORDINAL: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
    r"^[^\p{L}\d]*(?:(?:track|chapter|part|disc|disk|cd|day|vol|scene|episode|ep|tr|第)[\s._#-]*)?([0-9]{1,5}|[零〇一二两兩三四五六七八九十百]{1,6}|[ivx]{1,5})(.*)$"
).unwrap()
});
static UNIT: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"^\s*(?:k?hz|bit|kbps|mbps|ch\b|分|秒|年|月|歳|岁|時間|小时|min|hour|d\b|d音|dサウンド)",
    )
    .unwrap()
});

fn ordinal(name: &str) -> Option<u32> {
    let text = fold(name);
    let parts = ORDINAL.captures(&text)?;
    let num = &parts[1];
    let tail = &parts[2];
    if UNIT.is_match(tail) {
        return None;
    }
    if let Ok(n) = num.parse::<u32>() {
        return (!(1900..=2099).contains(&n) && !tail.starts_with(|c: char| c.is_ascii_digit()))
            .then_some(n);
    }
    if num.is_ascii() {
        if tail.starts_with(|c: char| c.is_ascii_alphabetic()) {
            return None;
        }
        return [
            "i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x", "xi", "xii", "xiii",
            "xiv", "xv", "xvi", "xvii", "xviii", "xix", "xx",
        ]
        .iter()
        .position(|s| *s == num)
        .map(|v| (v + 1) as u32);
    }
    if !text.contains('第')
        && tail.starts_with(char::is_alphabetic)
        && !tail.starts_with([
            '章', '話', '话', '部', '卷', '回', '夜', '日', '幕', '集', '編', '篇',
        ])
    {
        return None;
    }
    let (mut value, mut digit) = (0, 0);
    for c in num.chars() {
        if matches!(c, '十' | '百') {
            value += digit.max(1) * if c == '十' { 10 } else { 100 };
            digit = 0;
        } else {
            digit = digit * 10
                + match c {
                    '一' => 1,
                    '二' | '两' | '兩' => 2,
                    '三' => 3,
                    '四' => 4,
                    '五' => 5,
                    '六' => 6,
                    '七' => 7,
                    '八' => 8,
                    '九' => 9,
                    _ => 0,
                };
        }
    }
    Some(value + digit)
}

fn contains(s: &str, words: &[&str]) -> bool {
    words.iter().any(|w| s.contains(w))
}

fn category(s: &str) -> &'static str {
    if contains(
        s,
        &[
            "试听",
            "試聽",
            "試聴",
            "体験版",
            "體驗版",
            "サンプル",
            "预告",
            "預告",
            "予告",
            "trailer",
            "preview",
            "sample",
            "过往作品",
            "過往作品",
        ],
    ) {
        "试听"
    } else if contains(
        s,
        &[
            "自由谈话",
            "自由談話",
            "フリートーク",
            "freetalk",
            "free talk",
            "free_talk",
            "杂谈",
            "雜談",
            "ng集",
            "ng片段",
            "額外循環音效",
            "额外循环音效",
        ],
    ) {
        "花絮"
    } else if contains(s, &["特典", "おまけ", "bonus", "extra", "ボーナス"]) {
        "特典"
    } else {
        ""
    }
}

fn phase(name: &str) -> i32 {
    let s = fold(name);
    match category(&s) {
        "试听" => 7,
        "花絮" => 6,
        "特典" => 5,
        _ if contains(
            &s,
            &[
                "序章",
                "序幕",
                "开场",
                "開場",
                "プロローグ",
                "prologue",
                "opening",
            ],
        ) =>
        {
            -1
        }
        _ if contains(
            &s,
            &[
                "后日谈",
                "後日談",
                "after story",
                "afterstory",
                "アフターストーリー",
            ],
        ) =>
        {
            4
        }
        _ if contains(&s, &["终章", "終章", "エピローグ", "epilogue", "ending"]) => 3,
        _ if contains(&s, &["後編", "后篇", "下篇", "後半", "后半"]) => 2,
        _ if contains(
            &s,
            &[
                "前編", "前篇", "上篇", "前半", "本編", "本篇", "正片", "正篇",
            ],
        ) =>
        {
            0
        }
        _ => 1,
    }
}

// Sort numbered slots within each phase. Interludes without numbers retain
// their original positions (provider order or the library's natural order).
fn sequence<T>(items: &mut [T], name: impl Fn(&T) -> &str) {
    items.sort_by_cached_key(|item| phase(name(item)));
    for run in items.chunk_by_mut(|a, b| phase(name(a)) == phase(name(b))) {
        let mut slots = Vec::new();
        let mut numbered = Vec::new();
        for (i, item) in run.iter().enumerate() {
            if let Some(n) = ordinal(name(item)) {
                slots.push(i);
                numbered.push((n, i));
            }
        }
        numbered.sort_unstable();
        let mut at: Vec<_> = (0..run.len()).collect();
        let mut index = at.clone();
        for (slot, (_, original)) in slots.into_iter().zip(numbered) {
            let from = index[original];
            run.swap(slot, from);
            index[at[slot]] = from;
            index[original] = slot;
            at.swap(slot, from);
        }
    }
}

static EDITION: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
    r"(?:se|効果音|效果音|音效)[\s_.-]*(?:なし|無し|ナシ|無|あり|有り|アリ|有)|[无無有含带帶]\s*(?:se\s*(?:音效|效果音)?|効果音|效果音|音效)|(?:without|no|with)[\s_.-]*se\b|なし版|無し版|あり版|有り版"
).unwrap()
});
static DRY: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"[无無](?:背景音[乐樂]|bgm)|bgm\s*(?:なし|無し|ナシ|無)|no[ _-]*bgm|差分版")
        .unwrap()
});
static CODEC: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(^|[^a-z])(?:wav|wave|flac|mp3|m4a|opus|aac|ogg|alac|aiff)(?:版|形式)?($|[^a-z])")
        .unwrap()
});

fn classify(path: &str) -> (Vec<String>, Effects, bool) {
    let mut logical = Vec::new();
    let mut effect = Effects::Any;
    let mut dry = false;
    for part in path.split(['/', '\\']).filter(|s| !s.is_empty()) {
        let s = fold(part);
        if let Some(marker) = EDITION.find(&s) {
            effect = if contains(
                marker.as_str(),
                &["なし", "無し", "ナシ", "無", "无", "without", "no"],
            ) {
                Effects::Without
            } else {
                Effects::With
            };
        }
        dry |= DRY.is_match(&s);
        let base = EDITION.replace_all(&s, " ");
        let base = DRY.replace_all(&base, " ");
        let base = CODEC.replace_all(&base, "$1 $2");
        if base == s {
            logical.push(s);
            continue;
        }
        let mut stem: String = base.chars().filter(|c| c.is_alphanumeric()).collect();
        if stem.ends_with('版') {
            stem.pop();
        }
        let text = stem.trim_start_matches(|c: char| c.is_ascii_digit());
        if matches!(
            text,
            "" | "正片" | "本編" | "本篇" | "音频" | "音声" | "形式"
        ) {
            continue;
        }
        logical.push(stem);
    }
    (logical, effect, dry)
}

fn stem(title: &str) -> String {
    let text = fold(title);
    let clean = EDITION.replace_all(&text, "");
    let clean = CODEC.replace_all(&clean, "$1$2");
    clean.chars().filter(|c| c.is_alphanumeric()).collect()
}

// A path match alone is insufficient: "01" can start every chapter.
// Different recordings in an otherwise parallel folder must survive.
fn same_duration(a: Option<i64>, b: Option<i64>) -> bool {
    !matches!((a,b), (Some(l), Some(r)) if l>0 && r>0 && l.abs_diff(r)> 2500u64.max(l.max(r) as u64 / 20))
}

fn branches(mut groups: Vec<Folder>, depth: usize, physical: bool, out: &mut Vec<Folder>) {
    if groups.len() < 2 || depth >= 128 {
        out.append(&mut groups);
        return;
    }
    let mut levels = Vec::<(String, Vec<Folder>)>::new();
    let mut positions = HashMap::new();
    for group in groups {
        let part = if physical {
            group
                .path
                .split(['/', '\\'])
                .filter(|s| !s.is_empty())
                .nth(depth)
        } else {
            group.logical.get(depth).map(String::as_str)
        };
        let Some(part) = part else {
            out.push(group);
            continue;
        };
        let index = *positions.entry(part.to_owned()).or_insert_with(|| {
            levels.push((part.to_owned(), vec![]));
            levels.len() - 1
        });
        levels[index].1.push(group);
    }
    sequence(&mut levels, |(name, _)| name);
    for (_, children) in levels {
        branches(children, depth + 1, physical, out);
    }
}

type Pair = (String, Option<String>);
#[derive(Default)]
pub struct Start<'a> {
    pub path: Option<&'a str>,
    pub version: Option<&'a str>,
}

fn folders(detail: &WorkDetailDto) -> Vec<Folder> {
    let mut folders = Vec::<Folder>::new();
    let mut positions = HashMap::new();
    let mut seen = HashSet::new();
    for track in &detail.tracks {
        for v in &track.versions {
            if v.association_state != "confirmed" || !seen.insert(&v.id) {
                continue;
            }
            let Some(src) = v.sources.iter().find(|s| s.availability == "available") else {
                continue;
            };
            let format = src.format.trim_start_matches('.').to_lowercase();
            let path = &track.logical_dir_path;
            let key = format!("{format}:{path}");
            let index = *positions.entry(key.clone()).or_insert_with(|| {
                let (logical, effect, dry) = classify(path);
                folders.push(Folder {
                    key,
                    path: path.clone(),
                    format,
                    clips: vec![],
                    count: 0,
                    auto_count: 0,
                    automatic: false,
                    reason: "",
                    logical,
                    effect,
                    dry,
                });
                folders.len() - 1
            });
            folders[index].clips.push(Clip {
                id: v.id.clone(),
                title: track.title.clone(),
                duration: v.duration_ms,
            });
        }
    }
    folders
}

fn plan(
    mut groups: Vec<Folder>,
    prefs: &FilePreferences,
    settings: &WorkOrder,
    start: Start,
) -> (Vec<Folder>, Vec<Pair>) {
    let mode = settings.mode.unwrap_or(prefs.continuation);
    let preferred = mode != Continuation::All;
    let requested = groups
        .iter()
        .find(|g| g.clips.iter().any(|c| Some(c.id.as_str()) == start.version))
        .or_else(|| groups.iter().find(|g| Some(g.path.as_str()) == start.path));
    let anchor = requested.map(|g| g.key.clone());
    let effect = requested
        .map(|g| g.effect)
        .filter(|e| *e != Effects::Any)
        .unwrap_or(prefs.effects);
    let dry = requested.is_some_and(|g| g.dry);
    let format = requested.map(|g| g.format.clone()).unwrap_or_else(|| {
        match prefs.format {
            Format::Mp3 => "mp3",
            Format::Wav => "wav",
            Format::Any => "",
        }
        .to_owned()
    });
    let common = groups
        .first()
        .map(|g| {
            g.logical
                .iter()
                .enumerate()
                .take_while(|(i, p)| groups.iter().all(|f| f.logical.get(*i) == Some(*p)))
                .count()
        })
        .unwrap_or(0);
    let mut claimed =
        HashMap::<(Vec<String>, String), Vec<(String, Effects, bool, Option<i64>)>>::new();
    let mut selected = HashMap::new();
    let mut by_score: Vec<_> = (0..groups.len()).collect();
    by_score.sort_by_key(|&i| {
        let g = &groups[i];
        let se = if effect == Effects::Any || g.effect == effect {
            0
        } else if g.effect == Effects::Any {
            1
        } else {
            2
        };
        (
            Some(&g.key) != anchor.as_ref(),
            se,
            g.dry != dry,
            g.format != format,
        )
    });
    let mut has_main = false;
    for i in by_score {
        let g = &mut groups[i];
        sequence(&mut g.clips, |c| &c.title);
        g.count = g.clips.len();
        let label = category(&g.logical[common..].join("/"));
        let mut clips = g.clips.clone();
        if preferred {
            if !label.is_empty() && !(label == "特典" && prefs.include_bonus) {
                g.reason = label;
                clips.clear();
            } else {
                clips.retain(|clip| {
                    let name = stem(&clip.title);
                    if name.is_empty() {
                        return true;
                    }
                    let earlier = claimed.entry((g.logical.clone(), name)).or_default();
                    let duplicate = earlier.iter().any(|(fmt, fx, bgm, duration)| {
                        (fmt != &g.format || *fx != g.effect || *bgm != g.dry)
                            && same_duration(*duration, clip.duration)
                    });
                    if !duplicate {
                        earlier.push((g.format.clone(), g.effect, g.dry, clip.duration));
                    }
                    !duplicate
                });
                if clips.is_empty() {
                    g.reason = "其他版本";
                } else {
                    if clips.len() != g.count {
                        g.reason = "仅补缺失音轨";
                    }
                }
            }
        }
        g.automatic = !clips.is_empty();
        g.auto_count = clips.len();
        has_main |= g.automatic;
        selected.insert(g.key.clone(), clips);
    }
    let mut sorted = Vec::new();
    branches(groups, 0, !preferred, &mut sorted);
    if !has_main && !sorted.is_empty() {
        let first = &mut sorted[0];
        first.automatic = true;
        first.auto_count = first.count;
        first.reason = "";
        selected.insert(first.key.clone(), first.clips.clone());
    }
    let ranks: HashMap<_, _> = settings
        .order
        .iter()
        .enumerate()
        .map(|(i, k)| (k, i))
        .collect();
    sorted.sort_by_key(|g| ranks.get(&g.key).copied().unwrap_or(usize::MAX));
    let mut pairs = Vec::new();
    for g in &sorted {
        let forced = anchor.as_ref() == Some(&g.key);
        if !forced && settings.excluded.contains(&g.key) {
            continue;
        }
        let clips = if forced || settings.included.contains(&g.key) {
            &g.clips
        } else {
            &selected[&g.key]
        };
        pairs.extend(clips.iter().map(|c| (c.id.clone(), None)));
    }
    (sorted, pairs)
}

fn key(id: &str) -> String {
    format!("folder_order_v1:{id}")
}

fn read(db: &Database, id: &str) -> AppResult<WorkOrder> {
    db.get_setting(&key(id))?
        .map(|raw| {
            serde_json::from_str(&raw)
                .map_err(|_| AppError::new(ErrorCode::InvalidInput, "无法读取作品播放顺序"))
        })
        .unwrap_or_else(|| Ok(WorkOrder::default()))
}

pub fn preview(
    db: &Database,
    id: &str,
    edits: Option<WorkOrder>,
    save: bool,
) -> AppResult<Preview> {
    let prefs = file_preferences::read(db)?;
    let mut settings = match edits {
        Some(value) => value,
        None => read(db, id)?,
    };
    let groups = folders(&db.get_work_detail(id)?);
    let keys: HashSet<_> = groups.iter().map(|g| g.key.clone()).collect();
    for list in [
        &mut settings.order,
        &mut settings.included,
        &mut settings.excluded,
    ] {
        let mut seen = HashSet::new();
        list.retain(|k| keys.contains(k) && seen.insert(k.clone()));
    }
    settings.included.retain(|k| !settings.excluded.contains(k));
    let (folders, pairs) = plan(groups, &prefs, &settings, Start::default());
    if save {
        if pairs.is_empty() && settings.mode.unwrap_or(prefs.continuation) != Continuation::Off {
            return Err(AppError::new(
                ErrorCode::InvalidInput,
                "请至少保留一个可播放目录",
            ));
        }
        db.set_setting(
            &key(id),
            &serde_json::to_string(&settings)
                .map_err(|_| AppError::new(ErrorCode::InternalError, "无法保存作品播放顺序"))?,
        )?;
    }
    Ok(Preview {
        settings,
        default_mode: prefs.continuation,
        folders,
    })
}

/// None keeps the original single-folder behavior. Only the stable version
/// IDs enter the player, so the existing prefetch, DSP and retry rules apply.
pub fn continuous(
    db: &Database,
    detail: &WorkDetailDto,
    start: Start,
) -> AppResult<Option<Vec<Pair>>> {
    let prefs = file_preferences::read(db)?;
    let settings = read(db, &detail.id)?;
    if settings.mode.unwrap_or(prefs.continuation) == Continuation::Off {
        return Ok(None);
    }
    Ok(Some(plan(folders(detail), &prefs, &settings, start).1))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn group(path: &str, format: &str, titles: &[&str]) -> Folder {
        let (logical, effect, dry) = classify(path);
        Folder {
            key: format!("{format}:{path}"),
            path: path.into(),
            format: format.into(),
            count: 0,
            auto_count: 0,
            automatic: false,
            reason: "",
            clips: titles
                .iter()
                .enumerate()
                .map(|(i, title)| Clip {
                    id: format!("{path}/{format}/{i}"),
                    title: title.to_string(),
                    duration: None,
                })
                .collect(),
            logical,
            effect,
            dry,
        }
    }

    #[test]
    fn shared_folder_sequences() {
        type Case = (String, Vec<(String, String, usize)>, String, String, String);
        let cases: Vec<Case> = serde_json::from_str(include_str!("work_order_cases.json")).unwrap();
        for (name, rows, format, preferred, all) in cases {
            let groups: Vec<_> = rows
                .iter()
                .map(|(path, fmt, n)| {
                    let titles: Vec<_> = (0..*n).map(|i| format!("{i}.{fmt}")).collect();
                    group(
                        path,
                        fmt,
                        &titles.iter().map(|s| s.as_str()).collect::<Vec<_>>(),
                    )
                })
                .collect();
            for (mode, expected) in [
                (Continuation::All, all),
                (Continuation::Preferred, preferred),
            ] {
                let prefs = FilePreferences {
                    continuation: mode,
                    format: if format == "wav" {
                        Format::Wav
                    } else {
                        Format::Any
                    },
                    effects: Effects::With,
                    ..Default::default()
                };
                let (_, actual) = plan(
                    groups.clone(),
                    &prefs,
                    &WorkOrder::default(),
                    Start::default(),
                );
                let wanted: Vec<_> = expected
                    .split(',')
                    .flat_map(|i| {
                        groups[i.parse::<usize>().unwrap()]
                            .clips
                            .iter()
                            .map(|c| (c.id.clone(), None))
                    })
                    .collect();
                assert_eq!(actual, wanted, "{name} {mode:?}");
            }
        }
    }

    #[test]
    fn saved_order_survives_reopening_and_rejects_an_empty_queue() {
        let tmp = tempfile::tempdir().unwrap();
        let open =
            || Database::open_and_migrate(&tmp.path().join("d"), &tmp.path().join("c")).unwrap();
        let db = open();
        db.with_conn(|c| {
            c.execute_batch("INSERT INTO works(id,title,created_at,updated_at) VALUES('w','story','now','now');
            INSERT INTO tracks(id,work_id,title,logical_dir_path,sort_key,created_at)
            VALUES('a','w','1','本篇','1','now'),('b','w','2','本篇/录音','2','now'),('c','w','3','特典','3','now');
            INSERT INTO track_versions(id,track_id,created_at)
            VALUES('v1','a','now'),('v2','b','now'),('v3','c','now');
            INSERT INTO media_sources(id,version_id,source_kind,absolute_path,format,availability,created_at,updated_at)
            VALUES('s1','v1','local_imported','one.wav','wav','available','now','now'),
            ('s2','v2','local_imported','two.wav','wav','available','now','now'),
            ('s3','v3','local_imported','three.wav','wav','available','now','now');")?;
            Ok(())
        }).unwrap();
        let saved = WorkOrder {
            mode: Some(Continuation::Preferred),
            order: vec!["wav:特典".into(), "missing".into(), "wav:特典".into()],
            included: vec!["wav:特典".into()],
            excluded: vec!["wav:本篇/录音".into()],
        };
        preview(&db, "w", Some(saved), true).unwrap();
        drop(db);
        let db = open();
        let restored = preview(&db, "w", None, false).unwrap();
        assert_eq!(restored.settings.order, ["wav:特典"]);
        assert_eq!(restored.default_mode, Continuation::Off);
        let detail = db.get_work_detail("w").unwrap();
        let ids = || {
            continuous(&db, &detail, Start::default())
                .unwrap()
                .unwrap()
                .into_iter()
                .map(|(id, _)| id)
                .collect::<Vec<_>>()
        };
        assert_eq!(ids(), ["v3", "v1"]);
        let empty = WorkOrder {
            mode: Some(Continuation::All),
            excluded: restored.folders.into_iter().map(|g| g.key).collect(),
            ..Default::default()
        };
        assert!(preview(&db, "w", Some(empty), true).is_err());
        assert_eq!(ids(), ["v3", "v1"]);
        preview(
            &db,
            "w",
            Some(WorkOrder {
                mode: Some(Continuation::All),
                ..Default::default()
            }),
            true,
        )
        .unwrap();
        assert_eq!(ids(), ["v1", "v2", "v3"]);
        preview(&db, "w", Some(WorkOrder::default()), true).unwrap();
        assert!(continuous(&db, &detail, Start::default())
            .unwrap()
            .is_none());
    }

    #[test]
    fn partial_mirrors_manual_choices_anchor_and_bonus() {
        let groups = vec![
            group("wav", "wav", &["10.wav", "幕間.wav", "02.wav"]),
            group("mp3", "mp3", &["10.mp3", "03.mp3", "02.mp3"]),
            group("特典", "wav", &["a"]),
            group("试听", "wav", &["b"]),
        ];
        let prefs = FilePreferences {
            continuation: Continuation::Preferred,
            format: Format::Wav,
            ..Default::default()
        };
        let ids = |order: &WorkOrder, start: Start| {
            plan(groups.clone(), &prefs, order, start)
                .1
                .into_iter()
                .map(|p| p.0)
                .collect::<Vec<_>>()
        };
        assert_eq!(
            ids(&WorkOrder::default(), Start::default()),
            ["wav/wav/2", "wav/wav/1", "wav/wav/0", "mp3/mp3/1"]
        );
        let custom = WorkOrder {
            included: vec!["wav:特典".into()],
            excluded: vec!["mp3:mp3".into()],
            order: vec!["wav:特典".into()],
            ..Default::default()
        };
        assert_eq!(
            ids(&custom, Start::default()),
            ["特典/wav/0", "wav/wav/2", "wav/wav/1", "wav/wav/0"]
        );
        assert!(ids(
            &custom,
            Start {
                path: Some("mp3"),
                version: None
            }
        )
        .contains(&"mp3/mp3/0".to_string()));
        let prefs = FilePreferences {
            include_bonus: true,
            ..prefs
        };
        let pairs = plan(groups, &prefs, &WorkOrder::default(), Start::default()).1;
        assert_eq!(pairs.last().unwrap().0, "特典/wav/0");
    }
}
