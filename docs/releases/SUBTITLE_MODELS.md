# Windows 字幕识别与云端翻译

## 怎么选

- **Haas-ja-v1.5** 是默认引擎。使用 CPU 逐字识别日语，每次听取最长 20 秒的音频，再根据模型给出的时间分句。长片段仅对靠近边界的台词做上下文复核。
- **Kotoba-Whisper v2.0** 支持日语和自动判断，可使用词库提示。已选用 Kotoba 的用户会保留当前选择。
- 升级后，原来选择其他引擎的用户默认切换到 Haas。如果只安装了 Kotoba，则优先沿用 Kotoba。已有字幕、词库和翻译设置保留。
- **私密台本** 建议使用本机 Ollama，并检查自动翻译的开关和当前服务。不同本地模型的翻译质量与拒答行为也有差别。

## 断句和翻译设置

Haas 会结合标点、日语语尾和停顿分句。句中换气时尽量保留上下文，较长的台词优先在逗号或实际停顿处分开。Haas 和 Kotoba 在同一次识别中遇到跨窗口的半句时，会检查时间和前后用词再决定是否接起来。切换版本不会重排已有字幕。

在「设置 → 字幕翻译 → 翻译参数」中，手动翻译时可以同时校对原文。请先完成整轨识别。自动翻译不做全文校对。翻译提示词和单次输出上限由所有服务共用，温度由 Ollama 和明确关闭思考的 DeepSeek 共用。Gemini 和 OpenAI 只显示本程序会传给它们的参数。「恢复默认值」只重置当前显示的生成参数，保留提示词和校对开关。点击「保存翻译设置」并确认后生效。

## 安装 Haas 并对比用时

1. 打开 Windows 端「设置 → 字幕识别 → 识别模型管理」。在「Haas-ja-v1.5 · INT8 · CPU」下点击「下载模型与运行库」。下载约 688 MiB，建议预留 2 GiB 临时空间。安装、检测和删除只针对 Haas 自己的目录。
2. 安装完成后点击「检测模型」。回到「识别参数」，选择「Haas-ja-v1.5 · 日语 · CPU」，点击「保存字幕偏好」。下载本身不会切换已选的引擎。
3. 选一条未做过人工校对的测试音轨，手动启动识别。字幕面板和任务中心会显示本次识别用时，计入模型加载、音频解码、识别与复核。多轨任务显示整个批次的总用时，自动预读和翻译任务不计入。
4. 记录结果后再换引擎。增量识别会跳过已完成的片段。要完整比较同一轨，需使用「重新识别」，并保持复识上下文、中文参考等设置一致。**重新识别会清除原有识别进度、原文修正和自动译文**，请先备份需要保留的字幕。外部字幕文件保留。

安装阶段从 [Haas-ja-v1.5 ONNX 模型仓库](https://huggingface.co/third-intelligence/Haas-ja-v1.5-ONNX)、[Haas-ASR 官方仓库](https://github.com/third-intelligence/Haas-ASR/tree/e8764a8b01a3db66b1260eb43b424c3a3536828a/ondevice/common)、Python 和 PyPI 下载固定版本并校验文件。识别在本机执行，开启云端自动翻译会另行发送字幕文字。

## 日语识别的速度与准确率

### 本机速度

2026-12-24 在 Windows、Core i7-12650H 上使用 CPU 测试。取 [Google FLEURS](https://huggingface.co/datasets/google/fleurs) 日语测试集前 11 条完整朗读，在内存拼成 121.98 秒的 16 kHz 单声道音频。每轮使用相同的六段 20 秒音频及 1.98 秒尾段。没有使用个人音频。

首段时间从启动识别进程算到首个 20 秒片段返回。连续识别时间在模型预热后重新计算整段音频。速度倍数为音频时长除以连续识别时间，超过 1 倍表示该轮推理能跟上正常播放。

| 本机模型 | 轮数 | 首段中位数（范围） | 连续识别中位数（范围） | 按连续中位数折算 |
| --- | ---: | ---: | ---: | ---: |
| Haas-ja-v1.5 INT8 | 6 | 9.25 秒（4.13–13.96） | 17.63 秒（4.39–50.24） | 6.92 倍 |
| Kotoba-Whisper v2.0 INT8 | 3 | 38.55 秒（25.31–101.09） | 153.56 秒（125.88–214.23） | 0.79 倍 |

部分轮次与下载、编译或测试重叠。Kotoba 在这三轮 CPU 测试中均慢于实时播放。Haas 每轮都没有为 1.98 秒尾段输出文字，Kotoba 有输出，尚未核对此处是否有可辨认的人声。

Kotoba 使用项目的 Faster-Whisper 工作进程、4 个 CPU 线程及宽度为 5 的束搜索。Haas 使用[官方 ONNX 实现](https://github.com/third-intelligence/Haas-ASR/blob/e8764a8b01a3db66b1260eb43b424c3a3536828a/ondevice/onnx/README.md)、[INT8 权重](https://huggingface.co/third-intelligence/Haas-ja-v1.5-ONNX/tree/c456bae7792f550169e40c6141ce311f112795c7)、4 个线程和逐字模式。各模型采用各自的运行配置。

这些时间不含播放器解码、语音切分、疑似片段复识、复核和翻译。后台负载、低声片段占比和音效都会影响实际等待时间。尚未测 CUDA 加速，也没有按短样本外推整轨完成时间。

### 公开耳语评测

[Haas 作者发布的分项结果](https://raw.githubusercontent.com/third-intelligence/Haas-ASR/e8764a8b01a3db66b1260eb43b424c3a3536828a/assets/v1.5_cer_table.png) 中，[asr-ja-bench](https://huggingface.co/datasets/third-intelligence/asr-ja-bench) 的 JVS whisper 分项使用日语耳语朗读。严格字符错误率越低越好。

| 公开评测模型 | 字符错误率 |
| --- | ---: |
| Haas-ja-v1.5 | 4.85% |
| Whisper large-v3 | 6.98% |
| Whisper large-v3 turbo | 7.02% |
| Qwen3-ASR 1.7B | 7.86% |
| Kotoba-Whisper v2.0 | 7.93% |

Haas 比 Kotoba 低 3.08 个百分点。公开分数也不能直接代表本机 INT8 版本在双耳 ASMR 上的表现。实际试听时，建议检查轻声短应答的漏字、呼吸和摩擦声误识、长停顿后的时间轴，以及跳播后首句的等待时间。

## 使用 OpenAI

1. 在「设置 → 字幕翻译」中选「OpenAI」。只想手动测试时，请先关闭「自动翻译」。
2. 输入 OpenAI API Key，点击「保存密钥」并确认。密钥单独保存在 Windows 凭据管理器中。保存密钥不会切换服务。
3. 点击「检测 OpenAI 连接」。播放器只请求当前项目的[模型列表](https://developers.openai.com/api/reference/resources/models/methods/list/)，按名称筛选文本模型，不发送字幕。检测成功不能保证列表中的每个模型都支持翻译请求。
4. 选择支持 [Responses API 结构化输出](https://developers.openai.com/api/docs/guides/structured-outputs?api-mode=responses) 的模型，点击「保存翻译设置」并确认。

翻译时会向 OpenAI 发送字幕文字、上下文、匹配的词条和翻译提示词。手动校对还会发送整轨或分段原文及中文参考。音频留在本机。请求设置 `store: false`，请勿据此推断服务不会保留任何数据。启用自动翻译后，播放时可能立即调用 API 并产生费用。

遇到明确拒译或内容拦截时，播放器会停止当前任务，标记「OpenAI 拒译」，保留原文和此前已完成的批次，不自动换服务。遇到输出截断时，可提高「单次输出上限」后选择「增量翻译」。本地模拟测试覆盖了正常翻译、校对、拒译和截断，未测量实际拒译率。

## 使用 Gemini

1. 在「设置 → 字幕翻译」中把「翻译服务」切换为「Gemini」。
2. 输入自己的 Gemini API Key，点击「保存密钥」并确认。密钥独立存入 Windows 凭据管理器，和 DeepSeek 分开保存。
3. 点击「检测 Gemini 连接」。这一步仅读取模型列表，不会发送字幕，也不能证明某个模型能翻译指定内容。
4. 选择支持结构化文本输出的模型，点击「保存翻译设置」。如果开启了自动翻译，播放时可能立即调用服务。只想手动测试时，先关闭自动翻译。

识别继续在本机进行。翻译会把字幕文字、相关上下文、匹配的词条和全局提示词发给 Google，不会上传音频。手动开启全文校对后，每批还可能包含整轨或分段原文及中文参考，可能增加费用。请先核对 [Gemini API 服务条款](https://ai.google.dev/gemini-api/terms) 对年龄、用途、地区和数据处理的要求。免费服务下的输入和输出可能用于产品改进或由人工审核。

### NSFW 字幕会被拒译吗

[Google 使用政策](https://policies.google.com/terms/generative-ai/use-policy?hl=zh-CN) 限制以性刺激为目的的露骨色情内容。翻译没有普遍豁免。[Google 官方论坛的测试反馈](https://discuss.ai.google.dev/t/safety-settings-off-is-just-a-placebo-in-google-ai-studio-right-now/203030) 提到非露骨的恋爱文字可以翻译。[Gemini 安全设置](https://ai.google.dev/gemini-api/docs/safety-settings) 也说明部分保护始终生效。露骨台本存在整批拒译的风险，无法从这些资料推算具体拒译率。

播放器使用服务默认的安全设置。遇到明确拦截或识别到常见拒译措辞时，会停止当前任务，保留原文、人工修改和此前成功的批次，不自动切换服务。文字拒答的识别可能有遗漏或误判。密钥权限、配额不足、输出截断和格式错误会单独提示。

要继续补译，可先关闭自动翻译，切换到已准备好的本机 Ollama，保存设置后选择「增量翻译」。「重新翻译」会重新计算已有的自动译文。

本次使用模拟 API 验证了请求和错误处理，未使用真实密钥或向 Google 发送台本。没有测量真实拒译率。
