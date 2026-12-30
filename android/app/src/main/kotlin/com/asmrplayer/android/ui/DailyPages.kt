package com.asmrplayer.android.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.PlayerScreenState
import com.asmrplayer.android.PlayerViewModel
import com.asmrplayer.android.R
import com.asmrplayer.android.data.*
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
private fun DailyCover(day: Long, modifier: Modifier) {
    val date = LocalDate.ofEpochDay(day)
    BoxWithConstraints(modifier.aspectRatio(1f).clip(RoundedCornerShape(14.dp)).background(Brush.verticalGradient(
        0f to Color(0xff382e62), .36f to Color(0xff8362bc), .57f to Color(0xffc483b7),
        .68f to Color(0xffffdfbe), 1f to Color(0xffc483b7)))) {
        Image(painterResource(R.drawable.daily_cover),null,Modifier.fillMaxSize())
        val side = maxWidth
        with(androidx.compose.ui.platform.LocalDensity.current) {
            Text("—  " + date.monthValue + " 月  —", Modifier.align(Alignment.TopCenter).padding(top=side*.085f),
                color=Color.White, fontSize=(side*.081f).toSp(), fontWeight=FontWeight.SemiBold, maxLines=1)
            Text(date.dayOfMonth.toString().padStart(2,'0'), Modifier.align(Alignment.TopCenter).padding(top=side*.155f),
                color=Color.White, fontSize=(side*.41f).toSp(), lineHeight=(side*.46f).toSp(), fontWeight=FontWeight.Bold)
        }
    }
}

@Composable
private fun currentDay(): Long {
    var day by remember { mutableLongStateOf(recommendationDay()) }
    LaunchedEffect(Unit) { while (true) { day = recommendationDay(); delay(15000) } }
    return day
}

@Composable
internal fun DailyTile(modifier: Modifier, open: () -> Unit) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(role=Role.Button,onClickLabel="打开每日推荐",
        onClick=open).padding(top=10.dp)) {
        DailyCover(currentDay(),Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("每日推荐", style=MaterialTheme.typography.titleSmall)
            AppGlyph(Glyph.Star,Modifier.size(16.dp),MaterialTheme.colorScheme.primary)
        }
        Text("每天 06:00 更新", color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun hasNetwork(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }
    fun online() = manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    var connected by remember(manager) { mutableStateOf(online()) }
    DisposableEffect(manager) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { connected = true }
            override fun onLost(network: Network) { connected = online() }
        }
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        manager.registerNetworkCallback(request,callback)
        onDispose { manager.unregisterNetworkCallback(callback) }
    }
    return connected
}

@Composable
private fun DailyFeedbackPanel(item: DailyPick, busy: Boolean, recorded: Boolean, close: () -> Unit, change: (String,String,String) -> Unit) {
    val c = MaterialTheme.colorScheme
    var choose by remember(item.key) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().background(c.primaryContainer.copy(alpha=.52f),RoundedCornerShape(16.dp))
        .padding(horizontal=12.dp,vertical=6.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text(if (recorded) "已更新推荐偏好" else "已移除《" + item.title + "》",Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
            TextButton({ change("undo","","") }, enabled=!busy) { Text("撤销") }
            GlyphButton(Glyph.Close,"关闭反馈",close)
        }
        if (recorded) return@Column
        val choices = when (choose) {
            "tag" -> item.tags.map { Triple(it,"tag",it) }
            "voice" -> item.voices.map { Triple(it,"voice",it) }
            else -> buildList {
                if (item.tags.isNotEmpty()) add(Triple("少推荐某个标签","tag",""))
                if (item.voices.isNotEmpty()) add(Triple("少推荐某位声优","voice",""))
                if (item.circle.isNotBlank()) add(Triple("少推荐这个社团","circle",item.circle))
                add(Triple("已经听过","heard",""))
            }
        }
        if (choose.isNotEmpty()) TextButton({ choose = "" }) { Text("返回原因列表") }
        choices.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                row.forEach { (label,kind,value) ->
                    OutlinedButton({ if (value.isBlank() && kind != "heard") choose = kind else change("reason",kind,value) },
                        Modifier.weight(1f),enabled=!busy,contentPadding=PaddingValues(7.dp)) {
                        Text(label,style=MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun DailyRow(p: DailyPick, favorite: Boolean?, busy: Boolean, stale: Boolean,
    open: () -> Unit, play: () -> Unit, like: (Boolean) -> Unit, reject: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min=78.dp),verticalAlignment=Alignment.CenterVertically) {
        Box(Modifier.size(54.dp).clip(RoundedCornerShape(10.dp)).clickable(enabled=!busy,role=Role.Button,onClick=play)
            .semantics { contentDescription = "播放 " + p.title }) {
            AudioArtwork(Modifier.fillMaxSize(),p.cover,workId=p.workId,shape=RoundedCornerShape(10.dp))
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha=.22f)),contentAlignment=Alignment.Center) {
                AppGlyph(Glyph.Play,Modifier.size(19.dp),Color.White,filled=true)
            }
        }
        Column(Modifier.weight(1f).clickable(role=Role.Button,onClickLabel="打开作品详情",onClick=open)
            .padding(horizontal=12.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(p.title,style=MaterialTheme.typography.titleSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(p.why,Modifier.weight(1f,fill=false),color=c.onSurfaceVariant,style=MaterialTheme.typography.bodySmall,
                    maxLines=2,overflow=TextOverflow.Ellipsis)
                p.score?.let { score ->
                    AppGlyph(Glyph.Star,Modifier.size(14.dp),Color(0xffd49b49),filled=true)
                    Text(String.format(Locale.ROOT,"%.2f",score),style=MaterialTheme.typography.bodySmall,color=c.onSurfaceVariant)
                }
            }
        }
        val liked = favorite == true
        MotionIconToggleButton(checked=liked, onCheckedChange=like, enabled=favorite != null && !busy && !stale,
            modifier=Modifier.size(48.dp).semantics {
                contentDescription = (if (liked) "取消喜欢 " else "喜欢 ") + p.title
            }) {
            AppGlyph(Glyph.ThumbsUp,filled=liked)
        }
        GlyphButton(Glyph.ThumbsDown,"不喜欢 " + p.title,reject,enabled=!busy && !stale)
    }
    HorizontalDivider(color=c.outlineVariant.copy(alpha=.42f))
}
@UnstableApi
@Composable
internal fun DailyPage(state: PlayerScreenState, model: PlayerViewModel, bottom: Dp, origin: String,
    back: () -> Unit, open: (String) -> Unit, library: () -> Unit) {
    val options by model.daily.options.collectAsStateWithLifecycle()
    val source by model.daily.scopeKey.collectAsStateWithLifecycle(initialValue=null)
    val syncRevision by model.daily.syncRevision.collectAsStateWithLifecycle(initialValue=null)
    val online = hasNetwork()
    val today = currentDay()
    val enabled = options.enabled
    val list = rememberLazyListState()
    var request by remember { mutableIntStateOf(0) }
    var feed by remember(source,enabled,request,syncRevision) { mutableStateOf<DailyFeed?>(null) }
    var feedback by remember(source,enabled,request,syncRevision) { mutableStateOf<DailyPick?>(null) }
    var recorded by remember(source,enabled,request,syncRevision) { mutableStateOf(false) }
    var failure by remember(source,enabled,request,syncRevision) { mutableStateOf<String?>(null) }
    var busy by remember(source,enabled,request,syncRevision) { mutableStateOf(true) }
    var saveName by remember(source,enabled,request,syncRevision) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(feedback?.key) {
        if (feedback != null) list.scrollToItem(1)
    }
    val current = feed
    val favorites by remember(model.daily, current?.items, origin) {
        model.daily.favoriteKeys(current?.items.orEmpty(),origin)
    }.collectAsStateWithLifecycle(initialValue=null)
    val day = current?.day ?: today
    val date = LocalDate.ofEpochDay(day)
    val stale = day != today
    val count = current?.items?.size ?: 0
    val canPlay = !busy && count > 0 && state.connected
    LaunchedEffect(source,enabled,request,syncRevision) {
        if (source == null || syncRevision == null) return@LaunchedEffect
        if (!enabled) { back(); return@LaunchedEffect }
        try {
            val fresh = model.daily.feed(forceOffline=!online)
            if (fresh.scope == source) feed = fresh
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure = "无法载入每日推荐，请重试。" }
        finally { busy = false }
    }
    LaunchedEffect(online) {
        if (!online && feed?.offline == false) request++
    }
    fun act(block: suspend (DailyFeed) -> Unit) {
        if (current == null || busy) return
        busy = true
        failure = null
        scope.launch {
            try { block(current) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { model.feedback((e as? IllegalStateException)?.message ?: "操作失败，请重试。") }
            finally { busy = false }
        }
    }
    fun play(append: Boolean = false, shuffle: Boolean = false, key: String? = null) = act { snapshot ->
        val ids = model.daily.versions(snapshot,state.filePreferences,shuffle,key)
        if (append) model.enqueue(ids) else model.playGroup(ids)
    }
    PlaylistSurface {
        Column {
            RouteHeader("我的歌单",back) {
                if (busy && current != null && !state.opening) LoadingRing(modifier = Modifier.size(40.dp))
                GlyphButton(Glyph.Sliders,"每日推荐设置",{ open("daily-settings") })
            }
            LazyColumn(Modifier.fillMaxSize().padding(bottom=bottom),state=list,
                contentPadding=PaddingValues(start=18.dp,end=18.dp,top=8.dp,bottom=14.dp)) {
                item {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val compact = maxWidth < 276.dp
                        Column {
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(if(compact) 12.dp else 18.dp)) {
                                DailyCover(day,Modifier.width(if (compact) 78.dp else 106.dp))
                                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                                    val weekday = "一二三四五六日"[date.dayOfWeek.value-1]
                                    Text(date.monthValue.toString() + " 月 " + date.dayOfMonth + " 日　星期" + weekday,
                                        style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
                                    Text("每日推荐",style=if(compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
                                    Text((if (current == null) "" else "$count 部作品　") + "06:00 更新",
                                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Row(Modifier.fillMaxWidth().padding(vertical=14.dp),verticalAlignment=Alignment.CenterVertically) {
                                Button({ play() },Modifier.weight(1f),enabled=canPlay,contentPadding=PaddingValues(8.dp)) {
                                    if (!compact) {
                                        AppGlyph(Glyph.Play,Modifier.size(17.dp),filled=true)
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    Text("播放全部")
                                }
                                GlyphButton(Glyph.Shuffle,"随机播放",{ play(shuffle=true) },canPlay)
                                GlyphButton(Glyph.ListPlus,"全部加入队列",{ play(append=true) },canPlay)
                                GlyphButton(Glyph.FolderPlus,"另存为作品集",{ saveName = "每日推荐 $date" },!busy && count > 0)
                            }
                            if (busy && current == null) LoadingRing()
                        }
                    }
                }
                if (stale || current?.offline == true) item {
                    Row(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text(if (stale) "今天的推荐已更新" else "离线推荐 · 仅本机可播",Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
                        TextButton({ request++ },enabled=!busy && (stale || online)) {
                            Text(if (stale) "查看今日推荐" else if (online) "查看在线推荐" else "等待联网")
                        }
                    }
                }
                feedback?.let { p ->
                    item(key="feedback") {
                        DailyFeedbackPanel(p,busy,recorded,{ feedback = null }) { action, kind, value ->
                            act { snapshot ->
                                feed = model.daily.change(snapshot,p.key,action,kind,value)
                                recorded = action == "reason"
                                if (!recorded) feedback = null
                            }
                        }
                    }
                }
                if (count == 0 && !busy && source != null) item {
                    EmptyContent(failure ?: "暂时没有可推荐的作品","可以重试，或到音频库添加未听过的作品。",Glyph.Headphones)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.Center) {
                        TextButton({ request++ }) { Text("重试") }
                        TextButton(library) { Text("打开音频库") }
                    }
                }
                items(current?.items.orEmpty(), key={ it.key }) { p ->
                    DailyRow(p,favorites?.contains(p.key),busy,stale,open={
                        open(if (p.sourceId != null) "online:" + Uri.encode(origin) + ":" + p.sourceId else "audio:" + p.workId)
                    },play={ play(key=p.key) },like={ liked ->
                        act { snapshot -> model.daily.setFavorite(snapshot,p.key,liked) }
                    },reject={
                        act { snapshot ->
                            feed = model.daily.change(snapshot,p.key,"reject")
                            recorded = false
                            feedback = p
                        }
                    })
                }
            }
        }
    }
    saveName?.let { name ->
        PlayerAlertDialog(onDismissRequest={ if (!busy) saveName = null },
            title={ Text("另存为作品集") },
            text={ OutlinedTextField(name,{ saveName = it.take(80) },enabled=!busy,label={ Text("作品集名称") },singleLine=true) },
            confirmButton={ TextButton({
                act { snapshot ->
                    model.daily.save(snapshot,name.trim())
                    model.queueGroups.refresh()
                    saveName = null
                    model.feedback("已另存为作品集")
                }
            },enabled=!busy && name.isNotBlank()) { Text("保存") } },
            dismissButton={ TextButton({ saveName = null },enabled=!busy) { Text("取消") } })
    }
}

@UnstableApi
@Composable
internal fun DailySettingsPage(model: PlayerViewModel) {
    val repository = model.daily
    val options by repository.options.collectAsStateWithLifecycle()
    val source by repository.scopeKey.collectAsStateWithLifecycle(initialValue=null)
    val syncedPreferences by repository.syncedPreferences.collectAsStateWithLifecycle(initialValue=null)
    var tags by remember(source) { mutableStateOf(emptyList<String>()) }
    var negative by remember(source) { mutableStateOf(emptyList<DailyFeedback>()) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reset by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(source,revision,syncedPreferences) {
        if (source != null && syncedPreferences != null) {
            try {
                val (labels,feedback) = repository.preferences()
                tags = labels
                negative = feedback
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { model.feedback("无法读取推荐偏好") }
        }
    }
    fun change(next: DailyOptions = options, restore: String? = null) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (restore != null) repository.restore(restore) else repository.configure(next,reset)
                reset = false
                revision++
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { model.feedback("无法保存推荐偏好") }
            finally { busy = false }
        }
    }
    LazyColumn(Modifier.navigationBarsPadding(),contentPadding=PageSpace.padding,verticalArrangement=Arrangement.spacedBy(14.dp)) {
        item {
            PreferencePanel {
                SettingsToggle("启用每日推荐",options.enabled,"在作品集首位显示，每天 06:00 更新。",Glyph.Star,enabled=!busy) {
                    change(options.copy(enabled=it))
                }
            }
        }
        item { SettingsNote("启用后会向 ASMR.one 发送兴趣标签。点赞会加入「喜欢」。开启跨设备同步后，会合并实际收听时长和「不喜欢」等反馈。每日列表由本机生成。") }
        item {
            PreferenceSection("推荐内容","下一期生效") {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Text("每日数量")
                    PreferenceSegments(listOf(6,12,18),options.count,{ "$it 部" },!busy) { change(options.copy(count=it)) }
                    Text("探索新内容")
                    PreferenceSegments(listOf(0,1,2),options.explore,{ listOf("保守","适中","更多")[it] },!busy) { change(options.copy(explore=it)) }
                }
            }
        }
        item {
            PreferencePanel {
                SettingsToggle("离线时从音频库补充",options.offline,"断网时保留可播放的作品，再从已导入和已下载的作品中补充。",Glyph.Download,enabled=!busy) {
                    change(options.copy(offline=it))
                }
            }
        }
        item {
            PreferenceSection("推荐偏好") {
                SettingsRow(Glyph.Headphones,"常听标签",detail=tags.joinToString("、").ifEmpty { "收听一段时间后会显示在这里。" },arrow=false)
                PreferenceLine()
                SettingsRow(Glyph.ThumbsDown,"不喜欢与已听过",negative.size.toString(),arrow=false,
                    trailing={ AppGlyph(if (expanded) Glyph.ChevronDown else Glyph.ChevronRight) }) { expanded = !expanded }
            }
        }
        if (expanded) items(negative,key={ it.item.key }) { entry ->
            PreferencePanel {
                SettingsRow(null,entry.item.title,"恢复",detail=when {
                    entry.kind == "heard" -> "已经听过"
                    entry.value.isNotBlank() -> "少推荐 " + entry.value
                    else -> "不喜欢"
                },enabled=!busy,arrow=false) { change(restore=entry.item.key) }
            }
        }
        item { PreferencePanel { SettingsRow(Glyph.Refresh,"重置推荐偏好",warning=true,enabled=!busy) { reset = true } } }
    }
    if (reset) SettingsConfirm(Glyph.Refresh,"重置推荐偏好？",
        "清除推荐统计、排除记录和今日推荐。其他设备下次同步时也会重置。保留收听进度、喜欢、歌单和播放队列。此操作无法撤销。","确认重置",
        cancel={ if (!busy) reset = false },enabled=!busy) { change() }
}
