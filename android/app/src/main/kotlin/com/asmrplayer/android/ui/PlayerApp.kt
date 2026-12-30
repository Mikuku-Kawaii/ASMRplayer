package com.asmrplayer.android.ui

import android.animation.ValueAnimator
import android.os.Build
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.animation.core.snap
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.PlayerViewModel
import com.asmrplayer.android.UiFeedback
import com.asmrplayer.android.R
import com.asmrplayer.android.update.UpdatePhase
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class Destination(val title: String, val glyph: Glyph) {
    Library("音频库",Glyph.Library), Discover("发现",Glyph.Discover), Favorites("喜欢",Glyph.Heart), Queue("歌单",Glyph.Queue)
}

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
fun PlayerApp(model: PlayerViewModel, playerRequest: Int = 0, refraction: Boolean = true) {
    val state by model.screenState.collectAsStateWithLifecycle()
    val playlistTarget by model.playlistTarget.collectAsStateWithLifecycle()
    val downloadPlan by model.downloadPlan.state.collectAsStateWithLifecycle()
    val toolState by model.tools.state.collectAsStateWithLifecycle()
    val onlineState by model.online.state.collectAsStateWithLifecycle()
    val update by model.maintenance.update.collectAsStateWithLifecycle()
    val incoming by model.incoming.state.collectAsStateWithLifecycle()
    val notices = remember { NoticeHost() }
    NoticeTimer(notices)
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val pager = rememberPagerState { Destination.entries.size }
    var filterPage by remember { mutableStateOf<Destination?>(null) }
    val tab = filterPage ?: Destination.entries[pager.settledPage]
    LaunchedEffect(filterPage, pager.settledPage) {
        filterPage?.let { if (pager.settledPage != it.ordinal) pager.requestScrollToPage(it.ordinal) }
    }
    val motionEnabled = rememberUiMotion(state.lowEffects)
    val scope = rememberCoroutineScope()
    var tabScroll by remember { mutableStateOf<Job?>(null) }
    fun chooseTab(next: Destination) {
        tabScroll?.cancel()
        tabScroll = scope.launch {
            if (motionEnabled) pager.animateScrollToPage(next.ordinal, animationSpec = tween(280, easing = MotionEase))
            else pager.scrollToPage(next.ordinal)
        }
    }
    val pageState=rememberSaveableStateHolder()
    var routes by rememberSaveable { mutableStateOf(listOf<String>()) }
    fun leaveHome() {
        tabScroll?.cancel()
        if (routes.isEmpty() && pager.isScrollInProgress) pager.requestScrollToPage(pager.currentPage)
    }
    LaunchedEffect(playerRequest) {
        if (playerRequest > 0) { leaveHome(); routes = listOf("player") }
    }
    val route=routes.lastOrNull()
    LaunchedEffect(model) { model.feedback.collect(notices::show) }
    LaunchedEffect(toolState.error, toolState.notice) {
        (toolState.error ?: toolState.notice)?.let { notices.show(UiFeedback(it)); model.tools.dismissMessage() }
    }
    LaunchedEffect(onlineState.actionError, onlineState.notice) {
        (onlineState.actionError ?: onlineState.notice)?.let { notices.show(UiFeedback(it)); model.online.dismiss() }
    }
    LaunchedEffect(state.error) {
        state.error?.let { notices.show(UiFeedback(it)); model.showError(null) }
    }
    val maintenance by model.maintenance.state.collectAsStateWithLifecycle()
    LaunchedEffect(maintenance.error, maintenance.notice) {
        (maintenance.error ?: maintenance.notice)?.let { notices.show(UiFeedback(it)); model.maintenance.dismiss() }
    }
    LaunchedEffect(onlineState.accountNotice) {
        onlineState.accountNotice?.let { notices.show(UiFeedback(it)); model.online.dismissAccountFeedback() }
    }
    fun open(page: String) {
        if (page == "discover") {
            tabScroll?.cancel()
            pager.requestScrollToPage(Destination.Discover.ordinal)
            routes = emptyList()
        } else {
            leaveHome()
            routes = routes + page
        }
    }
    fun back() {
        // The account shortcut belongs to Discover, even if the pager was detached while signing in.
        if (routes.singleOrNull() == "online-source/account") open("discover")
        else routes = routes.dropLast(1)
    }
    var librarySearch by rememberSaveable { mutableStateOf("") }
    var streamDialog by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable { mutableStateOf("") }
    var importDialog by rememberSaveable { mutableStateOf(false) }
    var rootToReplace by rememberSaveable { mutableStateOf<String?>(null) }
    var subtitleTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var subtitleTranslation by rememberSaveable { mutableStateOf(false) }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(),model::openDocuments)
    val directoryPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            val root = rootToReplace
            if (root != null) {
                model.maintenance.previewRoot(root, it)
                if (routes.lastOrNull() != "backup") open("backup")
            } else {
                model.tools.prepareRoot(it, null)
                if (routes.lastOrNull() != "directories") open("directories")
            }
        }
        rootToReplace=null
    }
    val subtitlePicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val version=subtitleTarget
        if(uri!=null&&version!=null) model.tools.attachSubtitle(version,subtitleTranslation,uri)
        subtitleTarget=null
    }
    val chooseDirectory:(String?)->Unit={id->
        rootToReplace=id
        directoryPicker.launch(toolState.roots.firstOrNull{it.id==id}?.treeUri?.let(Uri::parse))
    }
    val importAudio={importDialog=true}
    BackHandler(filterPage == null && (streamDialog || importDialog || route != null || librarySearch.isNotEmpty() || tab != Destination.Library || pager.isScrollInProgress)) {
        when { streamDialog->streamDialog=false;importDialog->importDialog=false;route!=null->back();tab==Destination.Library && librarySearch.isNotEmpty()->librarySearch="";else->chooseTab(Destination.Library) }
    }
    val sleepUi=androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("sleep-ui",0)
    var sleepNight by rememberSaveable { mutableStateOf(sleepUi.getBoolean("night",false)) }
    val dark=if(route=="sleep"&&sleepNight) true else when(state.theme){"light"->false;"dark"->true;else->isSystemInDarkTheme()}
    val colors = motionColors(remember(dark, state.colorPreset) { playerColors(dark, state.colorPreset) }, motionEnabled)
    val activity=LocalActivity.current as? ComponentActivity
    val isDetail = route?.startsWith("audio:") == true || route?.startsWith("online:") == true
    var statusOverCover by remember(route) { mutableStateOf(isDetail) }
    val darkBars = dark || route == "player" || route == "player-queue"
    LaunchedEffect(activity,darkBars,statusOverCover) {
        val style=if(darkBars) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT) else SystemBarStyle.light(android.graphics.Color.TRANSPARENT,android.graphics.Color.TRANSPARENT)
        activity?.enableEdgeToEdge(statusBarStyle = if (statusOverCover) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT) else style,
            navigationBarStyle = style)
    }
    MaterialTheme(colorScheme=colors, typography=PlayerTypography) {
        CompositionLocalProvider(LocalContentColor provides colors.onSurface, LocalUiMotion provides motionEnabled,
            LocalNoticeHost provides notices) {
        val backdrop=rememberGlassBackdrop(refraction)
        val depth = routes.size
        val density=LocalDensity.current
        val playlistDetail = route == "daily" || route?.startsWith("queue-group:") == true
        val dockVisible = (route == null || playlistDetail) && WindowInsets.ime.getBottom(density) == 0
        val detailMini=isDetail&&state.queue.isNotEmpty()&&WindowInsets.ime.getBottom(density)==0
        // Keep the exiting player's geometry and material until its own fade has finished.
        var lastDetail by remember { mutableStateOf(false) }
        val dockDetail = if (dockVisible || detailMini) detailMini else lastDetail
        SideEffect { lastDetail = dockDetail }
        val dockState = remember { androidx.compose.animation.core.MutableTransitionState(dockVisible || detailMini) }
        dockState.targetState = dockVisible || detailMini
        fun routeTitle(route: String?): String = settingsTitles[route] ?: when {
            route == "daily" -> "每日推荐"
            route == "queue-current" -> "当前队列"
            route?.startsWith("queue-group:") == true -> "歌单详情"
            route == "player" -> "正在播放"
            route == "history" -> "收听记录"
            route?.startsWith("online:") == true || route?.startsWith("audio:") == true -> "作品详情"
            route == "subtitles" -> "字幕"
            route == "bookmarks" -> "标记"
            route == "ab" -> "A–B 循环"
            route == "sleep" -> "睡眠定时"
            else -> tab.title
        }
        DisposableEffect(route == null && tab == Destination.Discover) {
            model.online.browsing(route == null && tab == Destination.Discover)
            onDispose { model.online.browsing(false) }
        }
        BoxWithConstraints(Modifier.fillMaxSize().background(colors.background)) {
            val shortWide=maxWidth>=600.dp && maxHeight<600.dp
            var controlHeightPx by remember(density.density,density.fontScale,shortWide) { mutableIntStateOf(0) }
            val controlHeight=with(density) { controlHeightPx.toDp() }.coerceAtLeast(64.dp)
            val measureControl: (androidx.compose.ui.unit.IntSize)->Unit = { if(it.height>controlHeightPx) controlHeightPx=it.height }
            RouteMotionHost(MotionDestination(route, depth), Modifier.fillMaxSize()
                .recordBackdrop(backdrop, (dockVisible || detailMini) && !state.lowEffects && Build.VERSION.SDK_INT >= 31, colors.background)) { destination ->
              val state = routeSnapshot(state)
              val route = destination.route
              val screenIdentity = route ?: "home"
              val immersive = route in setOf("player", "player-queue")
              val detailRoute = route?.startsWith("audio:") == true || route?.startsWith("online:") == true
              val title = routeTitle(route)
              val navigationInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
              val playlistRoute = route == "daily" || route?.startsWith("queue-group:") == true
              val bottom = if (detailRoute) navigationInset + (if (state.queue.isNotEmpty() && WindowInsets.ime.getBottom(density)==0) controlHeight + 8.dp else 0.dp)
                  else if (route == null || playlistRoute) navigationInset + 24.dp + controlHeight +
                  (if ((route == null || playlistRoute) && state.queue.isNotEmpty() && !shortWide) controlHeight + 12.dp else 0.dp) + 16.dp else 24.dp
              Column(Modifier.widthIn(max=if(immersive) 1600.dp else if(route==null||detailRoute)1200.dp else 720.dp).fillMaxSize()
                .then(if (immersive) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(
                    if (detailRoute) WindowInsetsSides.Horizontal else WindowInsetsSides.Top + WindowInsetsSides.Horizontal)))) {
                if (route != null && route != "sync" && !immersive && !detailRoute && !playlistRoute) RouteHeader(
                    if (route == "backup" && maintenance.preview != null) "恢复前核对" else title, ::back, settings = route in settingsTitles) {
                    if (route == "settings") GlyphButton(Glyph.Search, "搜索设置", { open("settings-search") })
                }
                if (route == null) {
                    HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth().imePadding(),
                        key = { Destination.entries[it].name },
                        userScrollEnabled = WindowInsets.ime.getBottom(density) == 0 && !streamDialog && !importDialog && filterPage == null,
                        flingBehavior = if (motionEnabled) PagerDefaults.flingBehavior(pager)
                            else PagerDefaults.flingBehavior(pager, snapAnimationSpec = snap())) { index ->
                        val page = Destination.entries[index]
                        pageState.SaveableStateProvider("home:${page.name}") {
                            // Prefetched pages expose controls only after the pager settles.
                            val accessibility = if (page == tab) Modifier else Modifier.clearAndSetSemantics { }
                            Column(Modifier.fillMaxSize().then(accessibility).testTag("home-page-${page.name}")) {
                                if (page == Destination.Discover) {
                                    HomeHeader {
                                        Text(page.title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge, maxLines = 1)
                                        GlyphButton(Glyph.Settings, "设置", { open("settings") })
                                    }
                                }
                                val filterVisibility: (Boolean) -> Unit = { showing ->
                                    if (showing) filterPage = page
                                    else if (filterPage == page) {
                                        pager.requestScrollToPage(page.ordinal)
                                        filterPage = null
                                    }
                                }
                                CompositionLocalProvider(LocalFilterVisibility provides filterVisibility, LocalSharedArtworkEnabled provides (page == tab)) {
                                    HomeRefresh(page, model, onlineState.loading, state.opening && page == tab) {
                                        when (page) {
                                            Destination.Library, Destination.Favorites -> CollectionPage(
                                                page == Destination.Favorites, state, model, librarySearch, { librarySearch = it }, bottom, importAudio,
                                                browseOnline = { chooseTab(Destination.Discover) }, open = ::open,
                                                active = page == tab && LocalRouteActive.current)
                                            Destination.Discover -> DiscoverPage(onlineState, model.online, bottom, state,
                                                active = page == tab && LocalRouteActive.current,
                                                openSiteAccount = { open("online-source/account") },
                                                download = { origin, id -> model.downloadPlan.open(origin = origin, sourceId = id) }) { origin, id -> open("online:${Uri.encode(origin)}:$id") }
                                            Destination.Queue -> QueueGroupsPage(state, model, bottom, ::open)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else Box(Modifier.weight(1f).fillMaxWidth().imePadding()) {
                    pageState.SaveableStateProvider("screen:$screenIdentity") {
                      CompositionLocalProvider(LocalSettingsPage provides (route in settingsTitles)) { when {
                        route=="effects" -> Box(Modifier.navigationBarsPadding()){DspPanel(state.dsp,state.connected,model::updateDsp,model::showError,{open("headphones")},
                            state.loudnessStatus,state.loudnessBusy,state.loudnessProgress,state.normalizationGainDb,state.queue.getOrNull(state.index)!=null,model::analyzeLoudness,state.headphones.automatic)}
                        route=="headphones" -> HeadphonePage(state,model,{open("effects")})
                        route=="system-media" -> SystemMediaPage(state,model)
                        route=="settings" || route=="settings-search" -> SettingsPage(state,model,toolState,
                            onlineState,maintenance,route=="settings-search",::open)
                        route=="floating-subtitles" -> FloatingSubtitlePage(model.floatingSubtitles, hiddenCurrent(state), toolState)
                        route=="appearance" -> AppearancePage(state,model)
                        route=="file-preferences" -> FilePreferencesPage(state,model)
                        route=="daily-settings" -> DailySettingsPage(model)
                        route=="daily" -> DailyPage(state, model, bottom, onlineState.account.apiBase, ::back, ::open) {
                            routes = emptyList()
                            chooseTab(Destination.Library)
                        }
                        route=="content-settings" -> ContentPreferencesPage(state,model,::open)
                        route=="queue-current" -> QueuePage(state,model,24.dp,locateCurrent=true,directControls=true)
                        route?.startsWith("queue-group:")==true -> SavedQueuePage(route.substringAfter(":"),state,model,bottom,::back,::open)
                        route=="history" -> HistoryPage(state,model,::open)
                        route=="backup" -> BackupPage(model.maintenance,chooseDirectory)
                        route=="sync" -> SyncPage(model, ::back)
                        route=="tasks" -> TaskCenterPage(state,model,::open)
                        route=="storage" -> StoragePage(model.maintenance,{open("downloads")})
                        route in setOf("updates", "updates/install") -> UpdatePage(model, confirmInstallOnOpen = route == "updates/install")
                        route in setOf("online-source","online-source/account") -> OnlineSourcePage(onlineState,model.online, openAccount = route == "online-source/account")
                        route?.startsWith("online:")==true -> {
                            val origin = remember(route) { Uri.decode(route.removePrefix("online:").substringBeforeLast(':')) }
                            val id = remember(route) { route.substringAfterLast(':') }
                            val workId = remember(route) { com.asmrplayer.android.library.LibraryIndex.id("asmr_one", origin, id) }
                            WorkDetailPage(state,model,workId,::open,::back,origin,id,bottom) { statusOverCover = it }
                        }
                        route=="directories" -> DirectoryPage(toolState,model.tools,chooseDirectory)
                        route=="subtitles" -> SubtitlePage(state,toolState,model,{open("subtitle-settings")})
                        route=="subtitle-settings" -> SubtitleSettingsPage(state,toolState,model.tools, floating=model.floatingSubtitles, openPage=::open) { version,translation ->
                            subtitleTarget=version;subtitleTranslation=translation;subtitlePicker.launch(arrayOf("*/*"))
                        }
                        route=="bookmarks" -> BookmarksPage(state,toolState,model)
                        route=="ab" -> AbLoopPage(state,model)
                        route=="sleep" -> SleepPage(state,model,sleepNight,{ sleepNight=it;sleepUi.edit().putBoolean("night",it).apply() })
                        route=="downloads" -> TaskCenterPage(state,model,::open,initialDownloads=true)
                        route in setOf("player","player-queue") -> FullPlayer(state,model,::open,::back, { version,translation -> subtitleTarget=version;subtitleTranslation=translation;subtitlePicker.launch(arrayOf("*/*")) })
                        route?.startsWith("audio:")==true -> {
                            val workId = remember(route) { route.removePrefix("audio:") }
                            val meta = state.metadata[workId]
                            val noTracks = state.lookup.byId[workId]?.versions.isNullOrEmpty()
                            val online = remember(workId, meta, noTracks) {
                                meta?.takeIf { it.sourceId.isNotBlank() && it.origin.isNotBlank() &&
                                    (noTracks || workId == com.asmrplayer.android.library.LibraryIndex.id("asmr_one", it.origin, it.sourceId)) }
                            }
                            WorkDetailPage(state,model,workId,::open,::back,online?.origin,online?.sourceId,bottom) { statusOverCover = it }
                        }
                      } }
                    }
                }
            }
            }
            if (state.opening && route != null) key(route) { RouteLoadingIndicator() }
            AnimatedVisibility(dockState, Modifier.align(Alignment.BottomCenter),
                enter = if (motionEnabled) fadeIn(tween(180)) + slideInVertically(tween(280, easing = MotionEase)) { it / 3 } else EnterTransition.None,
                exit = if (motionEnabled) fadeOut(tween(160)) + slideOutVertically(tween(240, easing = MotionEase)) { it / 3 } else ExitTransition.None) {
              Box(Modifier.widthIn(max=840.dp).fillMaxWidth().glassDockBounds(backdrop)
                .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(colors.background.copy(alpha=0f),colors.background.copy(alpha=.72f),colors.background.copy(alpha=.96f))))
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom+WindowInsetsSides.Horizontal))
                .padding(horizontal = if (dockDetail) 14.dp else 16.dp, vertical = if (dockDetail) 4.dp else 12.dp)) {
                val navigation: @Composable (Modifier) -> Unit = { modifier ->
                    LiquidNavigation(backdrop, state.lowEffects, pager, { next ->
                        if (playlistDetail) routes = emptyList()
                        chooseTab(next)
                    },
                        modifier.heightIn(min = controlHeight).onSizeChanged(measureControl))
                }
                val player: @Composable (Modifier) -> Unit = { modifier ->
                    MiniPlayer(backdrop, state, model, { open("player") },
                        modifier.heightIn(min = controlHeight).onSizeChanged(measureControl), detail = dockDetail)
                }
                if (state.queue.isEmpty()) {
                    navigation(Modifier.fillMaxWidth())
                } else {
                    PlayerDockLayout(!dockDetail, shortWide, Modifier.fillMaxWidth(),
                        player = { player(Modifier.fillMaxWidth()) }, navigation = { navigation(Modifier.fillMaxWidth()) })
                }
              }
            }
        }

        NoticeOverlay()
        if (lifecycleState == Lifecycle.State.RESUMED) {
            SyncConflictHost(model) { if (routes.lastOrNull() != "sync") open("sync") }
        }
        UpdateReminder(
            update = update,
            canShow = lifecycleState == Lifecycle.State.RESUMED && route == null && dockVisible &&
                filterPage == null && !pager.isScrollInProgress && !importDialog && !streamDialog &&
                !incoming.visible && !downloadPlan.visible && playlistTarget == null,
            startUpdate = {
                val phase = model.maintenance.update.value.phase
                if (phase == UpdatePhase.AVAILABLE) model.maintenance.downloadUpdate()
                open(if (phase == UpdatePhase.READY) "updates/install" else "updates")
            },
        )
        DownloadSelectionDialog(downloadPlan, model.downloadPlan::toggle, model.downloadPlan::close, model.downloadPlan::retry) {
            model.downloadPlan.confirm { open("downloads") }
        }
        playlistTarget?.let { selection ->
            PlayerSheet(if(selection.works != null) "加入作品集" else "加入音轨歌单", model::closePlaylistPicker,contentScrolls=true) {
                AddTracksToGroup(selection.ids, model, selection.works, model::closePlaylistPicker)
            }
        }
        IncomingDialog(incoming,model.incoming,state) { id -> open("online:${Uri.encode(onlineState.account.apiBase)}:$id") }
        if(streamDialog) PlayerAlertDialog(onDismissRequest={streamDialog=false},title={Text("播放在线音频")},text={
            OutlinedTextField(address,{address=it},label={Text("HTTPS 音频地址")},modifier=Modifier.fillMaxWidth())
        },confirmButton={MotionTextButton({if(model.openStream(address)){streamDialog=false;address="";open("player")}}){Text("播放链接")}},dismissButton={MotionTextButton({streamDialog=false}){Text("取消")}})
        if(importDialog) PlayerSheet("导入作品",{importDialog=false}) {
            SettingsLink("导入作品目录","选择文件夹，预览后加入音频库"){importDialog=false;chooseDirectory(null)}
            SettingsLink("打开音频文件","选择文件后直接播放"){importDialog=false;picker.launch(arrayOf("audio/*"))}
            SettingsLink("播放链接","输入 HTTPS 音频地址"){importDialog=false;streamDialog=true}
            SettingsLink("管理已授权目录",""){importDialog=false;open("directories")}
        }

        }
    }
}

@Composable
internal fun GlyphButton(glyph:Glyph,label:String,action:()->Unit,enabled:Boolean=true) {
    MotionIconButton(action,enabled=enabled,modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp).semantics{contentDescription=label}){AppGlyph(glyph)}
}

@Composable
fun ToggleRow(title:String,detail:String?,checked:Boolean,enabled:Boolean,onChange:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value=checked,enabled=enabled,role=Role.Switch,onValueChange=onChange).heightIn(min=52.dp).padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)){Text(title,style=MaterialTheme.typography.titleSmall);detail?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}}
        if (LocalSettingsPage.current) PreferenceSwitch(checked, enabled) else Switch(checked,null,enabled=enabled)
    }
}

@Composable
internal fun RouteHeader(title: String, back: () -> Unit, settings: Boolean = false, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = if (settings) 10.dp else 16.dp,
        vertical = if (settings) 0.dp else 4.dp).heightIn(min=56.dp),
        verticalAlignment=Alignment.CenterVertically) {
        GlyphButton(if (settings) Glyph.ArrowLeft else Glyph.Back, "返回", back)
        if (settings) Spacer(Modifier.width(5.dp))
        Text(title, Modifier.weight(1f).semantics { heading() }, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            style = if (settings) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge)
        actions()
    }
}
