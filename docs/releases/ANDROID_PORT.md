# Android 架构与平台边界

[使用与构建](../../android/README.md) · [接口与数据格式](../../android/BACKEND_API.md) · [开发计划](TODO.md)

Android 使用 Kotlin、Compose、Media3 和 Room。与 Windows 端共用作品、音轨、版本和来源的概念。两端的播放引擎、持久化和系统集成各自独立。

## 模块与状态所有者

| 职责 | 源码入口 | 状态归属 |
| --- | --- | --- |
| 页面与用户操作 | [PlayerViewModel](../../android/app/src/main/kotlin/com/asmrplayer/android/PlayerViewModel.kt) | Compose 展示状态，播放操作通过 MediaController 发送 |
| 播放与队列 | [PlaybackService](../../android/app/src/main/kotlin/com/asmrplayer/android/playback/PlaybackService.kt) | 服务持有 ExoPlayer 和 MediaSession，运行队列以 Media3 时间线为准 |
| 作品目录顺序 | [FolderSequence](../../android/app/src/main/kotlin/com/asmrplayer/android/data/WorkOrder.kt) | 按全局偏好和本机保存的作品顺序生成版本列表，跨目录沿用同一队列和下一轨预读 |
| 会话恢复 | [LibrarySessionCoordinator](../../android/app/src/main/kotlin/com/asmrplayer/android/playback/LibrarySessionCoordinator.kt) | 保存稳定版本、进度、A–B 循环和睡眠设置，重建后默认暂停 |
| 音频处理 | [audio-core](../../android/audio-core/src/main/kotlin/com/asmrplayer/core) | 播放线程使用参数快照，跳转和切歌时清理旧的处理状态 |
| 资料库 | [AndroidBackend](../../android/app/src/main/kotlin/com/asmrplayer/android/data/AndroidBackend.kt) · [LibraryDatabase](../../android/app/src/main/kotlin/com/asmrplayer/android/data/LibraryDatabase.kt) | Repository 协调来源和读写，Room 保存持久化数据 |
| 在线播放 | [VersionDataSource](../../android/app/src/main/kotlin/com/asmrplayer/android/playback/VersionDataSource.kt) | 按当前版本选择可用来源，在线预读和播放共用分片缓存 |
| 离线下载 | [download](../../android/app/src/main/kotlin/com/asmrplayer/android/download) | 独立任务负责暂停、续传和完成校验，播放服务退出后仍可管理 |

## 音轨身份与来源

作品可以包含多条音轨，每条音轨可有多个版本。相同版本可关联本地导入、离线下载和在线来源。进度、书签和字幕绑定稳定版本 ID，切换来源时仍对应同一个版本。

- 本地扫描只访问用户经系统文件选择器授权的目录或文件。重新授权后先核对匹配结果，再替换来源。
- 在线来源保留服务标识和远端文件 ID，播放时解析临时地址。下载先写入 `.part`，校验完成后再入库。
- Room 迁移和资料包版本分别管理。导入资料包先预览，再按冲突策略合并。备份不携带媒体、凭据或系统 URI 授权。跨端数据范围见[同步说明](DEVICE_SYNC.md)。

## 播放与音效

界面旋转、离开播放页和外部媒体控制都沿用同一服务。暂停、切歌、进度跳转和睡眠定时由服务协调。异步结果只在当前音轨和来源仍匹配时生效。

音频通过 Media3 的 AudioSink 进入 Kotlin DSP。当前链路使用单声道或双声道 PCM16，内部浮点处理，双声道联动限幅。关闭音频卸载和压缩直通，避免绕过处理器。

AN017 已在现有音效页接入实时响度均衡、音轨响度统一两个独立开关及测量、取消和重试，参数纳入耳机方案。本地和已下载来源支持整轨分析，在线来源可直接估算开头响度，并复用下一首的播放缓存。详见[响度与切歌说明](ANDROID_LOUDNESS.md)。

## 系统集成

| 场景 | 现有能力 | 边界 |
| --- | --- | --- |
| 跨应用灵动岛 | 系统媒体控制和可选悬浮字幕分别提供播放控制与台词显示 | 暂不增加悬浮播控面板 |
| 桌面外壳 | 播放控制与隐私需求 | 播放服务提供系统媒体控制。仅在「播放页 → 更多」主动开启悬浮字幕时申请悬浮窗权限，后台显示沿用当前版本的双语台本和内容筛选。 |
| 锁屏与耳机 | MediaSession 提供通知、控制及可选的标题和封面隐藏 | 厂商特殊接口见[系统媒体兼容说明](ANDROID_MEDIA_COMPATIBILITY.md) |
| 字幕 | 导入现有台本、显示双语、调整偏移 | Android 已取消 AN008 自动识别、翻译与模型管理 |
| 更新 | 与 PC 共用发布清单，Android 使用独立安装签名 | 验签并保存会话后由用户确认安装，详见[发布说明](UPDATING.md) |
