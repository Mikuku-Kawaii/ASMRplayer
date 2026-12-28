//! Store metadata for imported works. A store code is never an audio source ID.
use super::*;
use crate::services::library::extract_work_code;

pub(super) fn code(raw: &str) -> Option<String> {
    let code = raw.trim().to_ascii_uppercase();
    (extract_work_code(&code).as_ref() == Some(&code) && code[2..].bytes().any(|n| n != b'0'))
        .then_some(code)
}

fn names(values: &Value) -> Vec<String> {
    let mut names = Vec::new();
    for value in values.as_array().into_iter().flatten() {
        if let Some(name) = value["name"]
            .as_str()
            .or_else(|| value.as_str())
            .map(str::trim)
        {
            if !name.is_empty() && !names.iter().any(|n| n == name) {
                names.push(name.to_owned());
            }
        }
    }
    names
}

fn image_url(value: &Value) -> Option<String> {
    let raw = value.as_str()?.trim();
    let url = if raw.starts_with("//") {
        format!("https:{raw}")
    } else {
        raw.to_string()
    };
    let parsed = url::Url::parse(&url).ok()?;
    (parsed.scheme() == "https"
        && parsed.username().is_empty()
        && parsed.password().is_none()
        && matches!(parsed.host_str(), Some("img.dlsite.jp" | "img.dlsite.com")))
    .then_some(url)
}

pub(super) struct Product {
    pub title: String,
    pub circle: String,
    pub authors: String,
    pub voices: Vec<String>,
    pub tags: Vec<String>,
    pub cover: Option<String>,
    pub nsfw: bool,
    pub description: String,
}

fn parse(data: &[u8], code: &str) -> AppResult<Product> {
    let invalid = || {
        AppError::new(
            ErrorCode::ProviderSchemaChanged,
            "DLsite 返回的作品资料无效",
        )
    };
    let rows: Vec<Value> = serde_json::from_slice(data).map_err(|_| invalid())?;
    let row = rows
        .iter()
        .find(|item| {
            item["workno"]
                .as_str()
                .or_else(|| item["product_id"].as_str())
                == Some(code)
                && item["product_id"].as_str().is_none_or(|id| id == code)
        })
        .ok_or_else(|| {
            AppError::new(
                ErrorCode::SourceNotFound,
                "ASMR.one 和 DLsite 均未找到该作品编号",
            )
        })?;
    let title = row["work_name"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(invalid)?;
    let credits = row.get("creaters").unwrap_or(&row["creators"]);
    let mut authors = names(&credits["created_by"]);
    if authors.is_empty() {
        authors = names(&credits["scenario_by"]);
    }
    let mut tags = names(&row["genres"]);
    if tags.is_empty() {
        tags = names(&row["genres_replaced"]);
    }
    let age = row["age_category_string"]
        .as_str()
        .unwrap_or_default()
        .to_ascii_lowercase();
    Ok(Product {
        title: title.to_owned(),
        circle: row["maker_name"]
            .as_str()
            .unwrap_or_default()
            .trim()
            .to_owned(),
        authors: authors.join("、"),
        voices: names(&credits["voice_by"]),
        tags,
        cover: image_url(&row["image_main"]["url"])
            .or_else(|| image_url(&row["image_thum"]["url"])),
        nsfw: matches!(age.as_str(), "adult" | "r18" | "r-18"),
        description: row["intro_s"]
            .as_str()
            .unwrap_or_default()
            .trim()
            .to_owned(),
    })
}

impl AsmrOneProvider {
    pub(super) async fn dlsite_product(&self, code: &str) -> AppResult<Product> {
        // Tests use only the loopback fixture server. No site account headers
        // or cookies are forwarded to the store.
        #[cfg(test)]
        let base = self.api_base();
        #[cfg(not(test))]
        let base = "https://www.dlsite.com";
        let network = |_| AppError::new(ErrorCode::NetworkUnavailable, "无法读取 DLsite 作品资料");
        let mut response = self
            .build_client()?
            .get(format!("{base}/maniax/api/=/product.json"))
            .query(&[("workno", code), ("locale", "ja_JP")])
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(network)?;
        if response.status() == StatusCode::NOT_FOUND {
            return Err(AppError::new(
                ErrorCode::SourceNotFound,
                "ASMR.one 和 DLsite 均未找到该作品编号",
            ));
        }
        response.error_for_status_ref().map_err(network)?;
        let mut body = Vec::new();
        while let Some(chunk) = response.chunk().await.map_err(network)? {
            if body.len() + chunk.len() > 2 * 1024 * 1024 {
                return Err(AppError::new(
                    ErrorCode::ProviderSchemaChanged,
                    "DLsite 作品资料过大",
                ));
            }
            body.extend_from_slice(&chunk);
        }
        parse(&body, code)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use wiremock::{
        matchers::{method, path, query_param},
        Mock, MockServer, ResponseTemplate,
    };

    #[tokio::test]
    async fn fallback_by_exact_code_after_a_miss_keeps_local_identity_and_overrides() {
        let server = MockServer::start().await;
        let dir = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
        let provider = AsmrOneProvider::new(db.clone());
        provider.set_api_base(&server.uri()).unwrap();
        db.with_conn(|c| {
            c.execute_batch("INSERT INTO works(id,title,rj_code,created_at,updated_at) VALUES('w','本地','RJ01000002','now','now');
                INSERT INTO tracks(id,work_id,title,sort_key,created_at) VALUES('t','w','雨','1','now');
                INSERT INTO track_versions(id,track_id,created_at) VALUES('v','t','now');")?;
            Ok(())
        }).unwrap();
        db.save_playback_position("v", 4200, false, true).unwrap();
        db.set_work_override("w", "title", "set", Some("我的标题"))
            .unwrap();
        Mock::given(method("GET"))
            .and(path("/api/workInfo/01000002"))
            .respond_with(ResponseTemplate::new(404))
            .expect(1)
            .mount(&server)
            .await;
        Mock::given(method("GET")).and(path("/maniax/api/=/product.json")).and(query_param("workno","RJ01000002"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!([
                {"workno":"VJ01000002","work_name":"其他作品"},
                {"workno":"RJ01000002","work_name":"霧の庭","maker_name":"庭園","age_category_string":"adult",
                "creaters":{"created_by":[{"name":"作者甲"}],"voice_by":[{"name":"声優乙"}]},
                "genres":[{"name":"ASMR"},"雨","雨"],"image_main":{"url":"//img.dlsite.jp/cover.jpg"}}
            ]))).expect(1).mount(&server).await;
        let detail = provider
            .sync_work_from_asmr_one("w", None, false)
            .await
            .unwrap();
        assert_eq!(detail.title, "我的标题");
        assert_eq!(detail.authors, "作者甲");
        assert_eq!(detail.circle_name, "庭園");
        assert_eq!(detail.voice_actors, vec!["声優乙"]);
        assert_eq!(detail.tags, vec!["ASMR", "雨"]);
        assert!(detail.nsfw && detail.online_sources.is_empty());
        assert_eq!(
            detail.cover_ref.as_deref(),
            Some("https://img.dlsite.jp/cover.jpg")
        );
        assert_eq!(detail.tracks[0].versions[0].position_ms, 4200);
        db.reset_work_override("w", "title").unwrap();
        assert_eq!(db.get_work_detail("w").unwrap().title, "霧の庭");
        assert_eq!(provider.auto_enrich_local_works(None, || {}).await, 0);
        assert!(server
            .received_requests()
            .await
            .unwrap()
            .iter()
            .all(|r| !r.headers.contains_key("authorization")));
    }

    #[test]
    fn unverified_ids_or_foreign_covers_are_not_used() {
        assert_eq!(code(" bj000001 ").as_deref(), Some("BJ000001"));
        for raw in ["123456", "VJ000000", "RJ123456/path"] {
            assert!(code(raw).is_none());
        }
        assert!(parse(
            br#"[{"workno":"VJ123456","work_name":"Other"}]"#,
            "RJ123456"
        )
        .is_err());
        assert!(image_url(&json!("https://img.dlsite.jp.example.org/cover.jpg")).is_none());
    }
}
