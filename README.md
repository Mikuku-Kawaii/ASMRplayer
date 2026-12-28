<div align="center">

  <img src="public/desktop-brand-mark.svg" width="144" alt="ASMR Player Logo" />

  <h1>ASMR Player</h1>

  <p><strong>为音声收听而设计的 Windows &amp; Android 跨端播放器</strong></p>

  <p>
    在电脑上整理大容量音频库与台本，在手机上随时继续收听。<br />
    本地音频、在线作品、双语台本、专业音效与收听记录，都有自己的位置。
  </p>

  <p>
    <a href="https://github.com/Mikuku-Kawaii/ASMRplayer/releases/latest">
      <img src="https://img.shields.io/github/v/release/Mikuku-Kawaii/ASMRplayer?style=flat-square&label=Release&color=6366F1" alt="Latest Release" />
    </a>
    <a href="#下载与安装">
      <img src="https://img.shields.io/badge/Windows-x64-0078D6?style=flat-square&logo=windows&logoColor=white" alt="Windows x64" />
    </a>
    <a href="#下载与安装">
      <img src="https://img.shields.io/badge/Android-6.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 6.0+" />
    </a>
    <img src="https://img.shields.io/badge/Tauri%202-Rust%20%2B%20React-F97316?style=flat-square&logo=tauri&logoColor=white" alt="Tauri 2" />
    <img src="https://img.shields.io/badge/Compose-Kotlin%20%2B%20Media3-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin Jetpack Compose" />
    <a href="https://github.com/Mikuku-Kawaii/ASMRplayer/stargazers">
      <img src="https://img.shields.io/github/stars/Mikuku-Kawaii/ASMRplayer?style=flat-square&color=F59E0B" alt="GitHub Stars" />
    </a>
  </p>

  <p>
    <a href="https://github.com/Mikuku-Kawaii/ASMRplayer/releases/latest"><strong>下载最新版本</strong></a>
    &nbsp;·&nbsp;
    <a href="#界面预览">界面预览</a>
    &nbsp;·&nbsp;
    <a href="#核心特性">核心特性</a>
    &nbsp;·&nbsp;
    <a href="#跨设备同步">跨设备同步</a>
    &nbsp;·&nbsp;
    <a href="docs/releases/v26.12.27.md">更新说明</a>
    &nbsp;·&nbsp;
    <a href="https://github.com/Mikuku-Kawaii/ASMRplayer/issues">问题反馈</a>
  </p>

</div>

---

## 界面预览

**Windows** 适合整理大容量音频库、离线语音识别与沉浸听读；**Android** 将完整音频库、后台播放、小组件与双语台本带到随身设备。两端绑定同一存储服务后，即可自动同步作品资料、歌单与收听进度。

### Windows 桌面端

<table>
  <tr>
    <td align="center" width="50%">
      <img src="readme/PixPin_2026-11-12_20-25-46.png" alt="Windows 音频库" />
      <br />
      <sub><strong>音频库</strong> · 整理本地与在线作品</sub>
    </td>
    <td align="center" width="50%">
      <img src="readme/PixPin_2026-11-12_20-26-59.png" alt="Windows 沉浸台本" />
      <br />
      <sub><strong>沉浸台本</strong> · 跟随声音逐句阅读</sub>
    </td>
  </tr>
</table>

### Android 移动端

<table>
  <tr>
    <td align="center" width="33%">
      <img src="readme/Screenshot_2026-11-12-20-22-50-50_e34910c6bea77f.jpg" alt="Android 音频库" width="240" />
      <br />
      <sub><strong>音频库</strong> · 随时浏览与检索</sub>
    </td>
    <td align="center" width="33%">
      <img src="readme/Screenshot_2026-11-12-20-24-53-51_e34910c6bea77f.jpg" alt="Android 播放页" width="240" />
      <br />
      <sub><strong>播放页</strong> · 简洁控制与睡眠定时</sub>
    </td>
    <td align="center" width="33%">
      <img src="readme/Screenshot_2026-11-12-20-25-20-46_e34910c6bea77f.jpg" alt="Android 台本阅读" width="240" />
      <br />
      <sub><strong>双语台本</strong> · 点击封面展开与跳转</sub>
    </td>
  </tr>
</table>

---

## 核心特性

<table>
  <tr>
    <td width="33%" valign="top">
      <strong>音频库与在线聚合</strong><br /><br />
      支持本地目录导入与 <code>asmr.one</code> 在线浏览、账号登录、断点续传下载；通过喜欢、音轨收藏、歌单与时间笔记构建个人音频库。
    </td>
    <td width="33%" valign="top">
      <strong>双语台本与 AI 字幕</strong><br /><br />
      同步显示原文与译文台本，支持时间轴偏移与点击跳转。Windows 端提供多引擎本地语音识别与 Ollama / DeepSeek / Gemini / OpenAI 字幕翻译。
    </td>
    <td width="33%" valign="top">
      <strong>专业音效与睡前体验</strong><br /><br />
      内置参数均衡器、AutoEQ 耳机校准、峰值防炸耳限制器、A–B 区间循环、睡眠渐弱定时，以及 Windows 桌面灵动岛与 WASAPI 独占。
    </td>
  </tr>
</table>

### 双端能力一览

| 功能模块 | Windows 桌面端 | Android 移动端 |
| :--- | :---: | :---: |
| 本地目录导入、文件偏好自动匹配（效果音 / 格式） | ✅ | ✅ |
| 跨文件夹持续播放、按作品选择目录与调整顺序 | ✅ | ✅ |
| `asmr.one` 在线浏览、个人推荐登录、断点续传下载 | ✅（支持批量任务） | ✅（按作品管理） |
| 双语台本显示、时间与译文偏移、点击跳转 | ✅（含独立桌面歌词） | ✅（封面展开台本、跨应用悬浮字幕） |
| [多来源抓取字幕、自动抓取与 ZIP 字幕包导入](docs/releases/SUBTITLE_PACKS.md) | ✅ | ✅ |
| 本地日语识别（Haas / Kotoba）与翻译 | ✅ | — |
| 歌单、A–B 区间循环、睡眠定时 | ✅（含渐弱淡出、保存区间） | ✅ |
| 专业音效、AutoEQ 均衡器与耳机方案 | ✅（含峰值限制器、WASAPI 独占） | ✅（含峰值限制器） |
| 实时响度均衡、音轨响度统一、下一首预缓存 | ✅ | ✅ |
| 系统集成体验 | 桌面灵动岛、全局快捷键、SMTC | 后台播放、锁屏通知、桌面小组件 |
| 跨设备云同步（Gist / OneDrive / WebDAV / Supabase） | ✅ | ✅ |

---

## 功能详解

### 台本阅读、语音识别与翻译

- **双语台本跟随**：为音轨绑定原文与译文字幕后，播放页随进度高亮当前句子；支持独立调节整体时间与译文偏移，在完整台本或时间轴中点击任意句子即可跳转。
- **多形态展示**　Android 支持附件绑定、外部导入与封面展开台本。在「播放页 → 更多」开启「悬浮字幕」并授权后，切到其他应用也能看字幕，拖动可调整位置，长按可关闭。Windows 提供独立桌面歌词窗口，并可在桌面灵动岛中实时显示字幕。
- **[Windows 外部歌词](docs/releases/EXTERNAL_LYRICS.md)**　在「设置 → 桌面显示 → 外部歌词」开启同步，将系统媒体信息设为「完整展示」。可同时向本地歌词库提供 LRC，向桌面小组件和 OBS 提供当前句文本或透明网页，向插件提供本机 LRCLIB 查询、HTTP 和 WebSocket 消息。无需打开桌面浮窗。
  - 语言跟随桌面歌词。切至无字幕音轨、停止或开启隐私模式会清空当前输出。升级前使用旧版本机接口的用户也需要开启同步。
- **Windows 按需识别与翻译**：
  - **本地语音识别** 默认使用 `Haas-ja-v1.5`，按最长 20 秒的音频识别并分句。需要人名、术语提示时可选 `Kotoba-Whisper v2.0`。模型与运行库按需下载。手动识别时，可在任务中心查看进度和用时。
  - **字幕翻译与校对** 支持本地 `Ollama`、`DeepSeek API`、`Gemini API` 和 `OpenAI API`，可自定义翻译参数、术语词库与提示词。完成后可直接在字幕文档中编辑文本、执行时间同步与台本对齐。

> [!NOTE]
> 语音识别在本机运行。选择 DeepSeek、Gemini 或 OpenAI 后，翻译会把字幕、上下文及相关翻译偏好发送到对应服务，可能产生费用。私密内容建议使用本地 Ollama。详见 [Windows 识别速度与云端翻译说明](docs/releases/SUBTITLE_MODELS.md)。Android 端目前聚焦已有字幕的导入、绑定与双语阅读。

### 桌面灵动岛与日常播放

- **Windows 桌面灵动岛**：收起主窗口后仍可在桌面顶部查看当前曲目与实时字幕。展开后支持播放控制、切轨、进度拖拽、音量调节、作品操作与脱敏模式，与主窗口共享播放状态。
- **作品集与音轨歌单**：按整部作品整理作品集，或按指定版本保存音轨歌单；旧歌单可整理另存为作品集。两端均支持添加、排序和同步，移除队列或删除歌单不会影响本地原始音频文件。
- **官网收藏与歌单导入**：在 asmr.one 账号设置中预览并选择要导入的收藏和歌单，勾选的官网歌单按原名保存为作品集。
- **A–B 区间循环**：自由设定 A/B 节点反复收听精选片段，Windows 支持保存循环区间以便下次快速启用。
- **睡眠定时**：支持指定分钟后暂停或当前音轨播完后暂停，Windows 额外提供渐弱淡出时长，随时可取消。
- **WASAPI 独占输出（Windows）**：支持独占所选耳机或音频输出设备，减少系统混音干扰，随时切回共享模式。

### 在线浏览、下载管理与文件偏好

两端导入本地作品时会先显示扫描结果，再按识别出的 RJ、VJ 或 BJ 编号在后台查询 asmr.one。若查无此作品，会用完整编号向 DLsite 查询标题、社团、作者或脚本、声优、标签和封面，具体以来源提供的资料为准。DLsite 查询只发送作品编号和语言选项，不携带 asmr.one 登录信息，也不上传本地文件。已有作品可重新扫描目录或在作品详情里手动更新资料。

- **在线发现与个人推荐**　在 Windows「在线浏览」或 Android「发现」中选择「推荐作品」，可在推荐页或设置中登录 `asmr.one` 查看个人推荐。本站和 100、200、300 镜像共用本机登录，退出登录对四个官方镜像一起生效。自定义地址单独保存凭据。
- **按需下载与断点续传**：按目录或单文件选择下载音频、字幕与图片，支持暂停、继续与重试。未完成下载使用临时文件隔离，不会误入可播放列表；本地作品、在线来源与已下载文件围绕同一音轨统一管理，不割裂收听记录。

<details>
<summary><strong>展开查看：智能文件偏好匹配规则</strong></summary>

两端都可以在「设置 → 播放偏好」中分别指定 **有 / 无效果音** 和 **MP3 / WAV** 偏好，也可以留空。偏好保存在当前设备上。

- 双端优先展示正片目录，再依偏好匹配效果音与音频格式；
- 同等匹配条件下，优先选择上次未听完的目录，其余目录仍可随时手动切换；
- 兼容简体中文、繁体中文及 `SEあり` / `SEなし` 等常见目录命名，且不会将「无背景音乐」误判为「无效果音」。

在同一页选择「跨文件夹持续播放」。以下例子里，WAV 和 MP3 各有 8 轨本篇，另有 6 轨放在各自的录像子目录中。

| 模式 | 从作品开头播放时的范围 | 示例 |
| --- | --- | --- |
| 不持续（默认） | 只播当前目录 | 8 轨本篇 |
| 按偏好持续 | 按效果音和格式偏好选版本，保留后续章节和缺失轨，跳过试听、花絮和重复版本。可选包含特典 | 偏好 WAV 时，8 轨本篇接 6 轨录像，共 14 轨 |
| 全部持续 | 遍历作品中所有可播放的目录与版本 | WAV、MP3 各 14 轨，共 28 轨 |

父目录的音轨先于子目录。程序识别常见章节编号、序章、前后篇、终章和后日谈。没有可靠编号或章节提示时，保留来源或音频库的已有顺序。

在作品详情打开「播放顺序」，可以单独选模式、勾选目录、调整先后或恢复自动排序。Windows 可拖动手柄或点击上下箭头，Android 长按手柄拖动。每台设备按作品保存设置。修改在下次播放作品时生效，不会打断正在播放的队列。点某一轨可从该轨开始，之后按顺序继续。跨目录也使用[下一首预缓存与音轨响度统一](docs/releases/ANDROID_LOUDNESS.md)。

</details>

---

## 跨设备同步

在电脑上整理音频库、维护歌单，出门后打开手机即可无缝接续同一部作品与上次的收听进度。

<p align="center">
  <img src="readme/PixPin_2026-11-12_20-27-12.png" alt="Windows 跨设备同步页面" width="820" /><br />
  <sub><strong>跨设备同步</strong> · 存储服务选择、资料统计与待匹配项管理</sub>
</p>

| 同步类别 | 同步内容说明 |
| :--- | :--- |
| **作品与收藏** | 音频库作品目录、喜欢的作品、收藏音轨及对应作品元数据 |
| **歌单** | 作品集与音轨歌单的名称、成员、排列顺序及新增、删除记录；两端都升级后可同步作品集 |
| **收听记录** | 音轨播放进度、完播状态，以及带时间戳与笔记的标记 |
| **继续收听** | 检测到其他设备有较新进度且本机音源可用时提供接续入口，不打断当前播放 |

<details>
<summary><strong>展开查看：双端绑定步骤与匹配说明</strong></summary>

1. 在 Windows 与 Android 的「设置 → 跨设备同步」中选择**同一种**存储方式：**GitHub Gist**、**OneDrive**、**WebDAV** 或 **Supabase**。
2. 两端绑定同一账号或同一 WebDAV 路径，首次绑定会自动拉取并上传资料。
3. 后续可随时点击「立即同步」或启用后台自动同步；若出现并发冲突，可在同步页选择保留版本。

> [!IMPORTANT]
> 同步仅交换元数据与收听记录，**不会上传或传输本地音频文件**。在线音轨通过稳定来源信息自动匹配，本地音频通过文件指纹匹配；尚未匹配的记录会被保留，待目标设备导入对应音频后自动衔接。
>
> 更多细节请参阅 [跨设备同步说明](docs/releases/DEVICE_SYNC.md)。注：Supabase 新用户的注册确认邮件可能受当前邮件服务投递限制。

</details>

---

## 专业音效与耳机调音

从原声直通起步，也可针对不同作品、耳机与收听习惯精细打磨音色。Windows 提供专业音效抽屉，Android 在播放页内置常用预设与精细调音入口，双端均可保存自定义方案。

<table>
  <tr>
    <td align="center" width="50%">
      <img src="readme/windows-audio-effects.png" alt="Windows 专业音效界面" width="360" />
      <br />
      <sub><strong>Windows</strong> · 参数均衡器、音色预设与峰值限制器</sub>
    </td>
    <td align="center" width="50%">
      <img src="readme/android-audio-effects.jpg" alt="Android 音效抽屉" width="290" />
      <br />
      <sub><strong>Android</strong> · 快捷音色预设、响度均衡与精细调音</sub>
    </td>
  </tr>
</table>

| 平台 | 音效与调音亮点 |
| :--- | :--- |
| **Windows** | **预设与旁路对比**（原声直通、低频净化、柔和齿音等，支持按作品记忆）；**交互式参数均衡器**（支持导入 AutoEQ / Equalizer APO 配置）；**低频高通、齿音与空气感调节**；**峰值限制器**（可调阈值与前瞻时间，有效防炸耳）。 |
| **Android** | **6 种快捷音色**（自然音色、柔和人声、耳语细节、低频净化、温暖柔和、清晰轻语）+ 均衡器 / 声道 / AutoEQ 细调、**输出设备方案关联**。 |

两端的**响度均衡**会适当提升轻声、压低特别响的片段，尽量保留正常音量。极低电平不主动提升。**音轨响度统一**可单独开启，在线音轨用开头约 6 秒估算，无需先下载。两项可以一起使用，详见[响度与切歌说明](docs/releases/ANDROID_LOUDNESS.md)。

播放到最后 30 秒时，播放器会尝试提前缓存下一首在线音轨开头约 10 秒。短于 60 秒的音轨从过半开始。预缓存独立于音效开关，不会加入下载列表。实际时长受码率、文件格式和网络条件影响。

> [!TIP]
> 所有音效均支持一键开启或旁路对比；最终听感仍受系统音频链路、蓝牙编解码与耳机硬件特性影响。

---

## 下载与安装

前往 [GitHub Releases](https://github.com/Mikuku-Kawaii/ASMRplayer/releases/latest) 获取对应平台的最新安装包：

| 平台 | 推荐安装包 | 系统要求 | 安装方式 |
| :--- | :--- | :--- | :--- |
| **Windows** | `x64-setup.exe` / `.msi` | Windows x64 | 双击安装包，按向导完成安装 |
| **Android** | `universal.apk` | Android 6.0 及以上 | 在手机上打开 APK，按系统提示允许安装 |

安装完成后，在音频库添加本地目录或从「在线浏览 / 发现」选择作品即可开始收听。Android 首次导入本地目录时，需通过系统文件选择器授予目录访问权限。

---

## 从源码构建

<details>
<summary><strong>Windows 桌面端 · Tauri 2 / React / Rust / SQLite / libmpv</strong></summary>

准备 **Node.js**、**pnpm**、**Rust** 与 **Visual Studio C++ 构建工具**，在仓库根目录执行：

```powershell
pnpm install --frozen-lockfile
./scripts/fetch-runtime.ps1
pnpm tauri dev
```

</details>

<details>
<summary><strong>Android 移动端 · Kotlin / Jetpack Compose / Media3 / Room</strong></summary>

准备 **JDK 17** 与 **Android SDK 36**，在仓库根目录执行：

```powershell
pnpm install --frozen-lockfile
.\android\gradlew.bat -p android :app:assembleDebug
```

也可使用 Android Studio 直接打开 `android/` 目录，详见 [Android 开发说明](android/README.md)。

</details>

---

<div align="center">
  <a href="docs/releases/UPDATING.md">签名与更新机制</a>
  &nbsp;·&nbsp;
  <a href="docs/releases/TODO.md">开发计划</a>
  &nbsp;·&nbsp;
  <a href="docs/releases/DEVICE_SYNC.md">同步说明</a>
  &nbsp;·&nbsp;
  <a href="https://github.com/Mikuku-Kawaii/ASMRplayer/issues">问题反馈</a>
</div>
