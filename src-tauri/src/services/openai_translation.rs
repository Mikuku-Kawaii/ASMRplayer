//! OpenAI Responses API. The connection check lists models without sending subtitles.
use super::*;
use serde_json::{json, Value};
use std::collections::BTreeSet;

const API: &str = "https://api.openai.com/v1";

// The models endpoint has no structured-output capability flag. Offer likely
// candidates only, and let the API report availability for this project.
pub(super) fn is_text_model(name: &str) -> bool {
    if name.len() > 128
        || !name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_.".contains(&b))
    {
        return false;
    }
    let family = name
        .strip_prefix("gpt-")
        .and_then(|suffix| suffix.split('-').next());
    let text = family.is_some_and(|version| {
        version == "4o"
            || version.starts_with("4.")
            || version
                .split('.')
                .next()
                .and_then(|n| n.parse::<u32>().ok())
                .is_some_and(|n| n >= 5)
    }) || matches!(name.split('-').next(), Some("o3" | "o4"));
    text && name != "gpt-4o-2024-05-13"
        && !name.split('-').any(|part| {
            matches!(
                part,
                "audio"
                    | "realtime"
                    | "image"
                    | "tts"
                    | "transcribe"
                    | "search"
                    | "codex"
                    | "research"
                    | "chat"
                    | "instruct"
                    | "embedding"
                    | "moderation"
            )
        })
}

fn blocked() -> AppError {
    super::cloud_translation::blocked("OpenAI")
}

fn api_error(status: u16, data: &Value) -> AppError {
    let code = data["error"]["code"].as_str().unwrap_or_default();
    match (status, code) {
        (_, "content_filter" | "content_policy_violation" | "safety_violation") => blocked(),
        (401 | 403, _) | (_, "invalid_api_key") => AppError::new(
            ErrorCode::AuthRequired,
            "OpenAI 拒绝访问，请检查 API Key 和项目权限",
        ),
        (404, _) | (_, "model_not_found") => invalid("OpenAI 模型不可用，请重新检测连接并选择模型"),
        (_, "insufficient_quota") => AppError::new(
            ErrorCode::RateLimited,
            "OpenAI API 额度不足，请检查项目预算和余额",
        ),
        (429, _) | (_, "rate_limit_exceeded") => {
            AppError::new(ErrorCode::RateLimited, "OpenAI 请求过于频繁，请稍后重试")
        }
        (_, "context_length_exceeded") => {
            invalid("字幕超出 OpenAI 模型的上下文长度，请关闭全文校对或换用更长上下文的模型")
        }
        (400 | 422, _) => {
            invalid("OpenAI 请求无效，请选择支持结构化输出的文本模型并检查单次输出上限")
        }
        (200..=299, _) => invalid("OpenAI 未完成翻译，请稍后重试"),
        _ => AppError::new(
            ErrorCode::NetworkUnavailable,
            format!("OpenAI 返回 HTTP {status}，请检查服务状态"),
        ),
    }
}

async fn read_response(response: reqwest::Response) -> AppResult<Value> {
    let status = response.status();
    // Never propagate raw server messages, request contents, or echoed keys.
    let data = response.json::<Value>().await.unwrap_or_default();
    if !status.is_success() || !data["error"].is_null() {
        return Err(api_error(status.as_u16(), &data));
    }
    if !data.is_object() {
        return Err(invalid("无法读取 OpenAI 响应，请检查服务状态"));
    }
    Ok(data)
}

fn response_content(data: &Value) -> AppResult<String> {
    match data["incomplete_details"]["reason"].as_str() {
        Some("content_filter") => return Err(blocked()),
        Some("max_output_tokens") => {
            return Err(invalid(
                "OpenAI 输出被截断，请提高单次输出上限后重试增量翻译",
            ))
        }
        _ => {}
    }
    let mut content = String::new();
    for item in data["output"].as_array().into_iter().flatten() {
        if item["type"] != "message" || item["role"] != "assistant" {
            continue;
        }
        for part in item["content"].as_array().into_iter().flatten() {
            match part["type"].as_str() {
                Some("refusal") => return Err(blocked()),
                Some("output_text") => content.push_str(part["text"].as_str().unwrap_or_default()),
                _ => {}
            }
        }
        if item["status"].as_str().is_some_and(|s| s != "completed") {
            return Err(invalid("OpenAI 返回了未完成的译文，请重试"));
        }
    }
    if data["status"] != "completed" || content.trim().is_empty() {
        return Err(invalid("OpenAI 未返回完整译文，请检查模型及单次输出上限"));
    }
    super::cloud_translation::check_generated("OpenAI", &content)?;
    Ok(content)
}

impl RecognitionService {
    pub(super) fn openai_key(&self) -> AppResult<String> {
        #[cfg(test)]
        if self.openai_test_endpoint.is_some() {
            return Ok("mock-openai-only".into());
        }
        self.key(CloudProvider::OpenAI)?.ok_or_else(|| {
            AppError::new(
                ErrorCode::AuthRequired,
                "请在设置 → 字幕翻译中保存 OpenAI API Key",
            )
        })
    }

    fn openai_api(&self) -> AppResult<(reqwest::Client, &str)> {
        let builder = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(20));
        #[cfg(test)]
        if let Some(url) = &self.openai_test_endpoint {
            return Ok((builder.no_proxy().build().map_err(network_error)?, url));
        }
        Ok((builder.build().map_err(network_error)?, API))
    }

    pub async fn check_openai(&self) -> AppResult<Vec<AvailableModel>> {
        let (client, url) = self.openai_api()?;
        let response = client
            .get(format!("{url}/models"))
            .bearer_auth(self.openai_key()?)
            .timeout(Duration::from_secs(20))
            .send()
            .await
            .map_err(network_error)?;
        let page = read_response(response).await?;
        let names: BTreeSet<_> = page["data"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|model| model["id"].as_str())
            .filter(|id| is_text_model(id))
            .collect();
        if names.is_empty() {
            return Err(invalid("OpenAI 未返回可用的文本模型，请检查项目权限"));
        }
        Ok(names
            .into_iter()
            .map(|name| AvailableModel {
                name: name.into(),
                size: None,
            })
            .collect())
    }

    pub(super) async fn openai_generate(
        &self,
        settings: &RecognitionSettings,
        instruction: &str,
        user: &str,
        schema: &Value,
    ) -> AppResult<String> {
        if settings.translation_provider != "openai" || !is_text_model(&settings.openai_model) {
            return Err(invalid("请先选择并保存 OpenAI 文本模型"));
        }
        let (client, url) = self.openai_api()?;
        let response = client.post(format!("{url}/responses"))
            .bearer_auth(self.openai_key()?).timeout(Duration::from_secs(180))
            .json(&json!({
                "model": settings.openai_model,
                "instructions": instruction, "input": user, "store": false,
                "max_output_tokens": settings.translation_options.max_tokens,
                "text":{"format":{"type":"json_schema","name":"subtitle_batch","strict":true,"schema":schema}}
            }))
            .send().await.map_err(network_error)?;
        response_content(&read_response(response).await?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::{
        matchers::{header, method, path},
        Mock, MockServer, ResponseTemplate,
    };

    fn service(server: &MockServer) -> (tempfile::TempDir, RecognitionService) {
        let temp = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&temp.path().join("data"), &temp.path().join("cache"))
            .unwrap();
        let mut svc = RecognitionService::new(db, temp.path().into(), "test.openai");
        svc.openai_test_endpoint = Some(format!("{}/v1", server.uri()));
        (temp, svc)
    }

    #[test]
    fn model_selection_and_cache_are_provider_specific() {
        use crate::services::subtitle_preferences::translation_key;
        let mut settings: RecognitionSettings =
            serde_json::from_str(r#"{"translationProvider":"gemini","geminiModel":"gemini-test"}"#)
                .unwrap();
        assert!(settings.openai_model.is_empty());
        let old = translation_key(&settings);
        settings.openai_model = "gpt-4.1-mini".into();
        assert_eq!(old, translation_key(&settings));
        settings.translation_provider = "openai".into();
        let key = translation_key(&settings);
        assert_ne!(key, old);
        settings.translation_options.temperature = 1.5;
        settings.translation_options.deepseek_thinking = "on".into();
        settings.gemini_model = "gemini-next".into();
        assert_eq!(key, translation_key(&settings));
        settings.openai_model = "gpt-5-mini".into();
        assert_ne!(key, translation_key(&settings));
        for bad in [
            "gpt-4o-realtime-preview",
            "gpt-4o-mini-transcribe",
            "text-embedding-3-small",
            "gpt-5/image",
            "gpt-5?key=x",
            "gpt-4",
            "other",
        ] {
            settings.openai_model = bad.into();
            assert!(validate_settings(settings.clone()).is_err());
        }
    }

    #[tokio::test]
    async fn list_only_sends_a_bearer_and_filters_non_text_models() {
        let server = MockServer::start().await;
        let (_tmp, svc) = service(&server);
        Mock::given(method("GET"))
            .and(path("/v1/models"))
            .and(header("authorization", "Bearer mock-openai-only"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"data":[
                {"id":"gpt-5-mini"},{"id":"gpt-4o-mini"},{"id":"gpt-4o-mini"},
                {"id":"gpt-image-1"},{"id":"gpt-4o-mini-tts"},{"id":"whisper-1"}
            ]})))
            .expect(1)
            .mount(&server)
            .await;
        let models = svc.check_openai().await.unwrap();
        assert_eq!(
            models.iter().map(|m| m.name.as_str()).collect::<Vec<_>>(),
            ["gpt-4o-mini", "gpt-5-mini"]
        );
        let calls = server.received_requests().await.unwrap();
        assert_eq!(calls.len(), 1);
        assert!(calls[0].body.is_empty() && calls[0].url.query().is_none());
        assert!(!calls[0].headers.contains_key("x-goog-api-key"));
    }

    #[tokio::test]
    async fn does_not_follow_redirects_or_echo_server_errors() {
        let server = MockServer::start().await;
        let (_tmp, svc) = service(&server);
        Mock::given(method("GET"))
            .and(path("/v1/models"))
            .respond_with(
                ResponseTemplate::new(307)
                    .insert_header("Location", format!("{}/other", server.uri())),
            )
            .mount(&server)
            .await;
        assert!(svc.check_openai().await.is_err());
        assert_eq!(server.received_requests().await.unwrap().len(), 1);
        for (status, code, kind) in [
            (401, "invalid_api_key", ErrorCode::AuthRequired),
            (429, "insufficient_quota", ErrorCode::RateLimited),
            (
                400,
                "content_policy_violation",
                ErrorCode::TranslationBlocked,
            ),
        ] {
            let err = api_error(
                status,
                &json!({"error":{"code":code,"message":"private data"}}),
            );
            assert_eq!(err.code, kind);
            assert!(!err.message.contains("private data"));
        }
    }

    #[test]
    fn incomplete_and_refused_answers_never_become_subtitles() {
        for (reason, blocked) in [("max_output_tokens", false), ("content_filter", true)] {
            let data = json!({"status":"incomplete","incomplete_details":{"reason":reason}});
            let err = response_content(&data).unwrap_err();
            assert_eq!(err.code == ErrorCode::TranslationBlocked, blocked);
        }
        for part in [
            json!({"type":"refusal","refusal":"private data"}),
            json!({"type":"output_text","text":"I cannot translate this."}),
        ] {
            let err=response_content(&json!({"status":"completed","output":[{"type":"message","role":"assistant","content":[part]}]})).unwrap_err();
            assert_eq!(err.code, ErrorCode::TranslationBlocked);
            assert!(!err.message.contains("private data"));
        }
    }
}
