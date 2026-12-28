package com.asmrplayer.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.artwork.CoverArtwork
import com.asmrplayer.android.data.*
import com.asmrplayer.android.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

@UnstableApi
class WorkDetailLayoutTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val titles = listOf("プロローグ", "窓辺で聴く、静かな雨の音", "右耳の耳かきと優しい吐息",
        "左耳の耳かきと囁き", "両耳をゆっくり包む、ふわふわの梵天", "おやすみの囁き")
    private val times = listOf(214L, 1206L, 1073L, 1469L, 758L, 496L).map { it * 1000 }
    private val choices = titles.mapIndexed { i, title -> DetailChoice("$i", title, times[i]) }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("visualFixture") != "true") return
        val runner = InstrumentationRegistry.getInstrumentation()
        check(runner.targetContext.packageName.endsWith(".uitest"))
        ui.waitForIdle()
        runner.waitForIdleSync()
        runner.uiAutomation.waitForIdle(500, 5000)
        val frame = runner.uiAutomation.takeScreenshot()
        File(ui.activity.getExternalFilesDir(null), "work-$name.png").outputStream().use {
            frame.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        frame.recycle()
    }

    @Test fun detailKeepsTransportSeparateAndFolderSelectionDoesNotPlay() {
        val groups = listOf("01_mp3" to "mp3", "02_wav" to "wav", "03_おまけ・環境音" to "wav", "04_フリートーク" to "mp3")
        val tracks = groups.flatMapIndexed { i, group ->
            val durations = when (i) { 2 -> listOf(960000L, 968000L); 3 -> listOf(515000L); else -> times }
            durations.mapIndexed { j, duration -> VersionDetail("v$i-$j", "t$j", "test", titles[j], group.first, group.second, true, duration) }
        }
        val folders = detailFolders(groups, tracks)
        var directory by mutableStateOf(groups[1])
        var liked by mutableStateOf(true)
        var played = false
        var picker by mutableStateOf("")
        var selected = emptyList<String>()
        val art = File(ui.activity.getExternalFilesDir(null), "detail-fixture-atlas.png")
        val cover = if (InstrumentationRegistry.getArguments().getString("visualFixture") == "true" && art.exists()) {
            check(ui.activity.packageName.endsWith(".uitest"))
            val atlas = BitmapFactory.decodeFile(art.absolutePath)
            val tile = Bitmap.createBitmap(atlas, 0, 0, atlas.width / 3, atlas.height / 3)
            val output = File(ui.activity.cacheDir, "detail-cover.png")
            output.outputStream().use { tile.compress(Bitmap.CompressFormat.PNG, 100, it) }
            atlas.recycle()
            tile.recycle()
            Uri.fromFile(output).toString()
        } else null
        val book = LibraryAudio("test", "雨のち、君と眠る夜", true, "SAFE", tracks, cover)
        val state = PlayerScreenState(connected = true, queue = listOf(QueueEntry("v1-3", titles[3])), index = 0,
            canNext = true, lookup = LibraryLookup(listOf(book)))
        var scheme by mutableStateOf(playerColors(false, "berry"))
        ui.runOnUiThread { ui.activity.setContent {
            MaterialTheme(colorScheme = scheme, typography = PlayerTypography) {
                var tab by remember { mutableStateOf("tracks") }
                val inset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize()) {
                        WorkDetailLayout("雨のち、君と眠る夜\n雨音とやさしい両耳の囁き", cover, "test", listOf("水瀬しおり"), "雨宿り音声社",
                            rememberLazyListState(), inset + 72.dp, {}, {}, { visible ->
                                val light = SystemBarStyle.light(0, 0)
                                ui.activity.enableEdgeToEdge(if (visible) SystemBarStyle.dark(0) else light, light)
                            }, actions = {
                                WorkDetailActionRow(TrackProgress(993000, times[3], false), false, true, liked,
                                    true, true, { played = true }, {}, { liked = !liked })
                            }, tabs = {
                                WorkTabs(tab, "音轨 6") { tab = it }
                                if (tab == "tracks") DetailTrackTools(groups, directory, folders, ContinuationMode.Preferred,
                                    true, true, { directory = it }, { picker = "order" }, { picker = "tracks" })
                            }) {
                            if (tab == "tracks") items(titles.size) { i ->
                                DetailTrackRow(Modifier, titles[i], null,
                                    TrackProgress(if (i == 3) 993000 else 0, times[i], i < 3), { played = true },
                                    true, i, i == 3, i == 1, i > 0 && i != 4, {}) {}
                            } else if (tab == "info") item {
                                WorkInformation("RJ123456", "雨宿り音声社", "", false,
                                    listOf("水瀬しおり"), listOf("雨声", "耳语", "掏耳", "双耳录音", "助眠"), "",
                                    "窓を打つ小さな雨の音。やさしい耳かきと囁きに包まれて、ゆっくりとおやすみなさい。",
                                    "1:26:56", {}, {})
                            } else item {
                                AttachmentHeading("图片", "1 张")
                                if (cover != null) AttachmentCover(cover, "test") {}
                                AttachmentHeading("文本与字幕", "1 个文件")
                                AttachmentFileRow(DetailAttachment("file", "台本.pdf", "台本.pdf", "pdf", 2048,
                                    null, null, null), null, false, {}, {}, {})
                            }
                        }
                        MiniPlayerDock(rememberGlassBackdrop(false), state, 993000, {}, {}, {}, {},
                            Modifier.align(Alignment.BottomCenter).padding(bottom = inset + 4.dp).padding(horizontal = 14.dp),
                            detail = true)
                    }
                }
                if (picker == "tracks") DetailTrackPicker(directory.first, choices, false, { picker = "" }) {
                    selected = it; picker = ""
                }
                if (picker == "order") DetailOrderPicker(FilePreferences(format = AudioFormatPreference.Wav, includeBonus = true),
                    ContinuationMode.Preferred, { picker = "" }, {}) { picker = "" }
            }
        } }
        ui.onNodeWithText("继续收听").assertIsDisplayed()
        val ends = listOf("03:34", "20:06", "17:53").map { ui.onNodeWithText(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left }
        ends.forEach { assertEquals(ends[0], it, 1f) }
        capture("main")
        if (InstrumentationRegistry.getArguments().getString("visualFixture") == "true") {
            for (dark in listOf(true, false)) {
                val bars = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
                ui.runOnUiThread { ui.activity.enableEdgeToEdge(SystemBarStyle.dark(0), bars) }
                for (preset in ColorPreset.entries) {
                    ui.runOnIdle { scheme = playerColors(dark, preset.key) }
                    capture(preset.key + if (dark) "-dark" else "-light")
                }
            }
            ui.runOnIdle { scheme = playerColors(false, "berry") }
        }
        ui.onNodeWithText("已喜欢").performClick()
        ui.onNodeWithText("喜欢").assertIsDisplayed()
        ui.onNodeWithContentDescription("目录 · 02_wav").performClick()
        ui.onNodeWithText("当前 · 6 轨").assertIsDisplayed()
        capture("folders")
        ui.onNodeWithText("01_mp3").performClick()
        ui.onNodeWithContentDescription("目录 · 01_mp3").assertIsDisplayed()
        ui.onNodeWithText("按偏好持续").performClick()
        ui.onNodeWithText("全部持续").assertIsDisplayed()
        capture("order")
        ui.onNodeWithText("不持续").performClick()
        ui.onNodeWithText("选择音轨").performClick()
        ui.onNode(hasText(titles[3]) and isToggleable()).performClick()
        ui.onNode(hasText(titles[2]) and isToggleable()).performClick()
        capture("select")
        ui.onNodeWithText("加入音轨歌单 · 2").performClick()
        ui.runOnIdle { assertEquals(listOf("2", "3"), selected); assertFalse(played) }
        ui.onNodeWithText("介绍").performClick()
        ui.onNodeWithText("作品介绍").assertIsDisplayed()
        capture("info")
        ui.onNodeWithText("附件").performClick()
        ui.onNodeWithText("台本.pdf").assertIsDisplayed()
        ui.onNodeWithText("音轨 6").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(5)
        ui.onNodeWithText("音轨 6").assertIsDisplayed()
        ui.onNodeWithText(titles.last()).assertIsDisplayed()
        capture("scroll")
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        ui.onNodeWithText("继续收听").performClick()
        ui.runOnIdle { assertTrue(played) }
    }

    @Test fun longWorkPinsTabsBelowCompactHeaderWithoutCoveringFinalTrack() {
        val title = "雨音に包まれる夜".repeat(8)
        val label = "音轨 80"
        ui.runOnUiThread { ui.activity.setContent {
            MaterialTheme(colorScheme = playerColors(true, "berry"), typography = PlayerTypography) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    WorkDetailLayout(title, null, "test", emptyList(), "", rememberLazyListState(), 80.dp,
                        {}, {}, {}, actions = {}, tabs = { WorkTabs("tracks", label) {} }) { narrow ->
                        items(80) { i ->
                            DetailTrackRow(Modifier, "音轨第 $i 项", null, TrackProgress(0L, 29000L, false), {},
                                true, i, false, false, i > 0, {}, narrow) {}
                        }
                    }
                }
            }
        } }
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(82)
        ui.onNodeWithText(label).assertIsDisplayed()
        ui.onNodeWithText("音轨第 79 项").assertIsDisplayed()
        val tabs = ui.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
        val compact = ui.onNodeWithText(title).fetchSemanticsNode().boundsInRoot
        assertTrue(compact.bottom <= tabs.top)
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        ui.onNodeWithText(title).performClick()
        ui.onNodeWithContentDescription("关闭作品详情").assertIsDisplayed()
    }

    @Test fun switchingFromShortTabsKeepsHeaderAndDeepTrackPosition() {
        val label = "音轨 80"
        ui.runOnUiThread { ui.activity.setContent {
            MaterialTheme(typography = PlayerTypography) {
                val list = rememberLazyListState()
                var page by remember { mutableStateOf("tracks") }
                val scroll = rememberWorkTabScroll(list, page)
                fun select(next: String) { scroll.switch(page, next); page = next }
                WorkDetailLayout("测试作品", null, "test", emptyList(), "", list, 72.dp,
                    {}, {}, {}, modifier = Modifier.workPageSwipe(page, scroll, ::select),
                    actions = { Spacer(Modifier.height(44.dp)) }, tabs = {
                        WorkTabs(page, label, scroll, ::select)
                        if (page == "tracks") Spacer(Modifier.height(56.dp))
                    }) {
                    if (page == "tracks") items(80, key = { "track:$it" }) {
                        Text("第 $it 轨", Modifier.fillMaxWidth().height(64.dp))
                    } else item { Text("内容很短", Modifier.height(48.dp)) }
                    workTabTail(scroll)
                }
            }
        } }
        fun top(text: String) = ui.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
        val expanded = top(label)
        val first = top("第 0 轨")
        ui.onNodeWithText("介绍").performClick()
        assertEquals(expanded, top(label), 1f)
        ui.onNodeWithText(label).performClick()
        assertEquals(first, top("第 0 轨"), 1f)
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(35)
        val pinned = top(label)
        val track = top("第 36 轨")
        assertTrue(pinned < expanded)
        for (tab in listOf("介绍", "附件", label)) {
            ui.onNodeWithText(tab).performClick()
            assertEquals("切换到 $tab 后标签栏移位", pinned, top(label), 1f)
        }
        assertEquals(track, top("第 36 轨"), 1f)
        val body = ui.onNode(hasScrollToIndexAction())
        body.performTouchInput { swipe(center, center.copy(x = center.x - width * .1f), 500) }
        ui.onNodeWithText(label).assertIsSelected()
        for (tab in listOf("介绍", "附件", "附件")) {
            body.performTouchInput { swipeLeft() }
            ui.onNodeWithText(tab).assertIsSelected()
            assertEquals(pinned, top(label), 1f)
        }
        for (tab in listOf("介绍", label, label)) {
            body.performTouchInput { swipeRight() }
            ui.onNodeWithText(tab).assertIsSelected()
            assertEquals(pinned, top(label), 1f)
        }
        assertEquals(track, top("第 36 轨"), 1f)
    }

    @Test fun detailCoverFadesFromSoftPreviewToSharpImageAndSkipsFadeOnCacheHit() {
        val id = "detail-fade-" + System.nanoTime()
        val file = File(ui.activity.cacheDir, "$id.png")
        val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLACK)
        val paint = android.graphics.Paint().apply { color = android.graphics.Color.WHITE }
        val canvas = android.graphics.Canvas(bitmap)
        for (x in 0 until 320 step 8) canvas.drawRect(x.toFloat(), 0f, x + 4f, 320f, paint)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val uri = Uri.fromFile(file).toString()
        var generation by mutableIntStateOf(0)
        var loaded by mutableStateOf(ArtworkState())
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { ui.activity.setContent {
                key(generation) {
                    val state = rememberArtwork(uri, highResolution = true, workId = id, progressive = true)
                    SideEffect { loaded = state }
                    val list = rememberLazyListState()
                    val pull = remember(list) { WorkCoverPull(list, 0f, true) }
                    WorkCoverImage(state, IntSize(320, 320), 320, pull,
                        Modifier.size(with(LocalDensity.current) { 320.toDp() }).testTag("progressive-cover"))
                }
            } }
            ui.waitUntil(7000) { ui.mainClock.advanceTimeByFrame(); loaded.image != null }
            assertNotNull(loaded.softPreview)
            fun contrast(): Float {
                val pixels = ui.onNodeWithTag("progressive-cover").captureToImage().toPixelMap()
                return pixels[161, 160].red - pixels[165, 160].red
            }
            assertTrue("预览应当模糊", contrast() < .3f)
            ui.mainClock.advanceTimeBy(340)
            assertTrue("原图应当清晰", contrast() > .9f)
            ui.runOnUiThread { generation++ }
            ui.mainClock.advanceTimeByFrame()
            assertNull(loaded.softPreview)
            assertTrue("再次进入直接使用高清缓存", contrast() > .9f)
        } finally {
            ui.mainClock.autoAdvance = true
            file.delete()
        }
    }

    @Test fun pullingDownMovesAndEnlargesCoverBehindBothCornersThenResets() {
        val file = File(ui.activity.cacheDir, "cover-pull-fixture.png")
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(10, 140, 140))
        with(android.graphics.Canvas(bitmap)) {
            drawRect(0f, 208f, 400f, 240f, android.graphics.Paint().apply { color = android.graphics.Color.GREEN })
            drawRect(0f, 340f, 400f, 400f, android.graphics.Paint().apply { color = android.graphics.Color.RED })
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val uri = Uri.fromFile(file).toString()
        val work = "pull-test"
        runBlocking { assertNotNull(CoverArtwork.best(ui.activity.applicationContext, uri, work, 1536)) }
        val title = "封面下拉测试"
        ui.runOnUiThread { ui.activity.setContent {
            MaterialTheme {
                val list = rememberLazyListState()
                var page by remember { mutableStateOf("tracks") }
                val scroll = rememberWorkTabScroll(list, page)
                fun select(next: String) { scroll.switch(page, next); page = next }
                WorkDetailLayout(title, uri, work, emptyList(), "", list, 72.dp, {}, {}, {},
                    actions = {}, tabs = { WorkTabs(page, "音轨 30", scroll, ::select) },
                    modifier = Modifier.testTag("work-pull").workPageSwipe(page, scroll, ::select)) {
                    if (page == "tracks") items(30) { Text("音轨 $it", Modifier.fillMaxWidth().height(64.dp)) }
                    else item { Text("一行简介") }
                }
            }
        } }
        fun top() = ui.onNodeWithText(title).fetchSemanticsNode().boundsInRoot.top
        fun bands(): Pair<List<Int>, List<Int>> {
            val image = ui.onNodeWithTag("work-pull").captureToImage().toPixelMap()
            val rows = 0 until image.height
            val x = image.width / 2
            return rows.filter { image[x, it].green > .8f && image[x, it].red < .2f } to
                rows.filter { image[x, it].red > .8f && image[x, it].green < .2f }
        }
        val original = top()
        val idle = bands()
        assertTrue(idle.first.isNotEmpty() && idle.second.isEmpty())
        val body = ui.onNode(hasScrollToIndexAction())
        fun pull() = body.performTouchInput {
            down(Offset(center.x, height * .11f))
            repeat(3) { moveBy(Offset(0f, height * .12f), 100) }
        }
        pull()
        assertTrue(top() > original + with(ui.density) { 30.dp.toPx() })
        val held = bands()
        assertTrue("封面应随下拉向下移动", held.first.first() > idle.first.first())
        assertTrue("下拉应等比放大封面", held.first.size > idle.first.size)
        assertTrue("封面下方应露出更多内容", held.second.isNotEmpty())
        val cover = ui.onNodeWithTag("work-pull")
        val pixels = cover.captureToImage().toPixelMap()
        val cornerY = (top() - cover.fetchSemanticsNode().boundsInRoot.top).toInt() + 4
        for (x in listOf(2, pixels.width - 3)) {
            val pixel = pixels[x, cornerY]
            assertTrue("圆角后应当还是封面", pixel.red > .8f && pixel.green < .2f)
        }
        body.performTouchInput { up() }
        assertEquals(original, top(), 1f)
        assertEquals(idle, bands())
        body.performScrollToIndex(15)
        body.performTouchInput { swipe(center, center.copy(y = center.y + height * .15f), 600) }
        ui.onNodeWithContentDescription("查看作品封面").assertDoesNotExist()
        body.performScrollToIndex(0)
        body.performTouchInput { swipeLeft() }
        ui.onNodeWithText("一行简介").assertIsDisplayed()
        pull()
        assertEquals(held, bands())
        body.performTouchInput { cancel() }
        assertEquals(original, top(), 1f)
        assertEquals(idle, bands())
        ui.onNodeWithContentDescription("查看作品封面").performClick()
        ui.onNodeWithContentDescription("关闭封面").assertIsDisplayed()
    }

    @Test fun attachmentIconKeepsTouchSizeAndExposesDownloadState() {
        val ref = RemoteAsset("a", "w", "test", "1", "ref", "notes.pdf", "text", "pdf", 300)
        val entry = DetailAttachment("a", "notes.pdf", "notes.pdf", "pdf", 300L, null, null, ref)
        var task by mutableStateOf<DownloadTask?>(null)
        var requests = 0
        ui.runOnUiThread { ui.activity.setContent {
            MaterialTheme { AttachmentFileRow(entry, task, false, { requests++ }, {}, {}) }
        } }
        ui.onNodeWithText("下载").assertDoesNotExist()
        ui.onNodeWithContentDescription("下载 notes.pdf").assertWidthIsEqualTo(48.dp)
            .assertHeightIsEqualTo(48.dp).performClick()
        ui.runOnIdle {
            assertEquals(1, requests)
            task = DownloadTask("d", null, "DOWNLOADING", 5, 10, assetId = "a")
        }
        ui.onNodeWithContentDescription("下载中 notes.pdf").assertIsNotEnabled()
        ui.runOnIdle { task = task?.copy(state = "FAILED") }
        ui.onNodeWithContentDescription("重试 notes.pdf").performClick()
        ui.runOnIdle { assertEquals(2, requests) }
    }

    @Test fun largeTrackPickerCanClearAtLimitAndKeepOtherSearchSelections() {
        val many = List(501) { DetailChoice("id$it", "音轨 $it", null) }
        var result = emptyList<String>()
        ui.runOnUiThread { ui.activity.setContent {
            MaterialTheme(typography = PlayerTypography) {
                DetailTrackPicker("正篇", many, false, {}) { result = it }
            }
        } }
        ui.onNodeWithText("再选 500 轨").performClick()
        ui.onNodeWithText("加入音轨歌单 · 500").assertIsEnabled()
        ui.onNodeWithText("取消全选").performClick()
        ui.onNodeWithText("加入音轨歌单 · 0").assertIsNotEnabled()
        ui.onNode(hasText("音轨 0") and isToggleable()).performClick()
        ui.onNodeWithContentDescription("搜索音轨").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("501")
        ui.onNodeWithText("没有符合条件的音轨").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).performTextReplacement("500")
        ui.onNodeWithText("全选").performClick()
        ui.onNodeWithText("加入音轨歌单 · 2").performClick()
        ui.runOnIdle { assertEquals(listOf("id0", "id500"), result) }
    }

    @Test fun narrowLayoutWithLargeTextKeepsControlsAndDurationReadable() {
        var directory = false
        var played = false
        ui.runOnUiThread { ui.activity.setContent {
            CompositionLocalProvider(LocalUiMotion provides false,
                LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                MaterialTheme(colorScheme = playerColors(true, "berry"), typography = PlayerTypography) {
                    Surface {
                        Column(Modifier.width(320.dp).statusBarsPadding().padding(horizontal = 16.dp)) {
                            WorkDetailActionRow(TrackProgress(3723000, 4499000, false), false, true, true,
                                true, true, { played = true }, {}, {})
                            WorkTabs("tracks", "音轨 123") {}
                            val group = "長いディレクトリ/環境音/雨音とささやき" to "wav"
                            DetailTrackTools(listOf(group), group, emptyMap(), ContinuationMode.Preferred,
                                true, true, { directory = true }, {}, {})
                            DetailTrackRow(Modifier, titles[4], null, TrackProgress(1000, 600000, false), {},
                                true, 4, true, false, false, {}) {}
                        }
                    }
                }
            }
        } }
        capture("narrow")
        ui.onNodeWithText("1:02:03").assertIsDisplayed()
        ui.onNodeWithText("选择音轨").assertIsDisplayed()
        ui.onNodeWithText("继续收听").performClick()
        ui.onNodeWithText("10:00", useUnmergedTree = true).assertIsDisplayed()
        ui.runOnIdle { assertTrue(played); assertFalse(directory) }
    }
}
