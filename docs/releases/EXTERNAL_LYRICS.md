# Windows 外部歌词接入指南

在「设置 → 桌面显示 → 外部歌词」开启「同步到其他歌词应用」，并将「内容与隐私 → 系统媒体信息」设为「完整展示」。无需开启桌面浮窗。下列输出可以同时使用。原文、中文或双语由「桌面歌词 → 字幕语言」控制。

## 选择接入方式

| 接收端支持的功能 | 使用方法 |
| --- | --- |
| 本地 LRC 歌词库 | 复制「LRC 歌词文件夹」并在接收端添加。接收端须能读取 LRC 中的曲名和艺人标签，监听文件替换，并从 Windows 获取播放进度。文件夹中只有一份播放器维护的当前歌词 `ASMR Player.lrc`。 |
| 读取文本文件 | 将「当前句文本文件」路径填入桌面小组件，或在 [OBS 文本来源](https://obsproject.com/kb/text-sources)中勾选「从文件读取」。`current.txt` 是 UTF-8 纯文本，无需自行计算进度。 |
| 嵌入网页 | 将「透明字幕网页」地址填入[浏览器来源](https://obsproject.com/kb/browser-source)的 URL 字段，或在浏览器打开。可从 1280 × 160 像素开始调整，页面自动适配长句。 |
| 自定义 LRCLIB 服务 | 展开「本机接口」，复制「LRCLIB 服务地址」。如果接收端要求填写含 `/api` 的前缀，则在地址后补上 `/api`。仅提供当前音轨的只读查询。 |
| 脚本或插件 | 使用下表的 HTTP 或 WebSocket 地址。 |
| 只支持内置在线搜词 | [Windows 媒体会话](https://learn.microsoft.com/en-us/uwp/api/windows.media.control.globalsystemmediatransportcontrolssessionmediaproperties)提供曲目信息。接收端自行找词，无法保证显示自制台本。 |

BrimDeck 可在「设置 → 本地歌词 → 添加文件夹」中添加这个 LRC 文件夹。如果本机安装了 BrimDeck 且还没有歌词索引，还可展开「BrimDeck 快捷设置」并点击「添加到 BrimDeck」。该操作只创建缺失的歌词库索引，重启 BrimDeck 后在音乐页选择 ASMR Player。

## 接口

以设置页显示的地址为准。默认使用 `http://127.0.0.1:23330`，可在启动播放器前通过进程环境变量 `ASMR_AMLL_PORT` 指定其他端口。端口被占用时，文件输出仍然可用，释放端口后点击「重试连接」。HTTP 只支持 GET 请求，无需登录。网页使用同源访问，本机程序可直接请求。不要将本机接口代理到公网。

| 路径 | 返回内容 |
| --- | --- |
| `/overlay` | 透明、自动换句的字幕页面。页面只读取本机文本。 |
| `/current.txt` | 当前句或空文本。 |
| `/now.json` | `title`、`artist`、`album`、`durationMs`、`positionMs`、`isPlaying`、`activeCue`、`cueCount`。时间单位为毫秒，无当前句时 `activeCue` 为 null。 |
| `/lyrics.lrc`、`/lyrics.ttml` | 当前整轨字幕。撤下后 LRC 为空，TTML 返回 404。 |
| `/api/get`、`/api/get-cached` | [LRCLIB v1 查询](https://lrclib.net/docs.txt)的本地子集。按 `track_name` 和 `artist_name` 匹配，可提供 `album_name` 和秒数 `duration`，时长允许相差 2 秒。未命中返回 404。 |
| `/api/search`、`/api/get/{id}` | 按 `q` 或 `track_name` 搜索，最多返回一项。查询结果的数字 ID 只用于读取当前版本的字幕，不代表公共歌词库编号。 |
| `ws://127.0.0.1:23330/ws` | 项目现有的 JSON 消息格式。连接或换轨时推送 `setMusicInfo`、`setLyric`、`onResumed` 或 `onPaused`。进度消息 `onPlayProgress` 含 `progress`、`duration`、`isPlaying` 和 `currentLine`。清空时推送空文档。 |

例如在 PowerShell 中读取当前句和进度，端口使用默认值。

```powershell
Invoke-RestMethod -Uri 'http://127.0.0.1:23330/now.json' | Select-Object activeCue, positionMs
```

## 隐私和生命周期

- 默认关闭。启用后同一台电脑上的程序可以读取当前曲名、进度和字幕。播放器不会将这些字幕上传到 LRCLIB。同一台电脑上的其他软件可能有各自的缓存或在线找词功能。
- 暂停时保留当前句，跳转时跟随播放位置。首句前为空，字幕间隔保留上一句。切至无字幕音轨、停止、开启隐私模式或关闭系统媒体信息时，撤下当前 LRC、清空 TXT 和接口数据。
- 关闭同步或退出播放器后同时停止本机服务。升级前直接使用播放器旧版 HTTP 或 WebSocket 接口的用户，需要开启此开关。WinIsland 的旧版本地歌词缓存单独维护。
