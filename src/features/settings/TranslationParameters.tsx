import { SettingLabel } from "../../components/HelpHint";
import { Select } from "../../components/Select";
import { defaultTranslationOptions as defaults, type RecognitionSettingsDto, type TranslationOptions } from "../../lib/recognition";
import { SettingsDisclosure } from "./SettingsDisclosure";

type Props = {
  draft: RecognitionSettingsDto;
  disabled: boolean;
  change: (patch: Partial<RecognitionSettingsDto>) => void;
};

const providers = { ollama: "Ollama", deepseek: "DeepSeek", gemini: "Gemini", openai: "OpenAI" };
const thinkingOptions = [
  { value: "off", label: "关闭（更快）" },
  { value: "on", label: "开启" },
];
const ollamaOptions = [...thinkingOptions,
  { value: "low", label: "低" }, { value: "medium", label: "中" }, { value: "high", label: "高" },
];
const deepseekOptions = [{ value: "default", label: "跟随模型" }, ...thinkingOptions];

export function usesTemperature(draft: RecognitionSettingsDto) {
  return draft.translationProvider === "ollama" ||
    (draft.translationProvider === "deepseek" && draft.translationOptions?.deepseekThinking === "off");
}

export function parameterErrors({ temperature, maxTokens }: TranslationOptions) {
  return {
    temperature: !Number.isFinite(temperature) || temperature < 0 || temperature > 2,
    maxTokens: !Number.isInteger(maxTokens) || maxTokens < 512 || maxTokens > 16384,
  };
}

export function TranslationParameters({ draft, disabled, change }: Props) {
  const provider = draft.translationProvider;
  const local = provider === "ollama";
  const options = draft.translationOptions ?? defaults;
  const errors = parameterErrors(options);
  const update = (patch: Partial<TranslationOptions>) => change({ translationOptions: { ...options, ...patch } });
  const temperature = usesTemperature(draft);
  const supportsThinking = local || provider === "deepseek";
  const thinking = local ? "ollamaThinking" : "deepseekThinking";
  const reset = {
    maxTokens: defaults.maxTokens,
    ...(temperature && { temperature: defaults.temperature }),
    ...(supportsThinking && { [thinking]: defaults[thinking] }),
  };
  const changed = options.maxTokens !== defaults.maxTokens ||
    (temperature && options.temperature !== defaults.temperature) ||
    (supportsThinking && options[thinking] !== defaults[thinking]);
  const prompt = draft.deepseekPrompt ?? "";
  return <SettingsDisclosure title="翻译参数" description="原文校对、翻译提示词和生成参数" summary={providers[provider]}>
    <div className="translation-parameters">
      <div className="settings-row">
        <div className="settings-label-block">
          <SettingLabel htmlFor="full-text-review" label="手动翻译时校对原文"
            help="模型会参考整轨字幕，内容过长时分段校对。保留原有时间轴，可在字幕编辑器中查看和撤销校对。模型无法补回漏听的声音。" />
          <span className="settings-field-hint" id="review-hint">需先完成整轨识别。自动翻译不校对原文。
            {draft.fullTextReview && (local ? "校对会增加耗时和内存占用。" : "云端会收到更多字幕和中文参考，费用可能增加。")}
          </span>
        </div>
        <input id="full-text-review" aria-describedby="review-hint" type="checkbox" className="toggle-switch" role="switch"
          checked={draft.fullTextReview ?? false} disabled={disabled} onChange={e => change({ fullTextReview: e.target.checked })} />
      </div>
      <div className="translation-prompt">
        <div className="translation-parameter-header">
          <label htmlFor="deepseek-prompt">翻译提示词</label>
          <span className="settings-field-hint">{prompt.length} / 4000</span>
        </div>
        <textarea id="deepseek-prompt" className="input-text" rows={3} maxLength={4000} disabled={disabled}
          aria-describedby="translation-prompt-hint" value={prompt} placeholder="例如，保留日语称呼，其他台词用自然的中文口语。"
          onChange={e => change({ deepseekPrompt: e.target.value })} />
        <span className="settings-field-hint" id="translation-prompt-hint">所有翻译服务共用。留空使用默认规则，已有译文需重新翻译才会改变。</span>
      </div>
      <div className="translation-parameter-header">
        <strong>{providers[provider]} 生成参数</strong>
        <button type="button" className="btn btn-ghost btn-sm" disabled={disabled || !changed} onClick={() => update(reset)}>恢复默认值</button>
      </div>
      {supportsThinking && <div className="settings-row">
        <div className="settings-label-block">
          <SettingLabel htmlFor={provider + "-thinking"} label="思考模式"
            help={local ? "低、中、高只适用于支持思考强度的模型。不支持的选项可能被忽略或导致翻译失败。" : "跟随模型时由 DeepSeek 决定是否思考。开启思考可能增加耗时和费用。"} />
          <span className="settings-field-hint" id="thinking-hint">{local ? "开启后翻译更慢。强度档位需模型支持。" :
            temperature ? "已关闭思考，可调节温度。" : "关闭思考后才能调节温度。"}</span>
        </div>
        <Select id={provider + "-thinking"} disabled={disabled} aria-describedby="thinking-hint"
          value={options[thinking]} options={local ? ollamaOptions : deepseekOptions} onValueChange={value => update({ [thinking]: value })} />
      </div>}
      {temperature && <div className="settings-row">
        <div className="settings-label-block">
          <label htmlFor="translation-temperature">温度</label>
          <span className="settings-field-hint" id="temperature-hint" role={errors.temperature ? "alert" : undefined}>
            {errors.temperature ? "请输入 0 到 2 之间的数值。" : "数值越低，用词越稳定。Ollama 和 DeepSeek 共用，默认 0.2。"}
          </span>
        </div>
        <input id="translation-temperature" className="input-text" type="number" min={0} max={2} step="any" disabled={disabled}
          aria-invalid={errors.temperature} aria-describedby="temperature-hint" value={Number.isFinite(options.temperature) ? options.temperature : ""}
          onChange={e => update({ temperature: e.target.valueAsNumber })} />
      </div>}
      <div className="settings-row">
        <div className="settings-label-block">
          <SettingLabel htmlFor="translation-max-tokens" label="单次输出上限"
            help="所有服务共用。每次请求允许生成 512 至 16384 个 token，思考也可能占用额度。若译文被截断，可提高上限后重试。" />
          <span className="settings-field-hint" id="token-hint" role={errors.maxTokens ? "alert" : undefined}>
            {errors.maxTokens ? "请输入 512 到 16384 之间的整数。" : "所有服务共用，默认 2048 个 token。"}
          </span>
        </div>
        <input id="translation-max-tokens" className="input-text" type="number" min={512} max={16384} step={1} disabled={disabled}
          aria-invalid={errors.maxTokens} aria-describedby="token-hint" value={Number.isFinite(options.maxTokens) ? options.maxTokens : ""}
          onChange={e => update({ maxTokens: e.target.valueAsNumber })} />
      </div>
    </div>
  </SettingsDisclosure>;
}
