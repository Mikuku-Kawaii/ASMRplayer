use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap, HashSet};

#[derive(Clone, Default, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Pick {
    pub key: String,
    pub title: String,
    pub tags: Vec<String>,
    pub voices: Vec<String>,
    pub circle: String,
    pub cover: Option<String>,
    pub score: Option<f64>,
    pub work_id: Option<String>,
    pub source_id: Option<String>,
    pub adult: bool,
    pub why: String,
    pub favorite: bool,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Feedback {
    pub item: Pick,
    pub day: i64,
    pub kind: String,
    pub value: String,
    pub index: usize,
    pub replacement: Option<String>,
    pub offline: bool,
    pub scope: String,
}
impl Feedback {
    pub fn valid(&self) -> bool {
        match self.kind.as_str() {
            "work" | "heard" => self.value.is_empty(),
            "tag" => self.item.tags.contains(&self.value),
            "voice" => self.item.voices.contains(&self.value),
            "circle" => !self.value.is_empty() && self.value == self.item.circle,
            _ => false,
        }
    }
    fn penalty(&self, p: &Pick, today: i64) -> f64 {
        let amount = match self.kind.as_str() {
            "tag" if p.tags.contains(&self.value) => 20.,
            "voice" if p.voices.contains(&self.value) => 20.,
            "circle" if p.circle == self.value => 20.,
            "work" if !self.item.tags.is_empty() => {
                3. * self.item.tags.iter().filter(|t| p.tags.contains(t)).count() as f64
                    / self.item.tags.len() as f64
            }
            _ => 0.,
        };
        amount * decay(today - self.day)
    }
}
pub fn tags(names: Vec<String>) -> Vec<String> {
    let mut result = Vec::new();
    for name in names {
        let tag = match name.trim().to_lowercase().as_str() {
            "" | "成人向" | "全年龄" | "r18" | "r-18" | "nsfw" | "sfw" => continue,
            "耳かき" | "耳掻き" | "掏耳朵" => "掏耳".into(),
            "囁き" | "ささやき" | "耳語" => "耳语".into(),
            "睡眠導入" => "睡眠".into(),
            "雨音" => "雨声".into(),
            "asmr" => "ASMR".into(),
            _ => name.trim().to_owned(),
        };
        if !result.contains(&tag) {
            result.push(tag)
        }
    }
    result
}
// Match only a standalone bonus label. A full title advertising bundled extras is valid.
static BONUS: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
    regex::Regex::new(r"(?i)^[\s【「(\[（]*(?:(?:期間|初回|数量|早期|予約|購入者?|店舗|首发|限时|先着|限定|限量|购入|追加|同梱|DLsite|附赠|特別)\s*)*(?:特典(?:音声|音频|音訊|ボイス|トラック|データ|ファイル|セット|版)?|おまけ(?:音声|ボイス|トラック)?|bonus(?:[ _-]*(?:track|audio|voice))?)[\s】」)\]）0-9０-９._-]*$").unwrap()
});

fn usable(p: &Pick) -> bool {
    // Local imports can be playable without online catalogue metadata.
    (p.source_id.is_none() || (!p.title.trim().is_empty() && !p.tags.is_empty()))
        && !BONUS.is_match(&p.title)
}

fn generic(tag: &str) -> bool {
    matches!(
        tag,
        "ASMR" | "双耳录音" | "バイノーラル" | "双声道立体声/人头麦"
    )
}

type Evidence = HashMap<String, HashSet<String>>;

fn remember(map: &mut Evidence, label: &str, key: &str) {
    if !label.trim().is_empty() {
        map.entry(label.to_owned())
            .or_default()
            .insert(key.to_owned());
    }
}

fn repeated(map: &Evidence, label: &str) -> bool {
    map.get(label).is_some_and(|keys| keys.len() >= 2)
}

fn decay(days: i64) -> f64 {
    0.5_f64.powf(days.max(0) as f64 / 30.)
}
#[derive(Default)]
pub struct Signal {
    pub ms: i64,
    pub finished: bool,
}
#[derive(Default)]
pub struct Profile {
    pub weights: BTreeMap<String, f64>,
    pub recent: BTreeMap<String, f64>,
    pub heard: HashSet<String>,
    pub favorites: HashSet<String>,
    pub blocked: HashSet<String>,
    pub local: Vec<Pick>,
    pub samples: usize,
    tag_works: Evidence,
    recent_works: Evidence,
    voices: Evidence,
    circles: Evidence,
    popular: HashSet<String>,
    releases: HashSet<String>,
}
impl Profile {
    // One work may come from several pages. Keep the chart evidence even
    // when the first copy used for ranking came from another page.
    pub(super) fn note_chart(&mut self, order: &str, key: &str) {
        if self.weights.is_empty() {
            match order {
                "popular" => {
                    self.popular.insert(key.to_owned());
                }
                "release" => {
                    self.releases.insert(key.to_owned());
                }
                _ => {}
            }
        }
    }

    fn spotlight(&self, n: usize, p: &Pick) -> Option<&'static str> {
        match n % 3 {
            1 if self.popular.contains(&p.key) => Some("热门榜"),
            2 if self.releases.contains(&p.key) => Some("新作榜"),
            _ => None,
        }
    }

    pub fn learn(&mut self, item: &Pick, signal: &Signal, days: i64, estimated: bool) {
        if signal.ms < 30000 && !signal.finished {
            return;
        }
        self.heard.insert(item.key.clone());
        if signal.ms <= 0 {
            return;
        }
        for voice in &item.voices {
            remember(&mut self.voices, voice, &item.key);
        }
        remember(&mut self.circles, &item.circle, &item.key);
        if item.tags.is_empty() {
            return;
        }
        self.samples += 1;
        let minutes = signal.ms.clamp(0, 5400000) as f64 / 60000.;
        let gain = minutes.ln_1p()
            * decay(days)
            * (if signal.finished { 1.2 } else { 1. })
            * (if item.favorite { 1.5 } else { 1. })
            * (if estimated { 0.25 } else { 1. })
            / item.tags.len() as f64;
        for tag in &item.tags {
            let weight = gain
                * match tag.as_str() {
                    "ASMR" | "双耳录音" | "バイノーラル" => 0.15,
                    _ => 1.,
                };
            if weight <= 0. {
                continue;
            }
            remember(&mut self.tag_works, tag, &item.key);
            *self.weights.entry(tag.clone()).or_default() += weight;
            if days <= 7 {
                remember(&mut self.recent_works, tag, &item.key);
                *self.recent.entry(tag.clone()).or_default() += weight
            }
        }
    }
    pub fn top(&self, recent: bool) -> Vec<String> {
        let map = if recent { &self.recent } else { &self.weights };
        let mut list = map.keys().cloned().collect::<Vec<_>>();
        list.sort_by(|a, b| map[b].total_cmp(&map[a]));
        list
    }
}
// Same byte-wise tie breaker in Kotlin, independent of query or hash table order.
fn tie(key: &str, day: i64) -> u32 {
    key.bytes()
        .fold(day as u32, |s, n| s.wrapping_mul(16777619) ^ n as u32)
}
pub fn valid_score(v: f64) -> bool {
    v > 0. && v <= 5.
}
struct Ranked {
    age: i64,
    value: i64,
    order: u32,
    topics: Vec<String>,
    discover: bool,
    pick: Pick,
}

#[derive(Default)]
struct Rotation {
    shown: HashMap<String, usize>,
    pairs: HashMap<Vec<String>, usize>,
    named: HashMap<String, usize>,
    credits: HashSet<String>,
}

impl Rotation {
    // A soft price for taking more than half the list, plus repeated leading
    // pairs. Even a one-topic library can still fill the playlist.
    fn cost(&self, r: &Ranked, n: usize, personal: bool) -> i64 {
        let excess: usize = r
            .topics
            .iter()
            .take(2)
            .map(|t| (2 * self.shown.get(t).copied().unwrap_or(0)).saturating_sub(n))
            .sum();
        let pair = if r.topics.len() >= 2 {
            self.pairs.get(&r.topics[..2]).copied().unwrap_or(0)
        } else {
            0
        };
        (4 * excess + 3 * pair).min(18) as i64 * if personal { 10000 } else { 1000 }
    }

    fn choose(&mut self, r: Ranked, profile: &Profile, feedback: &[Feedback], n: usize) -> Pick {
        let mut p = r.pick;
        for t in &p.tags {
            *self.shown.entry(t.clone()).or_default() += 1;
        }
        if r.topics.len() >= 2 {
            *self.pairs.entry(r.topics[..2].to_vec()).or_default() += 1;
        }
        let allowed =
            |kind: &str, name: &str| !feedback.iter().any(|f| f.kind == kind && f.value == name);
        // Rotate only among actual matches. Don't call a single work (even
        // when played on several days) a frequently heard artist or tag.
        let mut matches: Vec<_> = r
            .topics
            .iter()
            .filter(|t| profile.weights.contains_key(*t) && allowed("tag", t))
            .collect();
        let weight =
            |t: &String| profile.weights[t] / (1 + self.named.get(t).copied().unwrap_or(0)) as f64;
        matches.sort_by(|a, b| weight(b).total_cmp(&weight(a)));
        let credit = p
            .voices
            .iter()
            .filter(|v| repeated(&profile.voices, v) && allowed("voice", v))
            .map(|v| format!("常听声优 {v}"))
            .chain(
                (repeated(&profile.circles, &p.circle) && allowed("circle", &p.circle))
                    .then(|| format!("常听社团 {}", p.circle)),
            )
            .find(|c| !self.credits.contains(c));
        let first = matches.first().copied();
        let suggestion = r.topics.iter().find(|t| allowed("tag", t));
        if let Some(t) = first {
            *self.named.entry(t.clone()).or_default() += 1;
        }
        p.why = if let Some(credit) = credit {
            self.credits.insert(credit.clone());
            if let Some(tag) = first.or(suggestion) {
                format!("{credit} · {tag}")
            } else {
                credit
            }
        } else if let Some(tag) = first {
            let prefix = if repeated(&profile.recent_works, tag) {
                "最近常听"
            } else if repeated(&profile.tag_works, tag) {
                "常听"
            } else {
                "听过"
            };
            if let Some(second) = matches.get(1) {
                *self.named.entry((*second).clone()).or_default() += 1;
                format!("{prefix}{tag} · {second}")
            } else {
                format!("{prefix}{tag}")
            }
        } else {
            let source = profile
                .spotlight(n, &p)
                .or_else(|| p.score.is_some_and(|s| s >= 4.5).then_some("高分作品"));
            match (source, suggestion) {
                (Some(label), Some(tag)) => format!("{label} · {tag}"),
                (Some(label), None) => label.to_owned(),
                (None, Some(tag)) => format!("试试{tag}"),
                (None, None) => "探索新作品".into(),
            }
        };
        p
    }
}

pub fn rank(
    pool: Vec<Pick>,
    profile: &Profile,
    feedback: &[Feedback],
    seen: &HashMap<String, i64>,
    today: i64,
    count: usize,
    explore: usize,
) -> Vec<Pick> {
    let mut unique = HashSet::new();
    let pool: Vec<_> = pool
        .into_iter()
        .filter(|p| {
            !profile.blocked.contains(&p.key)
                && !profile.heard.contains(&p.key)
                && !feedback.iter().any(|f| f.item.key == p.key)
                && usable(p)
                && unique.insert(p.key.clone())
        })
        .collect();
    let mut scores: Vec<f64> = pool
        .iter()
        .filter_map(|p| p.score.filter(|s| valid_score(*s)))
        .collect();
    scores.sort_by(f64::total_cmp);
    let middle = scores.len() / 2;
    let prior = if scores.is_empty() {
        4.
    } else {
        (0.9 * (scores[middle] + scores[(scores.len() - 1) / 2]) / 2.).min(4.)
    };
    let max = profile.weights.values().copied().fold(0f64, f64::max);
    let confidence = (profile.samples as f64 / 3.).min(1.);
    let leaders: Vec<_> = profile
        .top(false)
        .into_iter()
        .filter(|t| !generic(t))
        .take(2)
        .collect();
    let mut ranked = Vec::new();
    for mut p in pool {
        let mut matches: Vec<_> = p
            .tags
            .iter()
            .filter_map(|t| profile.weights.get(t).map(|w| (t, w)))
            .collect();
        matches.sort_by(|a, b| b.1.total_cmp(a.1));
        let mut sum = 0.;
        let mut denom = 0.;
        for ((_, weight), factor) in matches.iter().zip([0.6, 0.3, 0.1]) {
            sum += *weight * factor;
            denom += factor;
        }
        let affinity = if denom > 0. && max > 0. {
            100. * sum / denom / max
        } else {
            0.
        };
        let age = seen.get(&p.key).map_or(30, |d| (today - d).clamp(0, 30));
        let penalty = feedback
            .iter()
            .map(|f| f.penalty(&p, today))
            .sum::<f64>()
            .min(40.);
        p.score = p.score.filter(|s| valid_score(*s));
        let score = affinity * 0.65 * confidence + p.score.unwrap_or(prior) * 5. + age as f64 / 3.
            - penalty;
        let mut topics: Vec<_> = matches
            .iter()
            .filter(|(t, _)| !generic(t))
            .take(3)
            .map(|(t, _)| (*t).clone())
            .collect();
        if topics.is_empty() {
            topics = p
                .tags
                .iter()
                .filter(|t| !generic(t))
                .take(3)
                .cloned()
                .collect();
            if topics.is_empty() {
                topics = p.tags.iter().take(1).cloned().collect();
            }
        }
        // Most works share some familiar tag. Explore outside the two
        // strongest interests, not just works with zero matching metadata.
        let discover = !leaders.is_empty()
            && !topics.is_empty()
            && !generic(&topics[0])
            && !leaders.iter().any(|t| p.tags.contains(t));
        ranked.push(Ranked {
            age: age.min(7),
            value: (score * 10000.).round() as i64,
            order: tie(&p.key, today),
            topics,
            discover,
            pick: p,
        });
    }
    let mut result: Vec<Pick> = Vec::new();
    let mut rotation = Rotation::default();
    let slots = (count * explore + 3) / 6;
    while !ranked.is_empty() && result.len() < count * 3 {
        let n = result.len();
        let explore_slot = n < count && (n + 1) * slots / count > n * slots / count;
        let (best, _) = ranked
            .iter()
            .enumerate()
            .min_by_key(|(_, r)| {
                let p = &r.pick;
                let diverse = (p.circle.is_empty()
                    || result.iter().filter(|x| x.circle == p.circle).count() < 2)
                    && p.voices
                        .iter()
                        .all(|v| result.iter().filter(|x| x.voices.contains(v)).count() < 3);
                let similar = result
                    .last()
                    .is_some_and(|x| !x.tags.is_empty() && x.tags == p.tags);
                // A rated popular or new release can close a 0.4-star gap.
                let boost = if p.score.is_some() && profile.spotlight(n, p).is_some() {
                    20000
                } else {
                    0
                };
                let cost = rotation.cost(r, n, max > 0.) - boost;
                (
                    -r.age,
                    !diverse,
                    explore_slot && !r.discover,
                    similar,
                    cost - r.value,
                    r.order,
                    &p.key,
                )
            })
            .unwrap();
        result.push(rotation.choose(ranked.swap_remove(best), profile, feedback, n));
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    fn item(key: &str, labels: &[&str], score: Option<f64>) -> Pick {
        Pick {
            key: key.into(),
            title: key.into(),
            source_id: Some(key.into()),
            tags: tags(labels.iter().map(|s| s.to_string()).collect()),
            score,
            ..Pick::default()
        }
    }
    fn learn(profile: &mut Profile, p: &Pick, days: i64) {
        profile.learn(
            p,
            &Signal {
                ms: 600000,
                finished: false,
            },
            days,
            false,
        );
    }

    #[test]
    fn cold_start_checks_metadata_and_blends_real_charts() {
        let mut profile = Profile::default();
        profile.note_chart("popular", "热");
        profile.note_chart("release", "新");
        let pool = vec![
            item("期間限定特典", &["耳语"], Some(5.)),
            item("【初回購入特典音声】", &["耳语"], Some(5.)),
            item("无标签", &["R18"], Some(5.)),
            item(" ", &["雨声"], Some(5.)),
            item("热", &["耳语"], Some(4.9)),
            item("新", &["雨声"], Some(4.8)),
            item("【特典付き】睡前故事", &["剧情"], Some(5.)),
            item("无评分", &["掏耳"], Some(0.)),
            item("常规", &["睡眠"], Some(4.7)),
            item("热", &["耳语"], Some(4.9)),
            Pick {
                key: "本地".into(),
                title: "只在本机".into(),
                ..Pick::default()
            },
        ];
        let out = rank(pool, &profile, &[], &HashMap::new(), 1, 6, 1);
        assert_eq!(out.len(), 6);
        assert_eq!(
            out.iter()
                .take(4)
                .map(|x| x.key.as_str())
                .collect::<Vec<_>>(),
            ["【特典付き】睡前故事", "热", "新", "常规"]
        );
        assert_eq!(out[1].why, "热门榜 · 耳语");
        assert_eq!(out[2].why, "新作榜 · 雨声");
        assert!(out[4..]
            .iter()
            .all(|p| p.score.is_none() && !p.why.contains("高分")));
    }

    #[test]
    fn rotate_themes_without_dropping_sparse_candidates() {
        let mut profile = Profile::default();
        for id in ["一", "二", "三"] {
            learn(&mut profile, &item(id, &["掏耳", "耳语", "雨声"], None), 1);
        }
        let mut pool: Vec<_> = (1..=12)
            .map(|i| {
                item(
                    &format!("A{i}"),
                    &["掏耳", "耳语", &format!("主题{i}")],
                    Some(5.),
                )
            })
            .collect();
        let small = rank(pool.clone(), &profile, &[], &HashMap::new(), 5, 12, 1);
        assert_eq!(small.len(), 12);
        pool.extend(
            (1..=6).map(|i| item(&format!("B{i}"), &["雨声", &format!("小雨{i}")], Some(4.8))),
        );
        let out = rank(pool, &profile, &[], &HashMap::new(), 5, 12, 1);
        assert_eq!(out.len(), 18);
        let rain = out[..12]
            .iter()
            .filter(|p| p.tags.contains(&"雨声".to_string()))
            .count();
        assert!((4..=6).contains(&rain));
        assert!(out[0].why.contains("掏耳") && out[0].why.contains("耳语"));
    }

    #[test]
    fn credit_reasons_require_distinct_works_and_respect_feedback() {
        let mut profile = Profile::default();
        let mut old = item("一", &["雨声"], None);
        old.voices = vec!["小雪".into()];
        old.circle = "林间".into();
        learn(&mut profile, &old, 0);
        learn(&mut profile, &old, 1);
        let mut a = old.clone();
        a.key = "三".into();
        a.score = Some(5.);
        let one = rank(vec![a.clone()], &profile, &[], &HashMap::new(), 5, 6, 1);
        assert_eq!(one[0].why, "听过雨声");
        let mut b = a.clone();
        b.key = "四".into();
        b.score = Some(4.);
        old.key = "二".into();
        learn(&mut profile, &old, 2);
        let out = rank(vec![a.clone(), b], &profile, &[], &HashMap::new(), 5, 6, 1);
        assert_eq!(out[0].why, "常听声优 小雪 · 雨声");
        assert_eq!(out[1].why, "常听社团 林间 · 雨声");
        let mute = Feedback {
            item: old,
            day: 5,
            kind: "voice".into(),
            value: "小雪".into(),
            index: 0,
            replacement: None,
            offline: false,
            scope: String::new(),
        };
        let out = rank(vec![a], &profile, &[mute], &HashMap::new(), 5, 6, 1);
        assert_eq!(out[0].why, "常听社团 林间 · 雨声");
    }

    #[test]
    fn shared_ranking_and_limits() {
        let pool = include_str!("../../../../config/daily-ranking.tsv")
            .lines()
            .skip(1)
            .map(|l| {
                let c: Vec<_> = l.split('|').collect();
                Pick {
                    key: c[0].into(),
                    tags: tags(c[1].split(',').map(str::to_string).collect()),
                    score: c[2].parse().ok(),
                    circle: c[3].into(),
                    voices: vec![c[4].into()],
                    ..Default::default()
                }
            })
            .collect::<Vec<_>>();
        let mut p = Profile::default();
        for i in [0, 1, 2] {
            p.learn(
                &pool[i],
                &Signal {
                    ms: [7200000, 300000, 1200000][i],
                    finished: false,
                },
                0,
                false,
            )
        }
        assert_eq!(pool[0].tags, ["掏耳"]);
        assert_eq!(p.weights["掏耳"], 91f64.ln() + 21f64.ln() / 2.);
        let out = rank(pool, &p, &[], &HashMap::new(), 20000, 6, 1);
        assert_eq!(
            out.iter().map(|x| x.key.as_str()).collect::<Vec<_>>(),
            ["RJ07", "RJ06", "RJ05", "RJ04"]
        );
    }
}
