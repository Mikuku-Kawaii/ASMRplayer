use crate::db::Database;
use crate::domain::*;
use chrono::{Duration as ChronoDuration, Utc};
use parking_lot::{Mutex, RwLock};
use reqwest::{header, StatusCode};
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::sync::Arc;
use std::time::Duration;
use uuid::Uuid;

mod media_cache;
use media_cache::MediaCache;
mod filters;
mod account;
mod account_library;
pub use account_library::{AccountLibraryPreview, AccountLibrarySelection};
use account::{SiteAccount, SiteCredential};
mod recommendations;
mod work_lookup;
mod dlsite;
use work_lookup::WorkLookup;
pub use filters::{OnlineFilter, ProviderTag};
use filters::build_filter_query;

pub const PROVIDER_ASMR_ONE: &str = "asmr_one";
pub const DEFAULT_API_BASE: &str = "https://api.asmr-200.com";
const KEYRING_SERVICE: &str = if cfg!(debug_assertions) { "com.asmrplayer.desktop.debug" } else { "com.asmrplayer.desktop" };
const KEYRING_ACCOUNT: &str = "asmr_one_auth_token";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum MediaPurpose {
    Play,
    Download,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum MetadataRefresh {
    Manual,
    Import,
    DeviceSync,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderMediaRef {
    pub provider: String,
    pub source_work_id: String,
    pub remote_file_id: String,
    pub remote_relative_path: String,
}

#[derive(Debug, Clone)]
pub struct ResolvedMedia {
    pub url: String,
    pub headers: Vec<(String, String)>,
    pub byte_size: Option<i64>,
    pub expires_at: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderWork {
    pub source_work_id: String,
    pub rj_code: Option<String>,
    pub title: String,
    pub circle_name: String,
    pub voice_actors: Vec<String>,
    pub tags: Vec<String>,
    pub cover_url: Option<String>,
    pub duration_sec: Option<i64>,
    pub has_subtitle: bool,
    #[serde(default)]
    pub nsfw: bool,
    pub release_date: Option<String>,
    #[serde(default)]
    pub dl_count: Option<i64>,
    #[serde(default)]
    pub rate_average_2dp: Option<f64>,
    #[serde(default)]
    pub review_count: Option<i64>,
    #[serde(default)]
    pub price: Option<i64>,
    pub raw_json: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderLeafNode {
    pub node_type: String, // "audio" | "image" | "text" | "subtitle" | "other"
    pub title: String,
    pub logical_dir_path: String,
    pub relative_path: String,
    pub remote_file_id: String,
    pub format: String,
    pub duration_ms: Option<i64>,
    pub byte_size: Option<i64>,
    pub stream_url: Option<String>,
    pub download_url: Option<String>,
}

// Same-named subtitles in different folders must not share a cache file.
fn subtitle_cache_name(work_id: &str, remote_id: &str, title: &str) -> String {
    use sha2::{Digest, Sha256};
    let key = Sha256::digest(format!("{work_id}\0{remote_id}\0{title}").as_bytes());
    let suffix = title.rsplit_once('.').map(|(_, ext)| ext)
        .filter(|ext| ext.len() <= 8 && ext.bytes().all(|b| b.is_ascii_alphanumeric()))
        .unwrap_or("txt");
    format!("{key:x}.{suffix}")
}

fn upsert_download_attachment(
    tx: &rusqlite::Transaction<'_>, work_id: &str, source_work_id: &str,
    node: &ProviderLeafNode, now: &str,
) -> AppResult<()> {
    let existing: Option<String> = tx.query_row(
        "SELECT id FROM attachments WHERE work_id=?1 AND provider=?2 AND remote_file_id=?3",
        params![work_id, PROVIDER_ASMR_ONE, node.remote_file_id], |r| r.get(0),
    ).optional()?;
    if let Some(id) = existing {
        tx.execute("UPDATE attachments SET title=?1,relative_path=?2,byte_size=?3 WHERE id=?4",
            params![node.title,node.relative_path,node.byte_size,id])?;
    } else {
        let kind = match node.node_type.as_str() { "image" => "cover", "subtitle" => "subtitle", _ => "text" };
        tx.execute(
            "INSERT INTO attachments(id,work_id,attachment_type,title,relative_path,provider,source_work_id,remote_file_id,byte_size,created_at)
             VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10)",
            params![Uuid::new_v4().to_string(),work_id,kind,node.title,node.relative_path,
                PROVIDER_ASMR_ONE,source_work_id,node.remote_file_id,node.byte_size,now])?;
    }
    Ok(())
}

/// Normalizes user input (`"RJ01705068"`, `"01705068"`, `"1705068"`) into canonical numeric `source_work_id` (`"1705068"`).
pub fn normalize_work_id_input(raw: &str) -> AppResult<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(AppError::new(ErrorCode::InvalidInput, "请输入作品编号或站内 ID"));
    }
    let without_prefix = if trimmed.get(..2).is_some_and(|s| s.eq_ignore_ascii_case("rj")) {
        &trimmed[2..]
    } else {
        trimmed
    };
    if !without_prefix.chars().all(|c| c.is_ascii_digit()) {
        return Err(AppError::new(
            ErrorCode::InvalidInput,
            format!("无效的作品编号格式: {}", raw),
        ));
    }
    let stripped = without_prefix.trim_start_matches('0');
    if stripped.is_empty() {
        return Err(AppError::new(ErrorCode::InvalidInput, "作品编号不能全为 0"));
    }
    Ok(stripped.to_string())
}

// The website keeps the DLsite code's zero padding in workInfo requests.
// Keep canonical database identities numeric; only format the HTTP path.
fn work_info_request_id(raw: &str) -> AppResult<String> {
    let id = normalize_work_id_input(raw)?;
    let width = if id.len() <= 6 { 6 } else { 8 };
    Ok(format!("{id:0>width$}"))
}
const OFFICIAL_API_BASES: [&str; 4] = ["https://api.asmr-200.com", "https://api.asmr.one", "https://api.asmr-300.com", "https://api.asmr-100.com"];

pub fn parse_work_info_json(body: &str) -> AppResult<ProviderWork> {
    let v: Value = serde_json::from_str(body).map_err(|e| {
        AppError::new(
            ErrorCode::ProviderSchemaChanged,
            format!("解析作品详情 JSON 失败: {}", e),
        )
    })?;

    let id_num = v
        .get("id")
        .and_then(|i| {
            i.as_i64()
                .map(|n| n.to_string())
                .or_else(|| i.as_str().map(|s| s.to_string()))
        })
        .ok_or_else(|| {
            AppError::new(
                ErrorCode::ProviderSchemaChanged,
                "作品详情响应缺少必需的 id 字段",
            )
        })?;

    let title = v
        .get("title")
        .and_then(|t| t.as_str())
        .ok_or_else(|| {
            AppError::new(
                ErrorCode::ProviderSchemaChanged,
                "作品详情响应缺少必需的 title 字段",
            )
        })?
        .to_string();

    let rj_code = v
        .get("source_id")
        .and_then(|s| s.as_str())
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.to_uppercase())
        .or_else(|| {
            id_num.parse::<u64>().ok().map(|n| {
                if id_num.len() <= 6 {
                    format!("RJ{:06}", n)
                } else {
                    format!("RJ{:08}", n)
                }
            })
        });

    let circle_name = v
        .get("name")
        .and_then(|s| s.as_str())
        .or_else(|| {
            v.get("circle")
                .and_then(|c| c.get("name"))
                .and_then(|s| s.as_str())
        })
        .unwrap_or("")
        .to_string();

    let voice_actors: Vec<String> = v
        .get("vas")
        .and_then(|a| a.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|item| {
                    item.get("name")
                        .and_then(|n| n.as_str())
                        .or_else(|| item.as_str())
                        .map(|s| s.to_string())
                })
                .collect()
        })
        .unwrap_or_default();

    let tags: Vec<String> = v
        .get("tags")
        .and_then(|a| a.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|item| {
                    item.get("i18n")
                        .and_then(|i| i.get("zh-cn"))
                        .and_then(|z| z.get("name"))
                        .and_then(|n| n.as_str())
                        .filter(|s| !s.trim().is_empty())
                        .or_else(|| item.get("name").and_then(|n| n.as_str()))
                        .or_else(|| item.as_str())
                        .map(|s| s.to_string())
                })
                .collect()
        })
        .unwrap_or_default();

    let cover_url = v
        .get("mainCoverUrl")
        .or_else(|| v.get("thumbnailCoverUrl"))
        .or_else(|| v.get("samCoverUrl"))
        .and_then(|s| s.as_str())
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.to_string());

    let duration_sec = v.get("duration").and_then(|d| d.as_i64());
    let has_subtitle = v
        .get("has_subtitle")
        .and_then(|b| b.as_bool())
        .unwrap_or(false);
    let nsfw = v
        .get("nsfw")
        .and_then(|b| b.as_bool())
        .or_else(|| {
            v.get("age_category_string")
                .and_then(|s| s.as_str())
                .map(|s| s.eq_ignore_ascii_case("r18") || s.eq_ignore_ascii_case("adult"))
        })
        .unwrap_or(false)
        || tags.iter().any(|t| {
            let u = t.trim().to_ascii_uppercase();
            u == "R18" || u == "R-18" || u == "NSFW" || u == "成人向"
        });
    let release_date = v
        .get("release")
        .and_then(|s| s.as_str())
        .map(|s| s.to_string());
    let dl_count = v.get("dl_count").and_then(|d| d.as_i64());
    let rate_average_2dp = v.get("rate_average_2dp").and_then(|r| r.as_f64());
    let review_count = v.get("review_count").and_then(|r| r.as_i64());
    let price = v.get("price").and_then(|p| p.as_i64());

    let mut enriched: Value = v;
    if let Some(obj) = enriched.as_object_mut() {
        obj.insert("circle_name".into(), Value::String(circle_name.clone()));
        obj.insert("nsfw".into(), Value::Bool(nsfw));
        obj.insert(
            "voice_actors_list".into(),
            Value::Array(voice_actors.iter().cloned().map(Value::String).collect()),
        );
        obj.insert(
            "tags_list".into(),
            Value::Array(tags.iter().cloned().map(Value::String).collect()),
        );
        if let Some(ref c_url) = cover_url {
            obj.insert("cover_url".into(), Value::String(c_url.clone()));
        }
    }

    Ok(ProviderWork {
        source_work_id: id_num,
        rj_code,
        title,
        circle_name,
        voice_actors,
        tags,
        cover_url,
        duration_sec,
        has_subtitle,
        nsfw,
        release_date,
        dl_count,
        rate_average_2dp,
        review_count,
        price,
        raw_json: enriched.to_string(),
    })
}

pub fn parse_tracks_v2_json(source_work_id: &str, body: &str) -> AppResult<Vec<ProviderLeafNode>> {
    parse_work_tree(source_work_id, body, &mut |_| {})
}

/// Keep empty and non-audio folders visible without changing media identifiers.
pub(crate) fn parse_work_tree(
    source_work_id: &str, body: &str, folder: &mut dyn FnMut(&str),
) -> AppResult<Vec<ProviderLeafNode>> {
    let v: Value = serde_json::from_str(body).map_err(|e| {
        AppError::new(
            ErrorCode::ProviderSchemaChanged,
            format!("解析 tracks?v=2 JSON 失败: {}", e),
        )
    })?;

    let arr = v.as_array().ok_or_else(|| {
        AppError::new(
            ErrorCode::ProviderSchemaChanged,
            "tracks?v=2 顶层结构不是数组",
        )
    })?;

    let mut out = Vec::new();
    fn walk_nodes(
        source_work_id: &str,
        nodes: &[Value],
        dir_parts: &[String],
        out: &mut Vec<ProviderLeafNode>,
        folder: &mut dyn FnMut(&str),
    ) {
        for node in nodes {
            let ntype = node
                .get("type")
                .and_then(|t| t.as_str())
                .unwrap_or("other");
            let title = node
                .get("title")
                .and_then(|t| t.as_str())
                .unwrap_or("unnamed")
                .trim()
                .to_string();

            if ntype == "folder" {
                let mut next_parts = dir_parts.to_vec();
                next_parts.push(title);
                folder(&next_parts.join("/"));
                if let Some(children) = node.get("children").and_then(|c| c.as_array()) {
                    walk_nodes(source_work_id, children, &next_parts, out, folder);
                }
                continue;
            }

            let logical_dir_path = dir_parts.join("/");
            let relative_path = if logical_dir_path.is_empty() {
                title.clone()
            } else {
                format!("{}/{}", logical_dir_path, title)
            };

            let ext = std::path::Path::new(&title)
                .extension()
                .and_then(|e| e.to_str())
                .unwrap_or("")
                .to_ascii_lowercase();

            let classified_type = if ntype == "audio"
                || matches!(ext.as_str(), "mp3" | "wav" | "flac" | "m4a" | "ogg" | "opus")
            {
                "audio"
            } else if matches!(ext.as_str(), "srt" | "vtt" | "lrc" | "ass") {
                "subtitle"
            } else if ntype == "image" || matches!(ext.as_str(), "jpg" | "jpeg" | "png" | "webp") {
                "image"
            } else if ntype == "text" || matches!(ext.as_str(), "txt" | "md") {
                "text"
            } else {
                "other"
            };

            let duration_ms = node
                .get("duration")
                .and_then(|d| d.as_f64())
                .map(|secs| (secs * 1000.0).round() as i64);
            let byte_size = node.get("size").and_then(|s| s.as_i64());

            // T303: Prefer remote stable file ID (`hash`), fallback to relative path + size/duration signature
            let remote_file_id = node
                .get("hash")
                .and_then(|h| h.as_str())
                .filter(|s| !s.trim().is_empty())
                .map(|s| s.to_string())
                .unwrap_or_else(|| {
                    format!(
                        "{}:path:{}:{}",
                        source_work_id,
                        relative_path,
                        byte_size.unwrap_or(0)
                    )
                });

            let stream_url = node
                .get("mediaStreamUrl")
                .and_then(|u| u.as_str())
                .map(|s| s.to_string());
            let download_url = node
                .get("mediaDownloadUrl")
                .and_then(|u| u.as_str())
                .map(|s| s.to_string());

            out.push(ProviderLeafNode {
                node_type: classified_type.to_string(),
                title,
                logical_dir_path,
                relative_path,
                remote_file_id,
                format: if ext.is_empty() {
                    "bin".to_string()
                } else {
                    ext
                },
                duration_ms,
                byte_size,
                stream_url,
                download_url,
            });
        }
    }

    walk_nodes(source_work_id, arr, &[], &mut out, folder);
    Ok(out)
}

pub fn parse_works_page_json(body: &str, requested_page: u32) -> AppResult<Page<ProviderWork>> {
    let v: Value = serde_json::from_str(body).map_err(|e| {
        AppError::new(
            ErrorCode::ProviderSchemaChanged,
            format!("解析作品列表 JSON 失败: {}", e),
        )
    })?;

    let works_arr = v
        .get("works")
        .and_then(|w| w.as_array())
        .ok_or_else(|| {
            AppError::new(
                ErrorCode::ProviderSchemaChanged,
                "作品列表响应缺少 works 数组",
            )
        })?;

    let mut items = Vec::new();
    for item in works_arr {
        if let Ok(pw) = parse_work_info_json(&item.to_string()) {
            items.push(pw);
        }
    }

    let pagination = v.get("pagination");
    let page = pagination
        .and_then(|p| p.get("currentPage"))
        .and_then(|c| c.as_u64())
        .map(|c| c as u32)
        .unwrap_or(requested_page);
    let page_size = pagination
        .and_then(|p| p.get("pageSize"))
        .and_then(|c| c.as_u64())
        .map(|c| c as u32)
        .unwrap_or(20);
    let total_count = pagination
        .and_then(|p| p.get("totalCount"))
        .and_then(|c| c.as_u64())
        .unwrap_or(items.len() as u64);

    Ok(Page {
        items,
        page,
        page_size,
        total_count,
        recommendation_identity: None,
    })
}

#[derive(Clone)]
pub struct AsmrOneProvider {
    db: Database,
    account: Arc<RwLock<SiteAccount>>,
    library_preview: Arc<Mutex<Option<account_library::PendingImport>>>,
    proxy_url: Arc<RwLock<Option<String>>>,
    nsfw_enabled: Arc<RwLock<bool>>,
    media_cache: Arc<RwLock<MediaCache>>,
    http_client: Arc<Mutex<Option<(Option<String>, reqwest::Client)>>>,
    import_metadata: Arc<tokio::sync::Mutex<()>>,
}

impl AsmrOneProvider {
    pub async fn list_tags(&self) -> AppResult<Vec<ProviderTag>> {
        let body = self.get_text_with_retry(&format!("{}/api/tags/", self.api_base())).await?;
        filters::parse_tags(&body)
    }

    pub fn new(db: Database) -> Self {
        let api_base = db
            .get_setting("api_base_url")
            .ok()
            .flatten()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_API_BASE.to_string());
        let proxy_url = db
            .get_setting("proxy_url")
            .ok()
            .flatten()
            .filter(|s| !s.trim().is_empty());
        let nsfw_enabled = db
            .get_setting("nsfw_enabled")
            .ok()
            .flatten()
            .map(|v| v == "true" || v == "1")
            .unwrap_or(false);

        let account = SiteAccount::open(&db, api_base);

        Self {
            db,
            account: Arc::new(RwLock::new(account)),
            library_preview: Arc::new(Mutex::new(None)),
            proxy_url: Arc::new(RwLock::new(proxy_url)),
            nsfw_enabled: Arc::new(RwLock::new(nsfw_enabled)),
            media_cache: Arc::new(RwLock::new(MediaCache::default())),
            http_client: Arc::new(Mutex::new(None)),
            import_metadata: Default::default(),
        }
    }

    pub(crate) fn daily_scope(&self) -> (String,u64) {
        use sha2::{Digest, Sha256};
        let account = self.account.read();
        let name = account.credential.as_ref().map(|c|c.name.as_deref().unwrap_or(&c.token)).unwrap_or("");
        let revision = account.revision;
        let id = format!("{}\0{}\0{}", account.base, name, self.nsfw_enabled());
        (hex::encode(Sha256::digest(id.as_bytes())), revision)
    }

    // Daily generation consumes complete upstream pages once. No automatic retry or
    // unfiltered fallback on 429, even when a general-audience page is empty.
    pub(crate) async fn daily_tags(&self) -> AppResult<Vec<ProviderTag>> {
        let url = format!("{}/api/tags/", self.api_base());
        let body = self.request_api_text_attempts(&url, None, self.token_for_url(&url).as_deref(), 1).await?;
        filters::parse_tags(&body)
    }

    pub(crate) async fn daily_page(&self, tag: &str, page: u32, order: &str) -> AppResult<Page<ProviderWork>> {
        let base = self.api_base();
        let mut query = if tag.is_empty() { String::new() } else {
            build_filter_query("", &[OnlineFilter {
                kind: filters::OnlineFilterKind::Tag, value: tag.to_owned(), exclude: false
            }])?
        };
        if !self.nsfw_enabled() {
            if !query.is_empty() { query.push(' '); }
            query.push_str("$age:general$");
        }
        let (url, payload) = if order == "popular" {
            (format!("{base}/api/recommender/popular"), Some(serde_json::json!({
                "keyword": if query.is_empty() { " " } else { &query }, "page": page, "subtitle": 0,
                "localSubtitledWorks": [], "withPlaylistStatus": []
            })))
        } else {
            let route = if query.is_empty() { "works".into() } else { format!("search/{}", urlencoding::encode(&query)) };
            (format!("{base}/api/{route}?order={order}&sort=desc&page={page}&subtitle=0"), None)
        };
        let token = self.token_for_url(&url);
        let body = self.request_api_text_attempts(&url, payload.as_ref(), token.as_deref(), 1).await?;
        Ok(self.apply_nsfw_filter(Self::fill_default_cover_urls(&base, parse_works_page_json(&body, page)?)))
    }

    pub fn nsfw_enabled(&self) -> bool {
        *self.nsfw_enabled.read()
    }

    pub fn set_nsfw_enabled(&self, enabled: bool) -> AppResult<()> {
        *self.nsfw_enabled.write() = enabled;
        self.db
            .set_setting("nsfw_enabled", if enabled { "true" } else { "false" })?;
        Ok(())
    }

    pub fn api_base(&self) -> String {
        self.account.read().base.clone()
    }

    pub fn set_api_base(&self, url: &str) -> AppResult<()> {
        let trimmed = url.trim().trim_end_matches('/').to_string();
        if !trimmed.starts_with("http://") && !trimmed.starts_with("https://") {
            return Err(AppError::new(
                ErrorCode::InvalidInput,
                "API 地址必须以 http:// 或 https:// 开头",
            ));
        }
        let mut account = self.account.write();
        self.db.set_setting("api_base_url", &trimmed)?;
        account.switch(trimmed);
        Ok(())
    }

    pub fn proxy_url(&self) -> Option<String> {
        self.proxy_url.read().clone()
    }

    pub fn set_proxy_url(&self, proxy: Option<String>) -> AppResult<()> {
        let clean = proxy.map(|s| s.trim().to_string()).filter(|s| !s.is_empty());
        if let Some(ref p) = clean {
            reqwest::Proxy::all(p).map_err(|e| {
                AppError::new(ErrorCode::InvalidInput, format!("无效的代理地址: {}", e))
            })?;
        }
        *self.proxy_url.write() = clean.clone();
        self.db
            .set_setting("proxy_url", clean.as_deref().unwrap_or(""))?;
        Ok(())
    }

    pub fn set_auth_token(&self, token: Option<String>) -> AppResult<()> {
        let clean = token.map(|s| s.trim().to_string()).filter(|s| !s.is_empty());
        self.account.write().save(clean.map(|token| SiteCredential { token, name: None }))
    }

    pub fn has_auth_token(&self) -> bool {
        self.account.read().credential.is_some()
    }

    /// T1508: streaming downloads have no API-style total deadline. The download
    /// service bounds each network wait separately, excluding intentional throttling.
    pub fn build_download_client(&self) -> AppResult<reqwest::Client> {
        let mut builder = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(8))
            .pool_max_idle_per_host(2)
            .user_agent("ASMRPlayer-Desktop/0.3.0 (Windows NT 10.0; Win64; x64)");
        if let Some(proxy) = self.proxy_url() {
            builder = builder.proxy(reqwest::Proxy::all(proxy).map_err(|_| {
                AppError::new(ErrorCode::InvalidInput, "下载代理配置无效，请检查网络设置")
            })?);
        }
        builder.build().map_err(|_| AppError::new(ErrorCode::NetworkUnavailable, "无法创建下载连接"))
    }

    pub fn build_client(&self) -> AppResult<reqwest::Client> {
        let proxy_url = self.proxy_url();
        let mut cached = self.http_client.lock();
        if let Some((proxy, client)) = cached.as_ref() {
            if *proxy == proxy_url { return Ok(client.clone()); }
        }
        let client = self.api_client_builder(proxy_url.as_deref())?.build().map_err(|e| {
            AppError::new(ErrorCode::NetworkUnavailable, format!("创建 HTTP 客户端失败: {}", e))
        })?;
        *cached = Some((proxy_url, client.clone()));
        Ok(client)
    }

    fn api_client_builder(&self, proxy_url: Option<&str>) -> AppResult<reqwest::ClientBuilder> {
        let mut builder = reqwest::Client::builder()
            .pool_max_idle_per_host(2)
            .pool_idle_timeout(Duration::from_secs(30))
            .timeout(Duration::from_secs(15))
            .connect_timeout(Duration::from_secs(8))
            .user_agent("ASMRPlayer-Desktop/0.3.0 (Windows NT 10.0; Win64; x64)");

        if let Some(proxy_str) = proxy_url {
            let proxy = reqwest::Proxy::all(proxy_str).map_err(|e| {
                AppError::new(ErrorCode::InvalidInput, format!("代理配置无效: {}", e))
            })?;
            builder = builder.proxy(proxy);
        }

        Ok(builder)
    }

    async fn work_info_body(&self, source: &str) -> AppResult<String> {
        let base = self.api_base();
        let wire = work_info_request_id(source)?;
        let first = self.metadata_at(&base, &wire, true).await;
        match first {
            Err(error) if error.code == ErrorCode::NetworkUnavailable && OFFICIAL_API_BASES.contains(&base.as_str()) => {
                // Public metadata may differ in availability across official nodes.
                // Account credentials remain scoped to the user's chosen node.
                for mirror in OFFICIAL_API_BASES.iter().filter(|m|**m != base).take(2) {
                    if let Ok(body) = self.metadata_at(mirror, &wire, false).await {
                        let work = parse_work_info_json(&body)?;
                        if work.source_work_id != normalize_work_id_input(source)? {
                            return Err(AppError::new(ErrorCode::ProviderSchemaChanged, "来源返回的作品身份不一致"));
                        }
                        return Ok(body);
                    }
                }
                Err(error)
            }
            result => result,
        }
    }

    async fn metadata_at(&self, base: &str, wire: &str, use_account: bool) -> AppResult<String> {
        tokio::time::timeout(Duration::from_secs(12),
            self.get_text_with_retry_scoped(&format!("{base}/api/workInfo/{wire}"), use_account))
            .await.map_err(|_|AppError::new(ErrorCode::NetworkUnavailable, "来源作品资料请求超时"))?
    }

    pub async fn get_text_with_retry(&self, url: &str) -> AppResult<String> {
        self.get_text_with_retry_scoped(url, true).await
    }

    async fn get_text_with_retry_scoped(&self, url: &str, use_account: bool) -> AppResult<String> {
        let token = if use_account { self.token_for_url(url) } else { None };
        self.request_api_text(url, None, token.as_deref()).await
    }

    async fn request_api_text(&self, url: &str, json_body: Option<&Value>, token: Option<&str>) -> AppResult<String> {
        self.request_api_text_attempts(url, json_body, token, 3).await
    }

    async fn request_api_text_attempts(&self, url: &str, json_body: Option<&Value>, token: Option<&str>, attempts: u32) -> AppResult<String> {
        let client = self.build_client()?;
        let mut last_err = None;

        for attempt in 0..attempts {
            let mut req = match json_body {
                Some(body) => client.post(url).json(body),
                None => client.get(url),
            };
            if url.starts_with(&format!("{}/api/", self.api_base())) ||
                OFFICIAL_API_BASES.iter().any(|base|url.starts_with(&format!("{base}/api/"))) {
                req = req
                    .header(header::ACCEPT, "application/json, text/plain, */*")
                    .header(header::CONTENT_TYPE, "application/json")
                    .header(header::ORIGIN, "https://asmr.one")
                    .header(header::REFERER, "https://asmr.one/");
            }
            if let Some(token) = token {
                req = req.bearer_auth(token);
            }

            match req.send().await {
                Ok(resp) => {
                    let status = resp.status();
                    if status.is_success() {
                        return resp.text().await.map_err(|e| {
                            AppError::new(
                                ErrorCode::NetworkUnavailable,
                                format!("读取响应内容失败: {}", e),
                            )
                        });
                    }
                    if status == StatusCode::UNAUTHORIZED || status == StatusCode::FORBIDDEN {
                        return Err(AppError::new(
                            ErrorCode::AuthRequired,
                            format!("接口需要认证或权限不足 (HTTP {})", status.as_u16()),
                        ));
                    }
                    if status == StatusCode::NOT_FOUND {
                        return Err(AppError::new(
                            ErrorCode::SourceNotFound,
                            "远端未找到该作品或资源 (HTTP 404)",
                        ));
                    }
                    if status == StatusCode::TOO_MANY_REQUESTS {
                        let retry_secs = resp
                            .headers()
                            .get(header::RETRY_AFTER)
                            .and_then(|v| v.to_str().ok())
                            .and_then(|s| s.parse::<u64>().ok())
                            .unwrap_or(2)
                            .min(10);
                        if attempt + 1 < attempts {
                            tokio::time::sleep(Duration::from_secs(retry_secs)).await;
                            continue;
                        }
                        return Err(AppError::new(
                            ErrorCode::RateLimited,
                            format!("触发站点请求频率限制 (HTTP 429)，建议 {} 秒后重试", retry_secs),
                        ));
                    }
                    if status.is_server_error() && attempt + 1 < attempts {
                        tokio::time::sleep(Duration::from_millis(300 * (1 << attempt))).await;
                        continue;
                    }
                    return Err(AppError::new(
                        ErrorCode::NetworkUnavailable,
                        format!("远端返回错误状态码: HTTP {}", status.as_u16()),
                    ));
                }
                Err(e) => {
                    last_err = Some(e);
                    if attempt + 1 < attempts {
                        tokio::time::sleep(Duration::from_millis(300 * (1 << attempt))).await;
                        continue;
                    }
                }
            }
        }

        Err(AppError::new(
            ErrorCode::NetworkUnavailable,
            format!(
                "网络请求失败: {}",
                last_err
                    .map(|e| e.to_string())
                    .unwrap_or_else(|| "未知错误".into())
            ),
        ))
    }

    pub async fn fetch_work_and_tree(
        &self,
        raw_work_id: &str,
    ) -> AppResult<(ProviderWork, Vec<ProviderLeafNode>, String)> {
        let lookup = self.resolve_work_input(raw_work_id).await?;
        self.fetch_resolved_work_and_tree(&lookup).await
    }

    async fn fetch_resolved_work_and_tree(
        &self,
        lookup: &WorkLookup,
    ) -> AppResult<(ProviderWork, Vec<ProviderLeafNode>, String)> {
        let base = self.api_base();
        let tracks_url = format!("{}/api/tracks/{}?v=2", base, lookup.id);

        let (work, tracks_body) = tokio::join!(
            self.fetch_work_info(lookup),
            self.get_text_with_retry(&tracks_url),
        );
        let work = work?;

        let tracks_body = tracks_body?;
        let nodes = parse_tracks_v2_json(&work.source_work_id, &tracks_body)?;

        self.media_cache.write().insert(
            (format!("{PROVIDER_ASMR_ONE}@{base}"), work.source_work_id.clone()),
            Arc::new(nodes.clone()),
        );

        Ok((work, nodes, tracks_body))
    }

    pub async fn download_and_cache_cover(
        &self,
        source_work_id: &str,
        cover_url: Option<&str>,
    ) -> Option<String> {
        let covers_dir = self.db.cache_dir.join("covers");
        let _ = std::fs::create_dir_all(&covers_dir);
        let cover_file = covers_dir.join(format!("asmr_{}.jpg", source_work_id));
        if let Ok(meta) = std::fs::metadata(&cover_file) {
            if meta.is_file() && meta.len() > 64 {
                return Some(
                    cover_file
                        .to_string_lossy()
                        .trim_start_matches(r"\\?\")
                        .to_string(),
                );
            }
        }

        let target_url = cover_url
            .filter(|s| s.starts_with("http://") || s.starts_with("https://"))
            .map(|s| s.to_string())
            .unwrap_or_else(|| {
                format!("{}/api/cover/{}.jpg?type=main", self.api_base(), source_work_id)
            });

        let client = self.build_client().ok()?;
        let token = self.token_for_url(&target_url);
        let mut req = client.get(&target_url).timeout(Duration::from_secs(6));
        if let Some(ref t) = token {
            req = req.header(header::AUTHORIZATION, format!("Bearer {}", t));
        }

        let resp = req.send().await.ok()?;
        if !resp.status().is_success() {
            return None;
        }
        let bytes = resp.bytes().await.ok()?;
        if bytes.len() <= 64 || bytes.len() > 15 * 1024 * 1024 {
            return None;
        }
        if std::fs::write(&cover_file, &bytes).is_ok() {
            Some(
                cover_file
                    .to_string_lossy()
                    .trim_start_matches(r"\\?\")
                    .to_string(),
            )
        } else {
            None
        }
    }

    /// Account imports keep just the work card until its tracks are first requested.
    pub async fn library_work_detail(&self, work_id: &str) -> AppResult<WorkDetailDto> {
        let db = self.db.clone();
        let id = work_id.to_owned();
        let detail = tokio::task::spawn_blocking(move || db.get_work_detail(&id))
            .await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))??;
        if detail.tracks.is_empty() {
            if let Some(source) = detail.online_sources.iter().find(|s| s.provider == PROVIDER_ASMR_ONE) {
                return self.open_online_work_for_detail(&source.source_work_id).await;
            }
        }
        Ok(detail)
    }

    /// Navigation uses a complete, unexpired persisted tree. Explicit refresh keeps
    /// using open_online_work; signed playback URLs are still resolved separately.
    pub async fn open_online_work_for_detail(&self, raw_work_id: &str) -> AppResult<WorkDetailDto> {
        let lookup = self.resolve_work_input(raw_work_id).await?;
        let source_id = lookup.id.clone();
        let db = self.db.clone();
        let cached = tokio::task::spawn_blocking(move || -> AppResult<Option<WorkDetailDto>> {
            let id: Option<String> = db.with_conn(|conn| {
                Ok(conn.query_row(
                    "SELECT work_id FROM work_sources WHERE provider=?1 AND source_work_id=?2
                     AND cached_tree_json IS NOT NULL AND cached_tree_json!=''
                     AND julianday(expires_at)>julianday('now') LIMIT 1",
                    params![PROVIDER_ASMR_ONE, source_id], |r| r.get(0),
                ).optional()?)
            })?;
            id.map(|id| db.get_work_detail(&id)).transpose()
        }).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))??;
        if let Some(detail) = cached.filter(|d| lookup.matches_code(d.rj_code.as_deref())) { return Ok(detail); }

        let (work, nodes, tree) = self.fetch_resolved_work_and_tree(&lookup).await?;
        let provider = self.clone();
        let cover_work = work.clone();
        let detail = tokio::task::spawn_blocking(move || -> AppResult<WorkDetailDto> {
            let id = provider.upsert_online_work_in_db(&work, &nodes, &tree)?;
            provider.db.get_work_detail(&id)
        }).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))??;

        // Cache artwork for offline use without holding navigation behind its
        // six-second network timeout. Never replace a newer/local/user cover.
        let provider = self.clone();
        let id = detail.id.clone();
        tokio::spawn(async move {
            if let Some(path) = provider.download_and_cache_cover(
                &cover_work.source_work_id, cover_work.cover_url.as_deref(),
            ).await {
                let _ = tokio::task::spawn_blocking(move || provider.db.with_conn(|conn| {
                    conn.execute("UPDATE works SET cover_ref=?1 WHERE id=?2 AND (cover_ref IS NULL OR cover_ref=?3)",
                        params![path, id, cover_work.cover_url])?;
                    Ok(())
                })).await;
            }
        });
        Ok(detail)
    }

    /// T302/T303/T403: Fetches an online work by site ID or store code and persists or refreshes it in SQLite.
    /// Does not overwrite user overrides; detects remote file changes without blindly mapping old progress.
    pub async fn open_online_work(&self, raw_work_id: &str) -> AppResult<WorkDetailDto> {
        let (mut pwork, nodes, tracks_raw_json) = self.fetch_work_and_tree(raw_work_id).await?;
        if let Some(cached_cover) = self
            .download_and_cache_cover(&pwork.source_work_id, pwork.cover_url.as_deref())
            .await
        {
            if let Ok(mut v) = serde_json::from_str::<Value>(&pwork.raw_json) {
                if let Some(obj) = v.as_object_mut() {
                    obj.insert("cached_cover_path".into(), Value::String(cached_cover.clone()));
                }
                pwork.raw_json = v.to_string();
            }
            pwork.cover_url = Some(cached_cover);
        }
        let work_id = self.upsert_online_work_in_db(&pwork, &nodes, &tracks_raw_json)?;
        self.db.get_work_detail(&work_id)
    }

    pub fn upsert_online_work_in_db(
        &self,
        pwork: &ProviderWork,
        nodes: &[ProviderLeafNode],
        tracks_raw_json: &str,
    ) -> AppResult<String> {
        let now = Utc::now();
        let now_str = now.to_rfc3339();
        let expires_str = (now + ChronoDuration::hours(18)).to_rfc3339();

        self.db.with_conn(|conn| {
            let tx = conn.transaction()?;

            let existing_ws: Option<(String, String)> = tx
                .query_row(
                    "SELECT id, work_id FROM work_sources WHERE provider = ?1 AND source_work_id = ?2",
                    params![PROVIDER_ASMR_ONE, pwork.source_work_id],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;

            let vas_json = serde_json::to_string(&pwork.voice_actors).unwrap_or_else(|_| "[]".into());
            let tags_json = serde_json::to_string(&pwork.tags).unwrap_or_else(|_| "[]".into());

            let work_id = if let Some((_ws_id, w_id)) = &existing_ws {
                tx.execute(
                    "UPDATE works
                     SET rj_code = COALESCE(rj_code, ?1),
                         circle_name = CASE WHEN circle_name = '' THEN ?2 ELSE circle_name END,
                         voice_actors_json = ?3,
                         tags_json = ?4,
                         cover_ref = CASE
                             WHEN ?5 IS NOT NULL AND ?5 != '' AND ?5 NOT LIKE 'http%' THEN ?5
                             ELSE COALESCE(cover_ref, ?5)
                         END,
                         updated_at = ?6
                     WHERE id = ?7 AND NOT EXISTS(SELECT 1 FROM synced_imports WHERE id=?7)",
                    params![
                        pwork.rj_code,
                        pwork.circle_name,
                        vas_json,
                        tags_json,
                        pwork.cover_url,
                        now_str,
                        w_id
                    ],
                )?;
                w_id.clone()
            } else {
                let w_id = Uuid::new_v4().to_string();
                tx.execute(
                    "INSERT INTO works (id, title, description, rj_code, circle_name, voice_actors_json, tags_json, cover_ref, created_at, updated_at)
                     VALUES (?1, ?2, '', ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                    params![
                        w_id,
                        pwork.title,
                        pwork.rj_code,
                        pwork.circle_name,
                        vas_json,
                        tags_json,
                        pwork.cover_url,
                        now_str,
                        now_str
                    ],
                )?;
                w_id
            };

            let mut any_source_changed = false;

            for (idx, node) in nodes.iter().enumerate() {
                if node.node_type == "audio" {
                    // Check if media_source already exists by stable remote_file_id
                    let existing_ms: Option<(String, String, Option<i64>, Option<String>)> = tx
                        .query_row(
                            "SELECT id, version_id, byte_size, remote_relative_path
                             FROM media_sources
                             WHERE provider = ?1 AND source_work_id = ?2 AND remote_file_id = ?3",
                            params![PROVIDER_ASMR_ONE, pwork.source_work_id, node.remote_file_id],
                            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                        )
                        .optional()?;

                    if let Some((ms_id, ver_id, old_size, old_rel)) = existing_ms {
                        // T303: Detect if remote size or relative path changed under the same remote_file_id
                        let size_changed = match (old_size, node.byte_size) {
                            (Some(a), Some(b)) => a != b,
                            _ => false,
                        };
                        let path_changed = old_rel
                            .as_deref()
                            .map(|p| p != node.relative_path)
                            .unwrap_or(false);

                        if size_changed || path_changed {
                            any_source_changed = true;
                            tx.execute(
                                "UPDATE track_versions SET association_state = 'pending_confirm' WHERE id = ?1",
                                params![ver_id],
                            )?;
                            tx.execute(
                                "UPDATE media_sources SET byte_size = ?1, remote_relative_path = ?2, availability = 'pending_confirm', updated_at = ?3 WHERE id = ?4",
                                params![node.byte_size, node.relative_path, now_str, ms_id],
                            )?;
                        } else {
                            tx.execute(
                                "UPDATE media_sources SET availability = 'available', updated_at = ?1 WHERE id = ?2",
                                params![now_str, ms_id],
                            )?;
                        }
                    } else {
                        // Check if a track at the same relative path existed with a different remote_file_id!
                        let path_collision_ver: Option<String> = tx
                            .query_row(
                                "SELECT tv.id FROM media_sources ms
                                 JOIN track_versions tv ON tv.id = ms.version_id
                                 JOIN tracks t ON t.id = tv.track_id
                                 WHERE t.work_id = ?1 AND ms.source_kind = 'online_provider' AND ms.remote_relative_path = ?2",
                                params![work_id, node.relative_path],
                                |r| r.get(0),
                            )
                            .optional()?;

                        if path_collision_ver.is_some() {
                            any_source_changed = true;
                        }

                        let track_id = Uuid::new_v4().to_string();
                        let sort_key = crate::services::library::natural_sort_key(&format!(
                            "{}/{:05}_{}",
                            node.logical_dir_path, idx, node.title
                        ));
                        let group_label = if node.logical_dir_path.is_empty() {
                            "默认目录".to_string()
                        } else {
                            node.logical_dir_path.clone()
                        };

                        tx.execute(
                            "INSERT INTO tracks (id, work_id, title, logical_dir_path, group_label, sort_key, created_at)
                             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
                            params![
                                track_id,
                                work_id,
                                node.title,
                                node.logical_dir_path,
                                group_label,
                                sort_key,
                                now_str
                            ],
                        )?;

                        let version_id = Uuid::new_v4().to_string();
                        let assoc_state = if path_collision_ver.is_some() {
                            "pending_confirm"
                        } else {
                            "confirmed"
                        };
                        tx.execute(
                            "INSERT INTO track_versions (id, track_id, version_label, duration_ms, content_fingerprint, association_state, created_at)
                             VALUES (?1, ?2, ?3, ?4, NULL, ?5, ?6)",
                            params![
                                version_id,
                                track_id,
                                node.format.to_uppercase(),
                                node.duration_ms,
                                assoc_state,
                                now_str
                            ],
                        )?;

                        let ms_id = Uuid::new_v4().to_string();
                        tx.execute(
                            "INSERT INTO media_sources (id, version_id, source_kind, provider, source_work_id, remote_file_id, remote_relative_path, format, byte_size, availability, created_at, updated_at)
                             VALUES (?1, ?2, 'online_provider', ?3, ?4, ?5, ?6, ?7, ?8, 'available', ?9, ?10)",
                            params![
                                ms_id,
                                version_id,
                                PROVIDER_ASMR_ONE,
                                pwork.source_work_id,
                                node.remote_file_id,
                                node.relative_path,
                                node.format,
                                node.byte_size,
                                now_str,
                                now_str
                            ],
                        )?;
                    }
                } else {
                    upsert_download_attachment(&tx, &work_id, &pwork.source_work_id, node, &now_str)?;
                }
            }

            let sync_status = if any_source_changed {
                "pending_confirm"
            } else {
                "ok"
            };

            if let Some((ws_id, _)) = existing_ws {
                tx.execute(
                    "UPDATE work_sources
                     SET raw_metadata_json = ?1, cached_tree_json = ?2, sync_status = ?3, refreshed_at = ?4, expires_at = ?5
                     WHERE id = ?6",
                    params![
                        pwork.raw_json,
                        tracks_raw_json,
                        sync_status,
                        now_str,
                        expires_str,
                        ws_id
                    ],
                )?;
            } else {
                tx.execute(
                    "INSERT INTO work_sources (id, work_id, provider, source_work_id, raw_metadata_json, cached_tree_json, sync_status, refreshed_at, expires_at)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                    params![
                        Uuid::new_v4().to_string(),
                        work_id,
                        PROVIDER_ASMR_ONE,
                        pwork.source_work_id,
                        pwork.raw_json,
                        tracks_raw_json,
                        sync_status,
                        now_str,
                        expires_str
                    ],
                )?;
            }

            let _ = crate::services::library::auto_pair_subtitles_in_conn(&tx, &work_id);

            tx.commit()?;
            Ok(work_id)
        })
    }

    /// T1106: Fetches remote subtitle files (.lrc/.srt/.vtt) for a work from asmr.one,
    /// saves them into `cache_dir/subtitles`, and auto-pairs them to local/online track versions.
    pub async fn fetch_online_subtitles_for_work(
        &self,
        work_id: &str,
        rj_or_id: Option<&str>,
    ) -> AppResult<usize> {
        let input = self.library_work_input(work_id, rj_or_id)?;
        let source_work_id = self.resolve_work_input(&input).await?.id;

        let base = self.api_base();
        let tracks_url = format!("{}/api/tracks/{}?v=2", base, source_work_id);
        let tracks_body = self.get_text_with_retry(&tracks_url).await?;
        let leaves = parse_tracks_v2_json(&source_work_id, &tracks_body)?;

        let sub_dir = self.db.cache_dir.join("subtitles");
        let _ = std::fs::create_dir_all(&sub_dir);
        let now_str = Utc::now().to_rfc3339();
        let mut downloaded_count = 0usize;

        for node in leaves.into_iter().filter(|n| n.node_type == "subtitle" ||
            (n.node_type == "text" && n.title.to_ascii_lowercase().ends_with(".txt") && n.byte_size.unwrap_or(0) <= 2_000_000)) {
            let Some(url) = node.download_url.clone().or(node.stream_url.clone()) else {
                continue;
            };
            let Ok(text_content) = self.get_text_with_retry(&url).await else {
                continue;
            };
            // Ignore untimed scripts and invalid responses before touching a good cache.
            let Ok(cues) = crate::services::library::parse_subtitle_bytes(text_content.as_bytes(), 0) else { continue };
            if cues.is_empty() { continue; }
            let local_file = sub_dir.join(subtitle_cache_name(work_id, &node.remote_file_id, &node.title));
            if std::fs::write(&local_file, text_content.as_bytes()).is_err() {
                continue;
            }
            let abs_str = local_file
                .to_string_lossy()
                .trim_start_matches(r"\\?\")
                .to_string();

            self.db.with_conn(|conn| {
                let tx = conn.transaction()?;
                upsert_download_attachment(&tx, work_id, &source_work_id, &node, &now_str)?;
                tx.execute(
                    "UPDATE attachments SET absolute_path=?1, availability='available', attachment_type='subtitle', source_work_id=?2
                     WHERE work_id=?3 AND provider=?4 AND remote_file_id=?5",
                    params![abs_str, source_work_id, work_id, PROVIDER_ASMR_ONE, node.remote_file_id],
                )?;
                tx.commit()?;
                Ok(())
            })?;
            let corpus = cues.iter().map(|c| c.text.as_str()).collect::<Vec<_>>().join(" ");
            let _ = self.db.index_subtitle_text_for_work(work_id, None, &corpus);
            downloaded_count += 1;
        }

        self.db.with_conn(|conn| crate::services::library::auto_pair_subtitles_in_conn(conn, work_id))?;
        Ok(downloaded_count)
    }

    /// Automatically downloads and caches an online subtitle attachment into `cache_dir/subtitles`
    /// if its `absolute_path` is not yet populated on disk.
    pub async fn ensure_online_subtitle_cached(&self, attachment_id: &str) -> AppResult<String> {
        let row: Option<(
            String,
            String,
            Option<String>,
            Option<String>,
            Option<String>,
            Option<String>,
            Option<String>,
        )> = self.db.with_conn(|conn| {
            conn.query_row(
                "SELECT work_id, title, relative_path, absolute_path, provider, source_work_id, remote_file_id
                 FROM attachments WHERE id = ?1",
                params![attachment_id],
                |r| {
                    Ok((
                        r.get(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                        r.get(6)?,
                    ))
                },
            )
            .optional()
            .map_err(Into::into)
        })?;

        let (work_id, title, rel_path, abs_path, provider, source_work_id, remote_file_id) =
            row.ok_or_else(|| AppError::new(ErrorCode::SourceNotFound, "未找到字幕附件"))?;

        if let Some(ref p) = abs_path {
            if std::path::Path::new(p).is_file() {
                return Ok(p.clone());
            }
        }

        let Some(src_wid) = source_work_id.filter(|s| !s.trim().is_empty()) else {
            return Err(AppError::new(
                ErrorCode::SourceNotFound,
                "未找到本地字幕文件，且该附件缺少在线作品源信息",
            ));
        };

        let media_ref = ProviderMediaRef {
            provider: provider.unwrap_or_else(|| PROVIDER_ASMR_ONE.to_string()),
            source_work_id: src_wid,
            remote_file_id: remote_file_id.unwrap_or_default(),
            remote_relative_path: rel_path.unwrap_or_else(|| title.clone()),
        };

        let resolved = self
            .resolve_media(&media_ref, MediaPurpose::Download, false)
            .await?;
        let text_content = self.get_text_with_retry(&resolved.url).await?;

        let sub_dir = self.db.cache_dir.join("subtitles");
        let _ = std::fs::create_dir_all(&sub_dir);
        let local_file = sub_dir.join(subtitle_cache_name(&work_id, &media_ref.remote_file_id, &title));
        std::fs::write(&local_file, text_content.as_bytes())?;
        let abs_str = local_file
            .to_string_lossy()
            .trim_start_matches(r"\\?\")
            .to_string();

        let _ = self.db.with_conn(|conn| {
            conn.execute(
                "UPDATE attachments SET absolute_path = ?1, availability = 'available', attachment_type = 'subtitle' WHERE id = ?2",
                params![abs_str, attachment_id],
            )?;
            Ok(())
        });

        Ok(abs_str)
    }

    /// T304: Resolves fresh stream or download URL on demand from `ProviderMediaRef`.
    /// Never persists temporary daily URLs in the database.
    pub async fn resolve_media(
        &self,
        media_ref: &ProviderMediaRef,
        purpose: MediaPurpose,
        force_refresh: bool,
    ) -> AppResult<ResolvedMedia> {
        let base = self.api_base();
        let key = (
            format!("{}@{}", media_ref.provider, base),
            media_ref.source_work_id.clone(),
        );

        let nodes = if force_refresh { None } else { self.media_cache.write().get(&key) };

        let leaf_list = match nodes {
            Some(list) => list,
            None => {
                let tracks_url = format!("{}/api/tracks/{}?v=2", base, media_ref.source_work_id);
                let tracks_body = self.get_text_with_retry(&tracks_url).await?;
                let parsed = Arc::new(parse_tracks_v2_json(&media_ref.source_work_id, &tracks_body)?);
                self.media_cache
                    .write()
                    .insert(key, parsed.clone());
                parsed
            }
        };

        let matched = leaf_list
            .iter()
            .find(|n| n.remote_file_id == media_ref.remote_file_id)
            .or_else(|| {
                leaf_list
                    .iter()
                    .find(|n| n.relative_path == media_ref.remote_relative_path)
            })
            .ok_or_else(|| {
                AppError::new(
                    ErrorCode::SourceChanged,
                    format!(
                        "远端目录中未找到文件引用 {} ({})",
                        media_ref.remote_file_id, media_ref.remote_relative_path
                    ),
                )
            })?;

        let url = match purpose {
            MediaPurpose::Play => matched
                .stream_url
                .clone()
                .or_else(|| matched.download_url.clone()),
            MediaPurpose::Download => matched
                .download_url
                .clone()
                .or_else(|| matched.stream_url.clone()),
        }
        .ok_or_else(|| {
            AppError::new(
                ErrorCode::ProviderSchemaChanged,
                "远端节点缺少可用的媒体流/下载地址",
            )
        })?;

        Ok(ResolvedMedia {
            url,
            headers: Vec::new(),
            byte_size: matched.byte_size,
            expires_at: Some((Utc::now() + ChronoDuration::hours(6)).to_rfc3339()),
        })
    }

    pub async fn post_json_with_retry(&self, url: &str, payload: &Value) -> AppResult<String> {
        let client = self.build_client()?;
        let token = self.token_for_url(url);
        let mut last_err = None;

        for attempt in 0..2 {
            let mut req = client.post(url).json(payload);
            if let Some(ref t) = token {
                req = req.header(header::AUTHORIZATION, format!("Bearer {}", t));
            }

            match req.send().await {
                Ok(resp) => {
                    let status = resp.status();
                    if status.is_success() {
                        return resp.text().await.map_err(|e| {
                            AppError::new(
                                ErrorCode::NetworkUnavailable,
                                format!("读取响应内容失败: {}", e),
                            )
                        });
                    }
                    if status.is_server_error() && attempt < 1 {
                        tokio::time::sleep(Duration::from_millis(250)).await;
                        continue;
                    }
                    return Err(AppError::new(
                        ErrorCode::NetworkUnavailable,
                        format!("远端返回错误状态码: HTTP {}", status.as_u16()),
                    ));
                }
                Err(e) => {
                    last_err = Some(e);
                    if attempt < 1 {
                        tokio::time::sleep(Duration::from_millis(250)).await;
                        continue;
                    }
                }
            }
        }

        Err(AppError::new(
            ErrorCode::NetworkUnavailable,
            format!(
                "网络请求失败: {}",
                last_err
                    .map(|e| e.to_string())
                    .unwrap_or_else(|| "未知错误".into())
            ),
        ))
    }

    fn fill_default_cover_urls(base: &str, mut page_res: Page<ProviderWork>) -> Page<ProviderWork> {
        for item in &mut page_res.items {
            if item.cover_url.is_none() {
                item.cover_url = Some(format!(
                    "{}/api/cover/{}.jpg?type=main",
                    base, item.source_work_id
                ));
            }
        }
        page_res
    }

    /// T1119: Filters out NSFW works when `nsfw_enabled == false` (default OFF).
    fn apply_nsfw_filter(&self, mut page_res: Page<ProviderWork>) -> Page<ProviderWork> {
        if !self.nsfw_enabled() {
            let before = page_res.items.len();
            page_res.items.retain(|w| !w.nsfw);
            let removed = (before - page_res.items.len()) as u64;
            if removed > 0 && page_res.total_count >= removed {
                page_res.total_count -= removed;
            }
        }
        page_res
    }

    pub const ONLINE_PAGE_SIZE: usize = 12;
    const UPSTREAM_PAGE_SIZE: usize = 20;

    async fn fetch_single_upstream_browse_page(
        &self,
        up_page: u32,
        order: &str,
        sort: &str,
        subtitle_only: bool,
    ) -> AppResult<(Page<ProviderWork>, usize)> {
        let base = self.api_base();
        let sub_flag = if subtitle_only { 1 } else { 0 };
        let nsfw_allowed = self.nsfw_enabled();

        if order == "popular" {
            // In SFW mode (!nsfw_allowed), `/api/recommender/popular` on asmr.one is ~95% R18.
            // Query server-side `$age:general$` sorted by dl_count desc first so every page has full SFW items.
            if !nsfw_allowed {
                let sfw_url = format!(
                    "{}/api/search/%24age%3Ageneral%24?order=dl_count&sort=desc&page={}&subtitle={}",
                    base, up_page, sub_flag
                );
                if let Ok(body) = self.get_text_with_retry(&sfw_url).await {
                    if let Ok(parsed) = parse_works_page_json(&body, up_page) {
                        let raw_len = parsed.items.len();
                        if raw_len > 0 {
                            let filtered = self
                                .apply_nsfw_filter(Self::fill_default_cover_urls(&base, parsed));
                            if !filtered.items.is_empty() {
                                return Ok((filtered, raw_len));
                            }
                        }
                    }
                }
            }

            let pop_url = format!("{}/api/recommender/popular", base);
            let payload = serde_json::json!({
                "keyword": " ",
                "page": up_page,
                "subtitle": sub_flag,
                "localSubtitledWorks": [],
                "withPlaylistStatus": []
            });
            if let Ok(body) = self.post_json_with_retry(&pop_url, &payload).await {
                if let Ok(parsed) = parse_works_page_json(&body, up_page) {
                    let raw_len = parsed.items.len();
                    if raw_len > 0 {
                        let filtered =
                            self.apply_nsfw_filter(Self::fill_default_cover_urls(&base, parsed));
                        return Ok((filtered, raw_len));
                    }
                }
            }

            let fallback_url = format!(
                "{}/api/works?order=dl_count&sort=desc&page={}&subtitle={}",
                base, up_page, sub_flag
            );
            let body = self.get_text_with_retry(&fallback_url).await?;
            let parsed = parse_works_page_json(&body, up_page)?;
            let raw_len = parsed.items.len();
            return Ok((
                self.apply_nsfw_filter(Self::fill_default_cover_urls(&base, parsed)),
                raw_len,
            ));
        }

        if !nsfw_allowed {
            let sfw_url = format!(
                "{}/api/search/%24age%3Ageneral%24?order={}&sort={}&page={}&subtitle={}",
                base,
                urlencoding::encode(order),
                urlencoding::encode(sort),
                up_page,
                sub_flag
            );
            if let Ok(body) = self.get_text_with_retry(&sfw_url).await {
                if let Ok(parsed) = parse_works_page_json(&body, up_page) {
                    let raw_len = parsed.items.len();
                    if raw_len > 0 {
                        let filtered =
                            self.apply_nsfw_filter(Self::fill_default_cover_urls(&base, parsed));
                        if !filtered.items.is_empty() {
                            return Ok((filtered, raw_len));
                        }
                    }
                }
            }
        }

        let url = format!(
            "{}/api/works?order={}&sort={}&page={}&subtitle={}",
            base,
            urlencoding::encode(order),
            urlencoding::encode(sort),
            up_page,
            sub_flag
        );
        let body = self.get_text_with_retry(&url).await?;
        let parsed = parse_works_page_json(&body, up_page)?;
        let raw_len = parsed.items.len();
        Ok((
            self.apply_nsfw_filter(Self::fill_default_cover_urls(&base, parsed)),
            raw_len,
        ))
    }

    async fn fetch_single_upstream_search_page(
        &self,
        q: &str,
        up_page: u32,
        effective_order: &str,
        sort: &str,
        subtitle_only: bool,
    ) -> AppResult<(Page<ProviderWork>, usize)> {
        let base = self.api_base();
        let sub_flag = if subtitle_only { 1 } else { 0 };

        // Empty results and failures must never trigger a broader, unfiltered query.
        let q = if self.nsfw_enabled() { q.to_owned() } else { format!("{q} $age:general$") };
        let url = format!(
            "{}/api/search/{}?order={}&sort={}&page={}&subtitle={}",
            base,
            urlencoding::encode(&q),
            urlencoding::encode(effective_order),
            urlencoding::encode(sort),
            up_page,
            sub_flag
        );
        let body = self.get_text_with_retry(&url).await?;
        let parsed = parse_works_page_json(&body, up_page)?;
        let raw_len = parsed.items.len();
        Ok((
            self.apply_nsfw_filter(Self::fill_default_cover_urls(&base, parsed)),
            raw_len,
        ))
    }

    pub async fn browse_works(
        &self,
        page: u32,
        order: &str,
        sort: &str,
        subtitle_only: bool,
    ) -> AppResult<Page<ProviderWork>> {
        if order == "recommend" {
            return self.recommended_works("", page, subtitle_only).await;
        }
        let safe_page = page.max(1);
        let start_global = ((safe_page - 1) as usize) * Self::ONLINE_PAGE_SIZE;
        let first_up_page = ((start_global / Self::UPSTREAM_PAGE_SIZE) + 1) as u32;
        let skip_in_first = start_global % Self::UPSTREAM_PAGE_SIZE;
        let needed_total = skip_in_first + Self::ONLINE_PAGE_SIZE;

        let mut collected: Vec<ProviderWork> = Vec::with_capacity(needed_total + 8);
        let mut total_count: u64 = 0;

        for offset_page in 0..4u32 {
            let up_page = first_up_page + offset_page;
            match self
                .fetch_single_upstream_browse_page(up_page, order, sort, subtitle_only)
                .await
            {
                Ok((up_res, raw_len)) => {
                    total_count = total_count.max(up_res.total_count);
                    for item in up_res.items {
                        if !collected
                            .iter()
                            .any(|w| w.source_work_id == item.source_work_id)
                        {
                            collected.push(item);
                        }
                    }
                    if collected.len() >= needed_total || raw_len < Self::UPSTREAM_PAGE_SIZE {
                        break;
                    }
                }
                Err(e) => {
                    if offset_page == 0 {
                        return Err(e);
                    }
                    break;
                }
            }
        }

        let items: Vec<ProviderWork> = collected
            .into_iter()
            .skip(skip_in_first)
            .take(Self::ONLINE_PAGE_SIZE)
            .collect();

        Ok(Page {
            items,
            page: safe_page,
            page_size: Self::ONLINE_PAGE_SIZE as u32,
            total_count,
            recommendation_identity: None,
        })
    }

    pub async fn search_filtered_works(
        &self,
        keyword: &str,
        filters: &[OnlineFilter],
        page: u32,
        order: &str,
        sort: &str,
        subtitle_only: bool,
    ) -> AppResult<Page<ProviderWork>> {
        let query = build_filter_query(keyword, filters)?;
        if !self.nsfw_enabled() && filters.iter().any(|filter| filter.kind == filters::OnlineFilterKind::Age && !filter.exclude) {
            return Ok(Page { items: vec![], page: page.max(1), page_size: Self::ONLINE_PAGE_SIZE as u32, total_count: 0, recommendation_identity: None });
        }
        self.search_works(&query, page, order, sort, subtitle_only).await
    }

    pub async fn search_works(
        &self,
        keyword: &str,
        page: u32,
        order: &str,
        sort: &str,
        subtitle_only: bool,
    ) -> AppResult<Page<ProviderWork>> {
        let q = keyword.trim();
        if q.is_empty() {
            return self.browse_works(page, order, sort, subtitle_only).await;
        }
        if order == "recommend" {
            return self.recommended_works(q, page, subtitle_only).await;
        }
        let effective_order = if order == "popular" { "dl_count" } else { order };
        let safe_page = page.max(1);
        let start_global = ((safe_page - 1) as usize) * Self::ONLINE_PAGE_SIZE;
        let first_up_page = ((start_global / Self::UPSTREAM_PAGE_SIZE) + 1) as u32;
        let skip_in_first = start_global % Self::UPSTREAM_PAGE_SIZE;
        let needed_total = skip_in_first + Self::ONLINE_PAGE_SIZE;

        let mut collected: Vec<ProviderWork> = Vec::with_capacity(needed_total + 8);
        let mut total_count: u64 = 0;

        for offset_page in 0..4u32 {
            let up_page = first_up_page + offset_page;
            match self
                .fetch_single_upstream_search_page(q, up_page, effective_order, sort, subtitle_only)
                .await
            {
                Ok((up_res, raw_len)) => {
                    total_count = total_count.max(up_res.total_count);
                    for item in up_res.items {
                        if !collected
                            .iter()
                            .any(|w| w.source_work_id == item.source_work_id)
                        {
                            collected.push(item);
                        }
                    }
                    if collected.len() >= needed_total || raw_len < Self::UPSTREAM_PAGE_SIZE {
                        break;
                    }
                }
                // A 12-item client page may span two upstream pages. Do not report
                // a successful partial result when the second request failed.
                Err(e) => return Err(e),
            }
        }

        let items: Vec<ProviderWork> = collected
            .into_iter()
            .skip(skip_in_first)
            .take(Self::ONLINE_PAGE_SIZE)
            .collect();

        Ok(Page {
            items,
            page: safe_page,
            page_size: Self::ONLINE_PAGE_SIZE as u32,
            total_count,
            recommendation_identity: None,
        })
    }

    /// Ensures a work in SQLite has `online_provider` media sources attached (by fetching from `asmr.one`
    /// using its RJ code or `rj_or_id` if it currently only has local metadata), enabling direct download from Library.
    pub async fn ensure_work_online_tracks(
        &self,
        work_id: &str,
        rj_or_id: Option<&str>,
    ) -> AppResult<()> {
        let has_online_sources: bool = self.db.with_conn(|conn| {
            let found: Option<i64> = conn
                .query_row(
                    "SELECT 1 FROM media_sources ms
                     JOIN track_versions tv ON tv.id = ms.version_id
                     JOIN tracks t ON t.id = tv.track_id
                     WHERE t.work_id = ?1 AND ms.source_kind = 'online_provider'
                     LIMIT 1",
                    params![work_id],
                    |r| r.get(0),
                )
                .optional()?;
            Ok(found.is_some())
        })?;

        if has_online_sources {
            return Ok(());
        }

        let resolved_raw_id = self.library_work_input(work_id, rj_or_id)?;

        let (mut pwork, nodes, tracks_raw_json) = self.fetch_work_and_tree(&resolved_raw_id).await?;
        if let Some(cached_cover) = self
            .download_and_cache_cover(&pwork.source_work_id, pwork.cover_url.as_deref())
            .await
        {
            pwork.cover_url = Some(cached_cover);
        }

        let online_wid = self.upsert_online_work_in_db(&pwork, &nodes, &tracks_raw_json)?;
        if online_wid != work_id {
            let _ = self.db.associate_works(work_id, &online_wid);
        }
        Ok(())
    }

    /// Rehydrate all non-audio leaves from the saved tree, including works imported
    /// before generic attachments were supported. Playback never needs these files.
    pub async fn ensure_work_download_files(&self, work_id: &str, rj_or_id: Option<&str>) -> AppResult<()> {
        self.ensure_work_online_tracks(work_id, rj_or_id).await?;
        self.db.with_conn(|conn| {
            let rows: Vec<(String, String)> = {
                let mut stmt = conn.prepare("SELECT source_work_id,cached_tree_json FROM work_sources WHERE work_id=?1 AND provider=?2 AND cached_tree_json IS NOT NULL")?;
                let values = stmt.query_map(params![work_id,PROVIDER_ASMR_ONE], |r| Ok((r.get(0)?,r.get(1)?)))?;
                values.collect::<Result<_,_>>()?
            };
            let tx = conn.transaction()?;
            let now = Utc::now().to_rfc3339();
            for (remote_id, raw) in rows {
                for node in parse_tracks_v2_json(&remote_id, &raw)? {
                    if node.node_type != "audio" {
                        upsert_download_attachment(&tx,work_id,&remote_id,&node,&now)?;
                    }
                }
            }
            tx.commit()?;
            Ok(())
        })
    }

    /// Keep the existing command name. Store metadata never creates playable media.
    pub async fn sync_work_from_asmr_one(
        &self,
        work_id: &str,
        rj_or_id: Option<&str>,
        prefer_online_cover: bool,
    ) -> AppResult<WorkDetailDto> {
        let input = self.library_work_input(work_id, rj_or_id)?;
        self.refresh_metadata(work_id, &input, prefer_online_cover, MetadataRefresh::Manual).await?;
        self.db.get_work_detail(work_id)
    }

    pub(crate) async fn refresh_metadata(
        &self, work_id: &str, input: &str, prefer_online_cover: bool, refresh: MetadataRefresh,
    ) -> AppResult<()> {
        let automatic = refresh == MetadataRefresh::Import;
        let source = self.api_base();
        let lookup = async {
            let lookup = self.resolve_work_input(input).await?;
            self.fetch_work_info(&lookup).await
        }.await;
        let mut pwork = match lookup {
            Ok(work) => work,
            Err(e) if e.code == ErrorCode::SourceNotFound => {
                let Some(code) = dlsite::code(input) else { return Err(e) };
                let product = self.dlsite_product(&code).await?;
                if self.api_base() != source {
                    return Err(AppError::new(ErrorCode::InvalidInput, "来源已切换，请重试"));
                }
                return self.db.with_conn(|conn| {
                    conn.execute(
                        "UPDATE works SET rj_code=?2,title=?3,metadata_provider='dlsite',authors=?4,
                         circle_name=COALESCE(NULLIF(?5,''),circle_name),
                         voice_actors_json=COALESCE(NULLIF(?6,'[]'),voice_actors_json),
                         tags_json=COALESCE(NULLIF(?7,'[]'),tags_json),
                         metadata_cover_url=CASE WHEN ?9 IS NOT NULL AND (?8 OR COALESCE(cover_ref,'')='') THEN ?9 ELSE metadata_cover_url END,
                         cover_ref=CASE WHEN ?8 THEN COALESCE(?9,cover_ref) ELSE COALESCE(NULLIF(cover_ref,''),?9) END,
                         nsfw_detected=MAX(nsfw_detected,?10),description=COALESCE(NULLIF(?11,''),description),
                         updated_at=?12 WHERE id=?1 AND (?13=0 OR (rj_code=?2 AND metadata_provider=''))",
                        params![work_id,code,product.title,product.authors,product.circle,
                            Value::from(product.voices).to_string(),Value::from(product.tags).to_string(),
                            prefer_online_cover,product.cover,product.nsfw,product.description,
                            Utc::now().to_rfc3339(),automatic],
                    )?;
                    Ok(())
                });
            }
            Err(e) => return Err(e),
        };

        let cover_url = pwork.cover_url.clone().unwrap_or_else(||
            format!("{source}/api/cover/{}.jpg?type=main", pwork.source_work_id));
        if let Some(cached_cover) = self
            .download_and_cache_cover(&pwork.source_work_id, pwork.cover_url.as_deref())
            .await
        {
            if let Ok(mut v) = serde_json::from_str::<Value>(&pwork.raw_json) {
                if let Some(obj) = v.as_object_mut() {
                    obj.insert("cached_cover_path".into(), Value::String(cached_cover.clone()));
                }
                pwork.raw_json = v.to_string();
            }
            pwork.cover_url = Some(cached_cover);
        }

        let vas_json = serde_json::to_string(&pwork.voice_actors).unwrap_or_else(|_| "[]".into());
        let tags_json = serde_json::to_string(&pwork.tags).unwrap_or_else(|_| "[]".into());
        let now_str = Utc::now().to_rfc3339();
        let prefer_flag: i64 = if prefer_online_cover { 1 } else { 0 };

        if self.api_base() != source {
            return Err(AppError::new(ErrorCode::InvalidInput, "来源已切换，请重试"));
        }
        self.db.with_conn(|conn| {
            let tx = conn.transaction()?;
            let changed = tx.execute(
                "UPDATE works
                 SET rj_code = COALESCE(?1, rj_code),
                     circle_name = CASE WHEN ?2 != '' THEN ?2 ELSE circle_name END,
                     voice_actors_json = CASE WHEN ?3 != '[]' THEN ?3 ELSE voice_actors_json END,
                     tags_json = CASE WHEN ?4 != '[]' THEN ?4 ELSE tags_json END,
                     metadata_cover_url = CASE WHEN ?5 IS NOT NULL AND (?6=1 OR COALESCE(cover_ref,'')='') THEN ?15 ELSE metadata_cover_url END,
                     cover_ref = CASE WHEN ?6 = 1 THEN COALESCE(?5, cover_ref) ELSE COALESCE(NULLIF(cover_ref, ''), ?5) END,
                     updated_at = ?7, nsfw_detected = ?9, has_subtitle_metadata = ?10,
                     title = CASE WHEN TRIM(?11) != '' THEN ?11 ELSE title END,
                     description = CASE WHEN ?12 != '' THEN ?12 ELSE description END,
                     metadata_provider='asmr_one',authors=CASE WHEN rj_code=?1 THEN authors ELSE '' END
                 WHERE id = ?8 AND (?13=0 OR (rj_code=?14 AND (metadata_provider='' OR UPPER(TRIM(title))=UPPER(rj_code))))
                       AND (?16=0 OR NOT EXISTS(SELECT 1 FROM synced_imports WHERE id=?8))",
                params![
                    pwork.rj_code,
                    pwork.circle_name,
                    vas_json,
                    tags_json,
                    pwork.cover_url,
                    prefer_flag,
                    now_str,
                    work_id,
                    pwork.nsfw,
                    pwork.has_subtitle,
                    pwork.title,
                    serde_json::from_str::<Value>(&pwork.raw_json).ok().and_then(|v|v["description"].as_str().map(String::from)).unwrap_or_default(),
                    automatic, input, cover_url, refresh == MetadataRefresh::DeviceSync
                ],
            )?;
            if changed == 0 {
                return Ok(());
            }

            // If work_sources already belongs to this work, refresh its raw_metadata_json
            let existing_ws: Option<(String, String)> = tx
                .query_row(
                    "SELECT id, work_id FROM work_sources WHERE provider = ?1 AND source_work_id = ?2",
                    params![PROVIDER_ASMR_ONE, pwork.source_work_id],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;

            if let Some((ws_id, owner_wid)) = existing_ws {
                if owner_wid == work_id {
                    tx.execute(
                        "UPDATE work_sources SET raw_metadata_json = ?1, refreshed_at = ?2 WHERE id = ?3",
                        params![pwork.raw_json, now_str, ws_id],
                    )?;
                }
            }

            tx.commit()?;
            Ok(())
        })
    }

    /// Best-effort automatic metadata & cover enrichment for local works that have a store code
    /// but are missing a title, cover, voice actors (CV), or tags.
    pub async fn auto_enrich_local_works(&self, root: Option<&str>, notify: impl Fn()) -> usize {
        use futures_util::{stream, StreamExt};
        let _scan = self.import_metadata.lock().await;
        let candidates: Vec<(String, String)> = match self.db.with_conn(|conn| {
            let mut stmt = conn.prepare(
                "SELECT id, rj_code FROM works
                 WHERE rj_code IS NOT NULL AND rj_code != ''
                   AND (?1 IS NULL OR id IN (SELECT work_id FROM library_entries WHERE root_id=?1))
                   AND (metadata_provider='' OR UPPER(TRIM(title))=UPPER(rj_code))
                   AND (voice_actors_json = '[]' OR tags_json = '[]' OR cover_ref IS NULL OR circle_name = ''
                        OR TRIM(title) = '' OR UPPER(TRIM(title)) = UPPER(rj_code))
                 ORDER BY updated_at DESC",
            )?;
            let rows = stmt.query_map([root], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?;
            let mut out = Vec::new();
            for row in rows {
                out.push(row?);
            }
            Ok(out)
        }) {
            Ok(list) => list,
            Err(_) => return 0,
        };

        let mut jobs = stream::iter(candidates).map(|(wid, code)| async move {
            self.refresh_metadata(&wid, &code, true, MetadataRefresh::Import).await
        }).buffer_unordered(4);
        let mut enriched_count = 0;
        let mut pending = false;
        let mut last = std::time::Instant::now();
        while let Some(result) = jobs.next().await {
            if result.is_ok() {
                enriched_count += 1;
                pending = true;
                if enriched_count == 1 || last.elapsed() >= Duration::from_secs(2) {
                    notify();
                    pending = false;
                    last = std::time::Instant::now();
                }
            }
        }
        if pending { notify(); }
        enriched_count
    }
}

#[cfg(test)]
mod provider_tests {
    use super::*;
    use tempfile::tempdir;
    use wiremock::matchers::{method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    #[tokio::test]
    async fn subtitle_fetch_keeps_local_and_same_named_remote_files_separate() {
        let server = MockServer::start().await;
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db.clone());
        provider.set_api_base(&server.uri()).unwrap();
        db.with_conn(|conn| {
            conn.execute_batch(
                "INSERT INTO works(id,title,rj_code,created_at,updated_at) VALUES('w','Test','RJ012345','now','now');
                 INSERT INTO attachments(id,work_id,attachment_type,title,absolute_path,created_at)
                 VALUES('local','w','subtitle','01.lrc','original.lrc','now');"
            )?;
            Ok(())
        }).unwrap();
        let mut tree = Vec::new();
        for name in ["one", "two", "invalid"] {
            let content = if name == "invalid" { "no timeline".into() } else { format!("[00:01.00]{name}") };
            Mock::given(method("GET")).and(path(format!("/{name}")))
                .respond_with(ResponseTemplate::new(200).set_body_string(content))
                .mount(&server).await;
            tree.push(serde_json::json!({"type":"folder", "title":name, "children":[
                {"title":"01.lrc", "hash":name, "mediaDownloadUrl":format!("{}/{name}",server.uri())}
            ]}));
        }
        Mock::given(method("GET")).and(path("/api/tracks/12345"))
            .respond_with(ResponseTemplate::new(200).set_body_json(tree)).mount(&server).await;
        for _ in 0..2 {
            assert_eq!(provider.fetch_online_subtitles_for_work("w", None).await.unwrap(), 2);
            let files = db.get_work_detail("w").unwrap().attachments;
            assert_eq!(files.len(), 3);
            for file in files {
                let path = file.absolute_path.unwrap();
                if file.id == "local" {
                    assert_eq!(path, "original.lrc");
                } else {
                    let name = file.remote_file_id.unwrap();
                    assert_eq!(std::fs::read_to_string(path).unwrap(), format!("[00:01.00]{name}"));
                }
            }
        }
    }

    #[tokio::test]
    async fn detail_navigation_skips_slow_cover_and_reuses_only_complete_fresh_trees() {
        let server = MockServer::start().await;
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db.clone());
        provider.set_api_base(&server.uri()).unwrap();
        Mock::given(method("GET")).and(path("/api/workInfo/01705068"))
            .respond_with(ResponseTemplate::new(200).set_delay(Duration::from_millis(200)).set_body_string(
                include_str!("../../../tests/fixtures/provider/work_info_sample.json").replace("https://api.example.invalid", &server.uri())))
            .expect(3).mount(&server).await;
        Mock::given(method("GET")).and(path("/api/tracks/1705068"))
            .respond_with(ResponseTemplate::new(200).set_delay(Duration::from_millis(200)).set_body_string(
                include_str!("../../../tests/fixtures/provider/tracks_v2_sample.json")))
            .expect(3).mount(&server).await;
        Mock::given(method("GET")).and(path("/api/cover/1705068.jpg"))
            .respond_with(ResponseTemplate::new(200).set_delay(Duration::from_secs(2)).set_body_bytes(vec![1u8; 100]))
            .mount(&server).await;

        let start = std::time::Instant::now();
        let detail = tokio::time::timeout(Duration::from_millis(1500), provider.open_online_work_for_detail("RJ01705068"))
            .await.expect("artwork must not block detail navigation").unwrap();
        let cold = start.elapsed();
        assert!(!detail.tracks.is_empty());
        let start = std::time::Instant::now();
        let warm = provider.open_online_work_for_detail("1705068").await.unwrap();
        eprintln!("detail_navigation cold={cold:?}, warm={:?}, artwork_delay=2s", start.elapsed());
        assert_eq!(warm.id, detail.id);
        // A complete fresh tree is reusable; an expired or absent tree is not.
        db.with_conn(|conn| { conn.execute("UPDATE work_sources SET expires_at='2000-01-01T00:00:00Z' WHERE work_id=?1", [&detail.id])?; Ok(()) }).unwrap();
        assert_eq!(provider.open_online_work_for_detail("1705068").await.unwrap().id, detail.id);
        db.with_conn(|conn| { conn.execute("UPDATE work_sources SET cached_tree_json=NULL WHERE work_id=?1", [&detail.id])?; Ok(()) }).unwrap();
        assert_eq!(provider.open_online_work_for_detail("1705068").await.unwrap().id, detail.id);
        // A later cover choice must win over the delayed cache completion.
        db.with_conn(|conn| { conn.execute("UPDATE works SET cover_ref='user-cover.jpg' WHERE id=?1", [&detail.id])?; Ok(()) }).unwrap();
        tokio::time::sleep(Duration::from_millis(2400)).await;
        let cover: String = db.with_conn(|conn| Ok(conn.query_row("SELECT cover_ref FROM works WHERE id=?1", [&detail.id], |r| r.get(0))?)).unwrap();
        assert_eq!(cover, "user-cover.jpg");
        assert!(db.cache_dir.join("covers/asmr_1705068.jpg").exists());
    }

    #[tokio::test]
    async fn successive_requests_reuse_one_connection() {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            for _ in 0..2 {
                let mut header = Vec::new();
                while !header.ends_with(b"\r\n\r\n") {
                    let mut byte = [0];
                    stream.read_exact(&mut byte).expect("both requests must arrive on the same socket");
                    header.push(byte[0]);
                }
                stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok").unwrap();
            }
        });
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db);
        for _ in 0..2 {
            assert_eq!(tokio::time::timeout(Duration::from_secs(4), provider.get_text_with_retry(&url)).await.unwrap().unwrap(), "ok");
        }
        server.join().unwrap();
    }

    #[test]
    fn test_normalize_work_id_input() {
        assert_eq!(normalize_work_id_input("RJ01705068").unwrap(), "1705068");
        assert_eq!(normalize_work_id_input("rj01705068").unwrap(), "1705068");
        assert_eq!(normalize_work_id_input("01705068").unwrap(), "1705068");
        assert_eq!(normalize_work_id_input("1705068").unwrap(), "1705068");
        assert!(normalize_work_id_input("").is_err());
        assert!(normalize_work_id_input("RJ0000").is_err());
        assert!(normalize_work_id_input("RJ12AB").is_err());
        assert_eq!(work_info_request_id("1110085").unwrap(), "01110085");
        assert_eq!(work_info_request_id("299717").unwrap(), "299717");
        assert_eq!(work_info_request_id("100000041").unwrap(), "100000041");
    }

    #[tokio::test]
    async fn public_metadata_does_not_forward_selected_account_token() {
        let server = MockServer::start().await;
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db);
        provider.set_api_base(&server.uri()).unwrap();
        provider.account.write().credential = Some(SiteCredential { token: "fixture-primary-only".into(), name: None });
        Mock::given(method("GET")).and(path("/api/workInfo/001234"))
            .respond_with(ResponseTemplate::new(200).set_body_string("{}"))
            .expect(2).mount(&server).await;
        provider.metadata_at(&server.uri(), "001234", true).await.unwrap();
        provider.metadata_at(&server.uri(), "001234", false).await.unwrap();
        let requests = server.received_requests().await.unwrap();
        assert_eq!(requests[0].headers.get("authorization").unwrap(), "Bearer fixture-primary-only");
        assert!(!requests[1].headers.contains_key("authorization"));
    }

    #[test]
    fn test_parse_sanitized_fixtures_and_unknown_field_tolerance_t301() {
        let wi_str = include_str!("../../../tests/fixtures/provider/work_info_sample.json");
        let work = parse_work_info_json(wi_str).unwrap();
        assert_eq!(work.source_work_id, "1705068");
        assert_eq!(work.rj_code.as_deref(), Some("RJ01705068"));
        assert_eq!(work.circle_name, "サンプルサークル");
        assert_eq!(work.voice_actors, vec!["テスト声優"]);
        assert!(work.tags.contains(&"耳かき".to_string()));

        let tr_str = include_str!("../../../tests/fixtures/provider/tracks_v2_sample.json");
        let nodes = parse_tracks_v2_json("1705068", tr_str).unwrap();
        assert_eq!(nodes.len(), 6);
        let first_mp3 = &nodes[0];
        assert_eq!(first_mp3.node_type, "audio");
        assert_eq!(first_mp3.remote_file_id, "1705068/1944933");
        assert_eq!(first_mp3.logical_dir_path, "mp3");
        assert_eq!(first_mp3.format, "mp3");

        let wp_str = include_str!("../../../tests/fixtures/provider/works_page_sample.json");
        let page = parse_works_page_json(wp_str, 1).unwrap();
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.total_count, 1);
    }

    #[tokio::test]
    async fn test_provider_error_classification_r08() {
        let server = MockServer::start().await;
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db);
        provider.set_api_base(&server.uri()).unwrap();

        // 401 -> AuthRequired
        Mock::given(method("GET"))
            .and(path("/api/workInfo/001001"))
            .respond_with(ResponseTemplate::new(401))
            .mount(&server)
            .await;
        let err_401 = provider.open_online_work("1001").await.unwrap_err();
        assert_eq!(err_401.code, ErrorCode::AuthRequired);

        // 404 -> SourceNotFound
        Mock::given(method("GET"))
            .and(path("/api/workInfo/001004"))
            .respond_with(ResponseTemplate::new(404))
            .mount(&server)
            .await;
        let err_404 = provider.open_online_work("1004").await.unwrap_err();
        assert_eq!(err_404.code, ErrorCode::SourceNotFound);

        // 429 -> RateLimited
        Mock::given(method("GET"))
            .and(path("/api/workInfo/001029"))
            .respond_with(ResponseTemplate::new(429).insert_header("Retry-After", "1"))
            .mount(&server)
            .await;
        let err_429 = provider.open_online_work("1029").await.unwrap_err();
        assert_eq!(err_429.code, ErrorCode::RateLimited);

        // Invalid JSON schema -> ProviderSchemaChanged
        Mock::given(method("GET"))
            .and(path("/api/workInfo/001050"))
            .respond_with(ResponseTemplate::new(200).set_body_string("{\"unexpected\":true}"))
            .mount(&server)
            .await;
        let err_schema = provider.open_online_work("1050").await.unwrap_err();
        assert_eq!(err_schema.code, ErrorCode::ProviderSchemaChanged);
    }

    #[tokio::test]
    async fn imported_metadata_survives_rescan_stale_source_restart_and_missing_artwork() {
        use crate::services::library::LibraryService;
        let server = MockServer::start().await;
        let temp = tempdir().unwrap();
        let data = temp.path().join("d");
        let cache = temp.path().join("c");
        let root = temp.path().join("RJ01705068");
        std::fs::create_dir(&root).unwrap();
        let audio = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../tests/fixtures/audio/中文 日本語 スペース テスト_01.mp3");
        std::fs::copy(audio, root.join("01.mp3")).unwrap();
        std::fs::write(root.join("cover.jpg"), [1u8; 128]).unwrap();
        let db = Database::open_and_migrate(&data, &cache).unwrap();
        let library = LibraryService::new(db.clone());
        library.scan_and_import(&root.to_string_lossy(), "single_work", None).unwrap();
        let id = db.list_works("all", None).unwrap()[0].id.clone();
        let provider = AsmrOneProvider::new(db.clone());
        provider.set_api_base(&server.uri()).unwrap();
        let raw = include_str!("../../../tests/fixtures/provider/work_info_sample.json")
            .replace("https://api.example.invalid", &server.uri());
        let info: Value = serde_json::from_str(&raw).unwrap();
        let expected_title = info["title"].as_str().unwrap();
        let expected_url = info["mainCoverUrl"].as_str().unwrap();
        Mock::given(method("GET")).and(path("/api/workInfo/01705068"))
            .respond_with(ResponseTemplate::new(200).set_body_string(raw))
            .mount(&server).await;
        Mock::given(method("GET")).and(path("/api/cover/1705068.jpg"))
            .respond_with(ResponseTemplate::new(200).set_body_bytes(vec![2u8; 128]))
            .mount(&server).await;
        let synced = provider.sync_work_from_asmr_one(&id, None, true).await.unwrap();
        assert_eq!(synced.title, expected_title);
        assert!(synced.cover_ref.as_deref().unwrap().starts_with("data:image/"));
        assert!(synced.online_sources.is_empty());
        let version = &synced.tracks[0].versions[0].id;
        db.save_playback_position(version, 1500, false, true).unwrap();
        db.add_bookmark(version, 1000, "test").unwrap();
        db.with_conn(|conn| {
            conn.execute("INSERT INTO work_sources(id,work_id,provider,source_work_id,raw_metadata_json,refreshed_at)
                VALUES('legacy',?1,'asmr_one','1705068',?2,'now')",
                params![id, r#"{"title":"旧在线作品","mainCoverUrl":"https://example.invalid/stale.jpg"}"#])?;
            Ok(())
        }).unwrap();
        library.scan_and_import(&root.to_string_lossy(), "single_work", None).unwrap();
        assert_eq!(provider.auto_enrich_local_works(None, || {}).await, 0);
        let card = &db.list_works("all", None).unwrap()[0];
        assert_eq!(card.title, expected_title);
        assert_eq!(card.cover_ref, synced.cover_ref);
        assert_eq!(card.source_work_id.as_deref(), Some("1705068"));
        assert_eq!(db.get_work_smtc_metadata(&id).unwrap().0, expected_title);
        assert_eq!(db.list_bookmarks(Some(&id), None).unwrap()[0].work_title, expected_title);
        drop(library);
        drop(provider);
        drop(db);
        std::fs::remove_file(cache.join("covers/asmr_1705068.jpg")).unwrap();
        let reopened = Database::open_and_migrate(&data, &cache).unwrap();
        let detail = reopened.get_work_detail(&id).unwrap();
        assert_eq!(detail.title, expected_title);
        assert_eq!(detail.cover_ref.as_deref(), Some(expected_url));
        assert_eq!(detail.tracks[0].versions[0].id, *version);
        assert_eq!(detail.last_position_ms, Some(1500));
        assert_eq!(reopened.list_works("all", None).unwrap()[0].cover_ref, detail.cover_ref);
        assert_eq!(reopened.get_work_smtc_metadata(&id).unwrap().4, detail.cover_ref);
        reopened.set_work_override(&id, "title", "set", Some("我的作品")).unwrap();
        assert_eq!(reopened.get_work_detail(&id).unwrap().title, "我的作品");
    }

    #[tokio::test]
    async fn test_sync_work_from_asmr_one_and_auto_enrich_local_works() {
        let server = MockServer::start().await;
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db.clone());
        provider.set_api_base(&server.uri()).unwrap();

        let wi_str = include_str!("../../../tests/fixtures/provider/work_info_sample.json")
            .replace("https://api.example.invalid", &server.uri())
            .replace("\"nsfw\": false", "\"nsfw\": true");
        Mock::given(method("GET"))
            .and(path("/api/workInfo/01705068"))
            .respond_with(ResponseTemplate::new(200).set_body_string(wi_str))
            .mount(&server)
            .await;

        let fake_jpg = vec![0xFFu8, 0xD8, 0xFF, 0xE0, 0x00, 0x10, b'J', b'F', b'I', b'F']
            .into_iter()
            .chain(std::iter::repeat(0x42u8).take(128))
            .collect::<Vec<u8>>();
        Mock::given(method("GET"))
            .and(path("/api/cover/1705068.jpg"))
            .respond_with(ResponseTemplate::new(200).set_body_bytes(fake_jpg))
            .mount(&server)
            .await;

        db.with_conn(|conn| {
            conn.execute(
                "INSERT INTO works (id, title, rj_code, circle_name, voice_actors_json, tags_json, cover_ref, created_at, updated_at)
                 VALUES ('w_local', 'RJ01705068 本地作品', 'RJ01705068', '', '[]', '[]', NULL, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')",
                [],
            )?;
            Ok(())
        })
        .unwrap();

        let enriched = provider.auto_enrich_local_works(None, || {}).await;
        assert_eq!(enriched, 1);

        let detail = db.get_work_detail("w_local").unwrap();
        assert!(detail.nsfw && detail.has_subtitle);
        let expected_title = serde_json::from_str::<Value>(include_str!("../../../tests/fixtures/provider/work_info_sample.json")).unwrap()["title"].as_str().unwrap().to_owned();
        assert_eq!(detail.title, expected_title);
        // Repair earlier imports whose other metadata was already enriched.
        db.with_conn(|conn| { conn.execute("UPDATE works SET title=rj_code, cover_ref='old-local-cover.jpg' WHERE id='w_local'", [])?; Ok(()) }).unwrap();
        assert_eq!(provider.auto_enrich_local_works(None, || {}).await, 1);
        assert_eq!(db.get_work_detail("w_local").unwrap().title, expected_title);
        assert_eq!(db.get_work_detail("w_local").unwrap().cover_ref, detail.cover_ref);
        db.set_work_override("w_local", "title", "set", Some("用户自定义标题")).unwrap();
        db.set_work_override("w_local", "cover_ref", "set", Some("https://example.invalid/custom-cover.jpg")).unwrap();
        let custom = provider.sync_work_from_asmr_one("w_local", None, true).await.unwrap();
        assert_eq!(custom.title, "用户自定义标题");
        assert_eq!(custom.cover_ref.as_deref(), Some("https://example.invalid/custom-cover.jpg"));
        db.reset_work_override("w_local", "title").unwrap();
        db.reset_work_override("w_local", "cover_ref").unwrap();
        db.set_work_override("w_local", "nsfw", "set", Some("false")).unwrap();
        let refreshed = provider.sync_work_from_asmr_one("w_local", None, false).await.unwrap();
        assert!(!refreshed.nsfw, "sync must preserve the user's explicit age rating");
        db.reset_work_override("w_local", "nsfw").unwrap();
        assert!(db.get_work_detail("w_local").unwrap().nsfw);
        assert_eq!(detail.circle_name, "サンプルサークル");
        assert_eq!(detail.voice_actors, vec!["テスト声優"]);
        assert!(detail.tags.contains(&"耳かき".to_string()));
        assert!(
            detail
                .cover_ref
                .as_deref()
                .unwrap_or("")
                .starts_with("data:image/jpeg;base64,"),
            "Cached asmr.one cover should be resolved as data URL for WebView2"
        );
    }

    #[tokio::test]
    async fn test_browse_popular_works_and_fallback() {
        let server = MockServer::start().await;
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db);
        provider.set_api_base(&server.uri()).unwrap();

        let wp_str = include_str!("../../../tests/fixtures/provider/works_page_sample.json");
        Mock::given(method("POST"))
            .and(path("/api/recommender/popular"))
            .respond_with(ResponseTemplate::new(200).set_body_string(wp_str))
            .mount(&server)
            .await;

        let page = provider
            .browse_works(1, "popular", "desc", false)
            .await
            .unwrap();
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].rj_code.as_deref(), Some("RJ01705068"));
        assert!(page.items[0]
            .cover_url
            .as_deref()
            .unwrap_or("")
            .contains("/api/cover/1705068.jpg"));
    }

    #[tokio::test]
    async fn test_nsfw_filter_defaults_to_false_and_toggles_t1119_r39() {
        let server = MockServer::start().await;
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db);
        provider.set_api_base(&server.uri()).unwrap();

        assert!(
            !provider.nsfw_enabled(),
            "NSFW setting must default to OFF (false)"
        );

        let mixed_page_json = serde_json::json!({
            "works": [
                {
                    "id": 100001,
                    "title": "全年齢 癒やし耳かき作品",
                    "name": "健全サークル",
                    "nsfw": false,
                    "vas": [{"name": "CV_A"}],
                    "tags": [{"name": "耳かき"}],
                    "source_id": "RJ01000001"
                },
                {
                    "id": 100002,
                    "title": "R18 大人向けオトナ作品",
                    "name": "大人サークル",
                    "nsfw": true,
                    "vas": [{"name": "CV_B"}],
                    "tags": [{"name": "R18"}],
                    "source_id": "RJ01000002"
                }
            ],
            "pagination": {
                "currentPage": 1,
                "pageSize": 20,
                "totalCount": 2
            }
        })
        .to_string();

        Mock::given(method("POST"))
            .and(path("/api/recommender/popular"))
            .respond_with(ResponseTemplate::new(200).set_body_string(mixed_page_json))
            .mount(&server)
            .await;

        // 1. Default OFF (false) -> NSFW work must be filtered out!
        let page_filtered = provider
            .browse_works(1, "popular", "desc", false)
            .await
            .unwrap();
        assert_eq!(page_filtered.items.len(), 1);
        assert_eq!(page_filtered.items[0].rj_code.as_deref(), Some("RJ01000001"));
        assert!(!page_filtered.items[0].nsfw);
        assert_eq!(page_filtered.total_count, 1);

        // 2. Enable NSFW -> both works must be returned!
        provider.set_nsfw_enabled(true).unwrap();
        assert!(provider.nsfw_enabled());
        let page_unfiltered = provider
            .browse_works(1, "popular", "desc", false)
            .await
            .unwrap();
        assert_eq!(page_unfiltered.items.len(), 2);
        assert_eq!(page_unfiltered.total_count, 2);
        assert!(page_unfiltered.items.iter().any(|w| w.nsfw));
    }
}
