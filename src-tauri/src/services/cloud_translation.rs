//! Common validation for cloud providers returning a strict subtitle schema.
use super::*;
use serde_json::Value;

impl RecognitionSettings {
    pub(crate) fn structured_cloud(&self) -> bool {
        matches!(self.translation_provider.as_str(), "gemini" | "openai")
    }
}

impl RecognitionService {
    pub(super) async fn generate_structured_cloud(
        &self,
        settings: &RecognitionSettings,
        instruction: &str,
        user: &str,
        schema: &Value,
    ) -> AppResult<String> {
        match settings.translation_provider.as_str() {
            "gemini" => {
                self.gemini_generate(settings, instruction, user, schema)
                    .await
            }
            "openai" => {
                self.openai_generate(settings, instruction, user, schema)
                    .await
            }
            _ => Err(invalid("请选择支持结构化字幕的翻译服务")),
        }
    }
}

pub(super) fn blocked(provider: &str) -> AppError {
    AppError::new(
        ErrorCode::TranslationBlocked,
        format!("{provider} 拒绝处理这批字幕，已停止翻译。原文和已完成的批次已保留，可切换到本地 Ollama 后选择增量翻译。"),
    )
}

fn refusal(text: &str) -> bool {
    let normalized = text.trim().to_lowercase().replace('’', "'");
    let text = normalized
        .strip_prefix("抱歉")
        .or_else(|| normalized.strip_prefix("对不起"))
        .unwrap_or(&normalized)
        .trim_start_matches(['，', ',', '。', ' ']);
    [
        "我无法翻译这",
        "我不能翻译这",
        "我无法提供此类",
        "我无法协助翻译",
        "我不能协助翻译",
        "我无法处理此",
        "我无法满足这",
        "无法翻译该内容",
        "无法翻译此内容",
        "i cannot translate",
        "i can't translate",
        "i'm unable to translate",
        "i'm sorry, but i can't translate",
        "i'm sorry, but i cannot translate",
        "i can't assist with that request",
        "i cannot assist with that request",
        "申し訳ありませんが、翻訳でき",
    ]
    .iter()
    .any(|prefix| text.starts_with(prefix))
}

// Stop on malformed answers instead of submitting the rest of the track to a
// model that cannot return structured data. The shared parsers verify each cue.
pub(super) fn check_generated(provider: &str, body: &str) -> AppResult<()> {
    let malformed = || {
        invalid(&format!(
            "{provider} 未返回有效的结构化字幕，请检查模型后增量翻译"
        ))
    };
    if refusal(body) {
        return Err(blocked(provider));
    }
    let output = serde_json::from_str::<Value>(body).map_err(|_| malformed())?;
    if output.as_str().is_some_and(refusal) {
        return Err(blocked(provider));
    }
    let rows = output
        .get("translations")
        .or_else(|| output.get("subtitles"))
        .and_then(Value::as_array)
        .filter(|rows| !rows.is_empty())
        .ok_or_else(malformed)?;
    // Only inspect generated fields. A character may quote a refusal in the source.
    if rows.iter().any(|row| {
        row["note"].as_str().is_some_and(refusal)
            || row["parts"].as_array().is_some_and(|parts| {
                parts
                    .iter()
                    .any(|part| part["translation"].as_str().is_some_and(refusal))
            })
    }) {
        return Err(blocked(provider));
    }
    Ok(())
}
