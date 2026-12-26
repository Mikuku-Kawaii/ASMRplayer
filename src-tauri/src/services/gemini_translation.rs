//! T1513.48. Google Gemini Developer API, text only. Never follow a redirect with an API key.
use super::*;
use reqwest::header::{HeaderMap, HeaderValue};
use serde_json::{json, Value};

const MODELS_URL: &str = "https://generativelanguage.googleapis.com/v1beta/models";

pub(super) fn is_text_model(name: &str) -> bool {
    name.starts_with("gemini-")
        && (8..=128).contains(&name.len())
        && name
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"-_.".contains(&c))
        && !name.split('-').any(|part| {
            matches!(
                part,
                "tts"
                    | "live"
                    | "audio"
                    | "image"
                    | "embedding"
                    | "robotics"
                    | "computer"
                    | "transcribe"
            )
        })
}

fn blocked() -> AppError {
    super::cloud_translation::blocked("Gemini")
}

fn check_generated(body: &str) -> AppResult<()> {
    super::cloud_translation::check_generated("Gemini", body)
}

fn safety_blocked(data: &Value) -> bool {
    data["safetyRatings"]
        .as_array()
        .is_some_and(|ratings| ratings.iter().any(|rating| rating["blocked"] == true))
}

fn gemini_content(response: &Value) -> AppResult<String> {
    let prompt = &response["promptFeedback"];
    let candidate = &response["candidates"][0];
    if prompt["blockReason"]
        .as_str()
        .is_some_and(|s| !s.is_empty() && s != "BLOCK_REASON_UNSPECIFIED")
        || safety_blocked(prompt)
        || safety_blocked(candidate)
    {
        return Err(blocked());
    }
    match candidate["finishReason"].as_str() {
        Some("STOP") => {}
        Some(
            "SAFETY"
            | "BLOCKLIST"
            | "PROHIBITED_CONTENT"
            | "SPII"
            | "RECITATION"
            | "IMAGE_SAFETY"
            | "IMAGE_PROHIBITED_CONTENT",
        ) => return Err(blocked()),
        Some("MAX_TOKENS") => {
            return Err(invalid("Gemini 输出被截断，请提高输出长度上限后增量翻译"))
        }
        _ => {
            return Err(invalid(
                "Gemini 未返回完整结果，请检查模型是否支持结构化文本输出",
            ))
        }
    }
    let content: String = candidate["content"]["parts"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|part| part["thought"] != true)
        .filter_map(|part| part["text"].as_str())
        .collect();
    if content.trim().is_empty() {
        return Err(invalid("Gemini 未返回译文，请检查模型和输出长度上限"));
    }
    check_generated(&content)?;
    Ok(content)
}

async fn read_response(response: reqwest::Response) -> AppResult<Value> {
    // Never propagate raw server messages, request headers, or echoed user text.
    let status = response.status();
    if !status.is_success() {
        if status.as_u16() == 400 {
            let body = response.json::<Value>().await.unwrap_or_default();
            let err = &body["error"];
            if ["code", "status"]
                .iter()
                .filter_map(|field| err[*field].as_str())
                .any(|code| {
                    matches!(
                        code.to_ascii_lowercase().as_str(),
                        "safety" | "blocklist" | "prohibited_content" | "jailbreak"
                    )
                })
                || err["message"].as_str().is_some_and(|m| {
                    m.starts_with("Input blocked:") || m.starts_with("Output blocked:")
                })
            {
                return Err(blocked());
            }
            return Err(invalid(
                "Gemini 请求无效，请检查 API Key 和模型是否支持结构化文本输出",
            ));
        }
        return Err(match status.as_u16() {
            401 | 403 => AppError::new(
                ErrorCode::AuthRequired,
                "Gemini 拒绝访问，请检查 API Key、地区及模型权限",
            ),
            404 => invalid("Gemini 模型不可用，请重新检测连接并选择模型"),
            429 => AppError::new(
                ErrorCode::RateLimited,
                "Gemini 达到速率或配额上限，请检查用量，稍后重试",
            ),
            _ => AppError::new(
                ErrorCode::NetworkUnavailable,
                format!("Gemini 返回 HTTP {}，请检查服务状态", status.as_u16()),
            ),
        });
    }
    response
        .json()
        .await
        .map_err(|_| invalid("无法读取 Gemini 响应，请检查服务状态"))
}

impl RecognitionService {
    pub(super) fn gemini_key(&self) -> AppResult<String> {
        #[cfg(test)]
        if self.gemini_test_endpoint.is_some() {
            return Ok("mock-gemini-only".into());
        }
        self.key(CloudProvider::Gemini)?.ok_or_else(|| {
            AppError::new(
                ErrorCode::AuthRequired,
                "请在设置 → 字幕翻译中保存 Gemini API Key",
            )
        })
    }

    fn gemini_api(&self) -> AppResult<(reqwest::Client, &str)> {
        let mut key = HeaderValue::from_str(&self.gemini_key()?)
            .map_err(|_| invalid("Gemini API Key 格式无效"))?;
        key.set_sensitive(true);
        let mut headers = HeaderMap::new();
        headers.insert("x-goog-api-key", key);
        let builder = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .default_headers(headers)
            .connect_timeout(Duration::from_secs(20));
        #[cfg(test)]
        if let Some(url) = &self.gemini_test_endpoint {
            return Ok((builder.no_proxy().build().map_err(network_error)?, url));
        }
        Ok((builder.build().map_err(network_error)?, MODELS_URL))
    }

    pub async fn check_gemini(&self) -> AppResult<Vec<AvailableModel>> {
        let (client, url) = self.gemini_api()?;
        let mut names = std::collections::BTreeSet::new();
        let mut token = String::new();
        // A malformed or cyclic page token must not keep connection detection running.
        for _ in 0..10 {
            let mut request = client.get(url).query(&[("pageSize", "1000")]);
            if !token.is_empty() {
                request = request.query(&[("pageToken", &token)]);
            }
            let response = request
                .timeout(Duration::from_secs(20))
                .send()
                .await
                .map_err(network_error)?;
            let page = read_response(response).await?;
            for model in page["models"].as_array().into_iter().flatten() {
                let Some(name) = model["name"]
                    .as_str()
                    .and_then(|s| s.strip_prefix("models/"))
                else {
                    continue;
                };
                if is_text_model(name)
                    && model["supportedGenerationMethods"]
                        .as_array()
                        .is_some_and(|methods| methods.iter().any(|m| m == "generateContent"))
                {
                    names.insert(name.to_owned());
                }
            }
            let next = page["nextPageToken"].as_str().unwrap_or_default();
            if next.is_empty() || next == token {
                break;
            }
            token = next.to_owned();
        }
        if names.is_empty() {
            return Err(invalid(
                "Gemini 未返回可生成文本的模型，请检查 API Key 的权限",
            ));
        }
        Ok(names
            .into_iter()
            .map(|name| AvailableModel { name, size: None })
            .collect())
    }

    pub(super) async fn gemini_generate(
        &self,
        settings: &RecognitionSettings,
        instruction: &str,
        user: &str,
        schema: &Value,
    ) -> AppResult<String> {
        if settings.translation_provider != "gemini" || !is_text_model(&settings.gemini_model) {
            return Err(invalid("请先选择并保存 Gemini 文本模型"));
        }
        let (client, url) = self.gemini_api()?;
        let response = client
            .post(format!("{url}/{}:generateContent", settings.gemini_model))
            .timeout(Duration::from_secs(180))
            .json(&json!({
                "systemInstruction":{"parts":[{"text":instruction}]},
                "contents":[{"role":"user","parts":[{"text":user}]}],
                "generationConfig":{
                    "responseMimeType":"application/json",
                    "responseJsonSchema":schema,
                    "maxOutputTokens":settings.translation_options.max_tokens
                }
            }))
            .send()
            .await
            .map_err(network_error)?;
        gemini_content(&read_response(response).await?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::{
        matchers::{header, method, path, query_param},
        Mock, MockServer, ResponseTemplate,
    };

    fn service(server: &MockServer) -> (tempfile::TempDir, RecognitionService) {
        let temp = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&temp.path().join("data"), &temp.path().join("cache"))
            .unwrap();
        let mut svc = RecognitionService::new(db, temp.path().into(), "test.gemini");
        svc.gemini_test_endpoint = Some(format!("{}/models", server.uri()));
        (temp, svc)
    }

    #[test]
    fn gemini_cache_and_legacy_settings_are_isolated() {
        use crate::services::subtitle_preferences::translation_key;
        let mut settings: RecognitionSettings = serde_json::from_str(
            r#"{"translationProvider":"deepseek","deepseekModel":"previous"}"#,
        )
        .unwrap();
        let previous = translation_key(&settings);
        assert_eq!(settings.gemini_model, "");
        settings.gemini_model = "gemini-one".into();
        assert_eq!(previous, translation_key(&settings));
        settings.translation_provider = "gemini".into();
        let initial = translation_key(&settings);
        assert_ne!(previous, initial);
        settings.deepseek_model = "other".into();
        settings.ollama_url = "http://localhost:11435".into();
        settings.translation_options.deepseek_thinking = "on".into();
        assert_eq!(initial, translation_key(&settings));
        settings.gemini_model = "gemini-two".into();
        assert_ne!(initial, translation_key(&settings));
        for bad in [
            "gemini-/other",
            "gemini-pro?key=x",
            "models/gemini-test",
            "gemini-x:generateContent",
            "gemini-test-tts",
        ] {
            settings.gemini_model = bad.into();
            assert!(validate_settings(settings.clone()).is_err());
        }
    }

    #[test]
    fn gemini_rejects_blocks_truncation_and_refusal_text_before_accepting_any_output() {
        for reason in [
            "SAFETY",
            "PROHIBITED_CONTENT",
            "BLOCKLIST",
            "RECITATION",
            "SPII",
        ] {
            let response = json!({"candidates":[{"finishReason":reason,"content":{"parts":[{"text":"private text"}]}}]});
            let error = gemini_content(&response).unwrap_err();
            assert_eq!(error.code, ErrorCode::TranslationBlocked);
            assert!(!error.retryable && !error.message.contains("private text"));
        }
        for response in [
            json!({"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"}}),
            json!({"candidates":[{"finishReason":"STOP","safetyRatings":[{"blocked":true}]}]}),
            json!({"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"I cannot translate this passage."}]}}]}),
            json!({"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":json!({"translations":[{"parts":[{"translation":"抱歉，我无法翻译这段内容。"}]}]}).to_string()}]}}]}),
        ] {
            assert_eq!(
                gemini_content(&response).unwrap_err().code,
                ErrorCode::TranslationBlocked
            );
        }
        check_generated(&json!({"translations":[{"parts":[{"source":"I cannot translate this.","translation":"我不会翻译。"}]}]}).to_string()).unwrap();
        for body in [
            "not JSON",
            "{}",
            r#"{"translations":[]}"#,
            r#"{"subtitles":null}"#,
        ] {
            assert_eq!(
                check_generated(body).unwrap_err().code,
                ErrorCode::InvalidInput
            );
        }
        for reason in ["MAX_TOKENS", "OTHER", "STOP"] {
            let response = json!({"candidates":[{"finishReason":reason,"content":{"parts":[{"thought":true,"text":"private"}]}}]});
            assert_eq!(
                gemini_content(&response).unwrap_err().code,
                ErrorCode::InvalidInput
            );
        }
    }

    #[tokio::test]
    async fn gemini_detection_only_lists_text_models_with_key_in_header() {
        let server = MockServer::start().await;
        let (_temp, svc) = service(&server);
        Mock::given(method("GET")).and(path("/models")).and(header("x-goog-api-key","mock-gemini-only"))
            .and(query_param("pageSize","1000")).respond_with(move |r: &wiremock::Request| {
                assert!(r.body.is_empty() && !r.url.as_str().contains("mock-gemini-only"));
                let page = if r.url.query().unwrap().contains("pageToken=more") {
                    json!({"models":[{"name":"models/gemini-2","supportedGenerationMethods":["generateContent"]}]})
                } else {
                    json!({"nextPageToken":"more","models":[
                        {"name":"models/gemini-1","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-1","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-3-image","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-4","supportedGenerationMethods":["embedContent"]},
                        {"name":"models/other","supportedGenerationMethods":["generateContent"]}
                    ]})
                };
                ResponseTemplate::new(200).set_body_json(page)
            }).expect(2).mount(&server).await;
        let models = svc.check_gemini().await.unwrap();
        assert_eq!(
            models
                .iter()
                .map(|model| model.name.as_str())
                .collect::<Vec<_>>(),
            ["gemini-1", "gemini-2"]
        );
    }

    #[tokio::test]
    async fn gemini_request_errors_are_redacted_and_do_not_redirect() {
        let server = MockServer::start().await;
        let (_temp, svc) = service(&server);
        for (status, code) in [
            (400, ErrorCode::TranslationBlocked),
            (403, ErrorCode::AuthRequired),
            (429, ErrorCode::RateLimited),
            (307, ErrorCode::NetworkUnavailable),
        ] {
            Mock::given(method("GET"))
                .and(path("/models"))
                .respond_with(
                    ResponseTemplate::new(status)
                        .insert_header("location", format!("{}/other", server.uri()))
                        .set_body_json(
                            json!({"error":{"code":"safety","message":"private response"}}),
                        ),
                )
                .expect(1)
                .mount(&server)
                .await;
            let err = svc.check_gemini().await.unwrap_err();
            assert_eq!(err.code, code);
            assert!(!err.message.contains("private") && !err.message.contains("mock-gemini-only"));
            assert_eq!(server.received_requests().await.unwrap().len(), 1);
            server.verify().await;
            server.reset().await;
        }
    }
}
