# ASMR Player Android

[构建与测试](#构建) · [模块与播放流程](../docs/releases/ANDROID_PORT.md) · [接口参考](BACKEND_API.md) · [开发计划](../docs/releases/TODO.md)

## 使用

- 在音频库授权作品目录，或通过「打开音频」临时选择文件。应用重启后可恢复已入库音轨的队列和进度，默认暂停。
- 设置页右上角可搜索功能。「外观」提供墨蓝、藤紫、莓粉、琥珀烛光四套配色，均可选择浅色、深色或跟随系统。
- 在「发现」浏览和搜索在线作品。打开详情后可以选择目录、播放、收藏或下载。在「设置 → 播放偏好」指定有无效果音和 MP3／WAV 偏好，仍可手动切换。
- 播放偏好里的「跨文件夹持续播放」默认不持续。按偏好持续会选择匹配版本并接着播放后续章节，可选包含特典。全部持续会播放所有可用版本。进入作品详情的「播放顺序」可单独选模式，勾选目录并长按手柄拖动排序。保存后下次播放作品时生效。
- 「歌单」包含当前队列、作品集和音轨歌单。作品喜欢、单曲书签和带时间的标记分别保存。
- 「创建下载任务」支持按目录、格式和文件选择音频、字幕、图片与文档。到「设置 → 任务中心」查看下载、扫描和同步进度。

## 在线来源与账号

在「设置 → 在线来源 → 选择站点」中可选择本站（api.asmr.one）、镜像 100、镜像 200（默认）或镜像 300。和 PC 一样，切换这四个官方镜像会保留当前登录，重启应用后仍有效。「编辑地址」填写的自定义来源单独保存凭据。

在同页的「asmr.one 账号」中输入官网账号名和密码，或从「发现 → 推荐作品 → 登录 asmr.one」直接进入。点「退出登录」会在本机所有官方镜像退出。旧版手动填写的令牌只用于原地址，在官方镜像重新保存后即可共用。

## 字幕与后台播放

已有的 SRT、VTT、LRC、ASS 和 SSA 台本会按音轨匹配，优先使用本地文件。可分别选择原文和译文、调整时间偏移，点时间戳跳转。Android 不提供自动识别、翻译或模型管理。

在「设置 → 字幕与台本」开启「自动抓取字幕」后，播放时缺少字幕会按作品编号查询多个来源，优先官中和人工汉化。默认关闭。随时可以在「字幕与台本」点[多来源抓取](../docs/releases/SUBTITLE_PACKS.md)，或导入当前作品的 ZIP 字幕包。

在「设置 → 字幕与台本」里，台本字号对所有作品生效。播放时可以为当前音轨选择原文、译文，或调整时间对齐。点击偏移秒数可直接输入，正值延后，负值提前，译文会叠加整体偏移。

**悬浮字幕**默认关闭。在「设置 → 字幕与台本 → 悬浮字幕」或「播放页 → 更多」开启，首次使用需要允许 ASMR Player 显示在其他应用上层。悬浮字幕沿用当前音轨的字幕来源和时间偏移，字号可单独调整。

- 默认「仅后台显示」，切到其他应用时显示。选「一直显示」后，播放器内也会显示。
- 可调整悬浮字号、开关底色和「暂停时保留」。关闭底色后文字仍有阴影。暂停默认隐藏，开启保留后会停在当前句。
- 拖动可调整位置，长按可关闭。停止播放、锁屏或隐藏当前作品时会收起。

锁屏、通知栏和耳机控制同一个后台播放器。在「系统媒体与灵动岛」可隐藏系统界面中的作品标题和封面。设备差异见[耳机与系统媒体兼容说明](../docs/releases/ANDROID_MEDIA_COMPATIBILITY.md)。

## 音效

AN017 已接入独立的实时响度均衡与音轨响度统一开关、目标与最大增益、整轨分析进度、取消、重试和耳机方案持久化。本地与已下载音轨可缓存整轨测量，在线流可直接用前约 6 秒估算。下一首在线音轨的开头预缓存与响度开关独立，见[响度与切歌说明](../docs/releases/ANDROID_LOUDNESS.md)。

实时响度均衡和音轨响度统一直接开关，参数、分析进度、PEQ 频段编辑/AutoEQ 文本导入与我的方案保存/应用均在抽屉内展开，不另开页面或居中对话框。响度统一分别显示在线开头估算与本地整轨分析状态。我的方案保存完整音效配置，名称行内输入，成功只更新列表和选中态。

「耳机与设备」可将方案关联到输出设备。播放链处理单声道或双声道 PCM16，内部使用浮点运算。旁路保留处理器输入样本，系统混音和蓝牙编码仍可能改变最终输出。

## 资料与更新

- 在「备份与恢复」预览资料包、处理冲突并重新授权媒体目录。资料包不含媒体、账号凭据和系统目录授权。
- [跨设备同步](../docs/releases/DEVICE_SYNC.md)支持 GitHub Gist、OneDrive、WebDAV 和 Supabase。收到另一端的收听位置后，点击「继续收听」才会开始播放。
- 「应用更新」可检查版本和下载安装包。验签后由用户确认安装。发布流程见[签名更新说明](../docs/releases/UPDATING.md#android-与-pc-共用更新清单)。

## 构建

使用 JDK 17 和 Android SDK Platform 36。设置 `JAVA_HOME`，通过 `ANDROID_HOME` 或 `local.properties` 的 `sdk.dir` 指定 SDK。以下命令在 `android/` 下运行。

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :audio-core:test :app:testDebugUnitTest :app:lintDebug
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。调试版包名为 `com.asmrplayer.android.debug`，与正式版数据隔离。调试 OneDrive 时通过 `ASMR_ANDROID_DEBUG_ONEDRIVE_CLIENT_ID` 指定独立注册的客户端。

在手机上体验转场和滚动性能时，可用 `./gradlew.bat -PandroidPerformancePreview=true :app:assembleDebug` 关闭调试标志。体验包沿用本机调试签名和调试版包名，保留调试版数据，仅手动检查更新。常规调试和设备测试仍启用调试标志。

### 设备测试

用 `ANDROID_SERIAL` 指定专用模拟器，使用独立的 `.uitest` 包和合成夹具。

```powershell
.\gradlew.bat -PandroidUiTestBuild=true :app:connectedDebugAndroidTest
```

多实例测试可设置 `-PandroidUiTestSuffix` 和 `-PandroidFixtureAuthority`。使用合成文档提供者的测试需传入相同的 `fixtureAuthority` 并授予测试目录访问权限。

```powershell
adb shell content call --uri "content://<fixtureAuthority>" --method grantRoot --arg "<testApplicationId>"
```

Room 的 schema 位于 `app/schemas/`，升级时保留迁移路径和已有数据。SDK 路径、签名材料及生成产物留在本机。
