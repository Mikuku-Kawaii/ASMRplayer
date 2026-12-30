package com.asmrplayer.android.ui

import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.*
import com.asmrplayer.android.data.CollectionWork
import com.asmrplayer.android.data.QueueGroup
import kotlinx.coroutines.launch

@Composable
private fun NewPlaylistDialog(label: String, busy: Boolean, error: String?, create: (String) -> Unit, cancel: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    val canCreate = name.isNotBlank() && !busy
    val submit = { if (canCreate) create(name.trim()) }
    PlayerAlertDialog(
        onDismissRequest = { if (!busy) cancel() },
        title = { Text("新建$label") },
        text = {
            OutlinedTextField(name, { name = it.take(80) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                label = { Text("歌单名称") }, isError = error != null,
                supportingText = if (error != null) ({ Text(error) }) else null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }))
        },
        confirmButton = { MotionTextButton(submit, enabled = canCreate) { Text("创建") } },
        dismissButton = { MotionTextButton(cancel, enabled = !busy) { Text("取消") } }
    )
}

@Composable
private fun GroupFeedback(data: QueueGroupState) {
    data.error?.let { Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall) }

}

@UnstableApi
@Composable
internal fun QueueGroupsPage(state: PlayerScreenState, model: PlayerViewModel, bottom: Dp, open: (String) -> Unit) {
    val data by model.queueGroups.state.collectAsStateWithLifecycle()
    var creating by rememberSaveable { mutableStateOf(false) }
    var category by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val dailyOptions by model.daily.options.collectAsStateWithLifecycle()
    val counts = remember(data.groups,dailyOptions.enabled) {
        val works = data.groups.count { it.isWorks }
        (works + if (dailyOptions.enabled) 1 else 0) to (data.groups.size - works)
    }
    val works = category ?: (counts.second == 0 && counts.first > 0)
    val motion = LocalUiMotion.current
    val entrance = Modifier.sectionEntrance(works, if (works) 0 else 1)
    val label = if (works) "作品集" else "音轨歌单"
    val groups = remember(data.groups, works) { data.groups.filter { it.isWorks == works } }
    val current = if (works) state.currentWork?.id else state.queue.getOrNull(state.index)?.id
    val playing = state.playRequested && !state.ended && !hiddenCurrent(state)
    val playingGroup = remember(groups, current, playing, state.queue) {
        if (playing && current != null) {
            // A version can belong to multiple playlists. Don't light up every matching cover.
            val matches = groups.filter { current in it.ids() }
            matches.singleOrNull() ?: if (works) null else {
                val queue = state.queue.map { it.id }
                matches.singleOrNull { it.ids() == queue }
            }
        } else null
    }
    if (creating) NewPlaylistDialog(label, data.busy, data.error, { name ->
        model.queueGroups.create(name, works = if (works) emptyList() else null) { id ->
            creating = false
            open("queue-group:$id")
        }
    }, { creating = false })

    PlaylistSurface {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val scale = LocalDensity.current.fontScale
            val columns = when {
                maxWidth >= 600.dp -> GridCells.Adaptive(160.dp * scale.coerceIn(1f, 1.6f))
                scale > 1.6f || maxWidth < 310.dp -> GridCells.Fixed(1)
                else -> GridCells.Fixed(2)
            }
            Column {
                HomeHeader {
                    Text("我的歌单", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    GlyphButton(Glyph.Plus, "新建$label", {
                        category = works
                        creating = true
                    }, enabled = !data.busy && !creating)
                    GlyphButton(Glyph.Settings, "设置", { open("settings") })
                }
                LazyVerticalGrid(columns, Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom),
                    horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item(span = { GridItemSpan(maxLineSpan) }, contentType = "queue") {
                        PlaylistQueueLink(state, open)
                    }
                    item(span = { GridItemSpan(maxLineSpan) }, contentType = "tabs") {
                        PageTabs(works, listOf(true to "作品集", false to "音轨歌单"),
                            counts = mapOf(true to counts.first, false to counts.second)) { category = it }
                    }
                    if (data.error != null) item(span = { GridItemSpan(maxLineSpan) }) { GroupFeedback(data) }
                    if (!data.ready && data.error == null) item(span = { GridItemSpan(maxLineSpan) }) { LoadingRing() }
                    if (works && dailyOptions.enabled) item(key = "daily", contentType = "daily") {
                        DailyTile(entrance) { open("daily") }
                    }
                    if (data.ready && groups.isEmpty() && !(works && dailyOptions.enabled) && !creating) item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(entrance) {
                            EmptyContent("还没有$label", if (works) "点击右上角加号新建作品集，或从音频库和发现添加整部作品。"
                                else "点击右上角加号新建歌单，或从作品详情挑选音轨。", Glyph.Queue)
                        }
                    }
                    items(groups, key = { it.id }, contentType = { "playlist" }) { group ->
                        val tile = if (motion) Modifier.animateItem(fadeInSpec = tween(160),
                            placementSpec = tween(240, easing = MotionEase), fadeOutSpec = tween(110)) else Modifier
                        PlaylistTile(group, state, playing = group == playingGroup, modifier = tile.then(entrance),
                            open = { open("queue-group:${group.id}") },
                            play = { append -> model.playSaved(group, append = append) })
                    }
                }
            }
        }
    }
}

@UnstableApi
@Composable
internal fun SavedQueuePage(id: String, state: PlayerScreenState, model: PlayerViewModel, bottom: Dp,
    back: () -> Unit, open: (String) -> Unit) {
    val data by model.queueGroups.state.collectAsStateWithLifecycle()
    val group = data.groups.firstOrNull { it.id == id }
    if (group == null) {
        Column {
            RouteHeader("我的歌单", back)
            GroupFeedback(data)
            if (data.ready) EmptyContent("歌单不存在", "返回歌单页查看其他歌单。", Glyph.Folder)
            else if (data.error == null) LoadingRing()
        }
        return
    }
    val ids = remember(group) { group.ids() }
    val info = rememberPlaylistInfo(group, state)
    val collection by model.collections.state.collectAsStateWithLifecycle()
    val history = remember(collection.history, group.isWorks) {
        if (group.isWorks) collection.history.groupBy { it.workId } else emptyMap()
    }
    val positions = remember(collection.history, group.isWorks) {
        if (group.isWorks) emptyMap() else collection.history.associateBy { it.versionId }
    }
    val compatible = data.groups.filter { it.isWorks == group.isWorks }
    val itemName = if (group.isWorks) "作品" else "音轨"
    var converting by rememberSaveable(id) { mutableStateOf(false) }
    LaunchedEffect(id) { model.queueGroups.touch(id) }
    var picker by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var editing by rememberSaveable(id) { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var name by remember(group.name) { mutableStateOf(group.name) }
    val list = rememberLazyListState()
    val motion = LocalUiMotion.current
    val scope = rememberCoroutineScope()
    var dragging by remember(ids) { mutableIntStateOf(-1) }
    var target by remember(ids) { mutableIntStateOf(-1) }
    var dragY by remember { mutableFloatStateOf(0f) }
    val canPlay = state.connected && info.playable > 0
    LaunchedEffect(ids.isEmpty()) { if (ids.isEmpty()) editing = false }
    androidx.activity.compose.BackHandler(editing || renaming) {
        if (renaming) { renaming = false; name = group.name } else editing = false
    }
    PlaylistSurface {
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                GlyphButton(Glyph.Back, "返回", back)
                Text("我的歌单", Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                if (editing) MotionTextButton({ editing = false }) { Text("完成") }
                GlyphButton(Glyph.More, "歌单操作", { options = true }, !data.busy)
            }
            MotionReveal(renaming) {
                Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(name, { name = it.take(80) }, Modifier.weight(1f), singleLine = true, label = { Text("歌单名称") })
                    GlyphButton(Glyph.Check, "保存名称", { model.queueGroups.rename(id, name.trim()) { renaming = false } }, name.isNotBlank() && !data.busy)
                    GlyphButton(Glyph.Close, "取消修改", { renaming = false; name = group.name })
                }
            }
            LazyColumn(Modifier.weight(1f), state = list,
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottom)) {
                item(contentType = "header") {
                    GroupFeedback(data)
                    PlaylistHeader(group, info, state.libraryReady)
                    PlaylistActions(ids.isEmpty(), canPlay, data.busy, editing, itemName,
                        play = { model.playSaved(group) }, append = { model.playSaved(group, append = true) },
                        add = { picker = true }, edit = { editing = !editing })
                }
                if (ids.isEmpty()) item { EmptyContent("还没有$itemName", "从音频库选择要加入的$itemName。", Glyph.Queue) }
                itemsIndexed(ids, key = { _, version -> version }, contentType = { _, _ -> "member" }) { index, version ->
                    val work = if (group.isWorks) state.lookup.byId[version] else state.lookup.forVersion(version)
                    val entry = work?.versions?.firstOrNull { it.id == version }
                    val hidden = work != null && !visibleRating(work.rating, state)
                    val current = !hidden && (if (group.isWorks) state.currentWork?.id else state.queue.getOrNull(state.index)?.id) == version
                    val title = when {
                        hidden -> "内容已隐藏"
                        group.isWorks -> work?.title ?: "作品待匹配"
                        else -> entry?.title?.let(::trackDisplayTitle) ?: "音轨待匹配"
                    }
                    val heard = history[work?.id].orEmpty()
                    val subtitle = when {
                        hidden -> "受内容显示设置限制"
                        work == null || (!group.isWorks && entry?.available != true) -> "暂不可用"
                        !group.isWorks -> listOfNotNull(work.title, entry?.format?.uppercase()).joinToString(" · ")
                        heard.isEmpty() -> "未收听"
                        work.versions.isNotEmpty() && work.versions.map { it.trackId }.distinct().all { chapter ->
                            work.versions.any { v -> v.trackId == chapter && heard.any { it.versionId == v.id && it.completed } }
                        } -> "已听完"
                        else -> "听到 " + time(heard.first().positionMs)
                    }
                    val canOpen = if (group.isWorks) work != null && !hidden else state.connected && !hidden && entry?.available == true
                    fun openItem() { if (group.isWorks) open("audio:$version") else model.playSaved(group, start = version) }
                    val menu: CardMenu = { close ->
                        if (group.isWorks) CardAction("作品详情", close, canOpen) { openItem() }
                        else {
                            CardAction("从此音轨播放", close, canOpen) { openItem() }
                            CardAction("下一首播放", close, canOpen) { model.enqueue(listOf(version), true) }
                            CardAction("加入音轨歌单", close, entry != null && !hidden) { model.choosePlaylist(listOf(version)) }
                        }
                        CardAction("编辑歌单", close) { editing = true }
                    }
                    PlaylistMemberRow(
                        index, ids.lastIndex, work?.takeUnless { hidden }, title,
                        if (dragging == index) "松开移至第 ${target + 1} 项" else subtitle,
                        if (group.isWorks || hidden || entry == null) null
                        else state.trackProgress(current, model.positionMs, entry.durationMs, positions[version]),
                        current, current && state.playRequested && !state.ended, canOpen, editing,
                        modifier = if (motion) Modifier.animateItem(fadeInSpec = tween(150),
                            placementSpec = tween(230, easing = MotionEase), fadeOutSpec = tween(110)) else Modifier,
                        dragging = dragging == index, target = dragging >= 0 && dragging != index && target == index,
                        open = ::openItem, menu = menu
                    ) {
                        GlyphButton(Glyph.Close, "移出歌单", { model.queueGroups.remove(id, version) }, !data.busy)
                        if (ids.size > 1) Box(Modifier.size(48.dp).semantics {
                            contentDescription = "按住拖动调整顺序"
                            if (!data.busy) customActions = listOfNotNull(
                                if (index > 0) CustomAccessibilityAction("上移") { model.queueGroups.move(id, version, index-1, ids); true } else null,
                                if (index < ids.lastIndex) CustomAccessibilityAction("下移") { model.queueGroups.move(id, version, index+1, ids); true } else null)
                        }.pointerInput(ids, data.busy) {
                            if (!data.busy) detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    dragging = index
                                    target = index
                                    dragY = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == version }?.let { it.offset + it.size / 2f } ?: 0f
                                },
                                onDragCancel = { dragging = -1 },
                                onDragEnd = {
                                    if (target in ids.indices && target != index) model.queueGroups.move(id, version, target, ids)
                                    dragging = -1
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragY += amount.y
                                    val layout = list.layoutInfo
                                    val hit = layout.visibleItemsInfo.firstOrNull { dragY >= it.offset && dragY < it.offset + it.size }
                                    // The scrolling cover is not a member. Always resolve a drag by member key.
                                    val key = hit?.key as? String
                                    if (key != null) target = ids.indexOf(key).coerceAtLeast(0)
                                    val edge = 48.dp.toPx()
                                    if (dragY > layout.viewportEndOffset - edge) scope.launch { list.scrollBy(edge / 3) }
                                    else if (dragY < edge) scope.launch { list.scrollBy(-edge / 3) }
                                })
                        }, contentAlignment = Alignment.Center) { AppGlyph(Glyph.Drag, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
    }
    if(picker)PlayerSheet("添加$itemName",{picker=false},contentScrolls=true) {
        val choices=remember(state.lookup,state.showNsfw,state.includeUnrated,group.isWorks) {
            state.library.filter { it.inLibrary && visibleRating(it.rating,state) }.flatMap { w ->
                if(group.isWorks) listOf(PlaylistChoice(w.id,w.title,w.code.orEmpty()))
                else w.versions.filter { it.available }.map { PlaylistChoice(it.id,trackDisplayTitle(it.title),w.title+" · "+it.format.uppercase()) }
            }
        }
        PlaylistMemberChoices(choices,ids,data.busy,"添加",if(group.isWorks) Int.MAX_VALUE else 500) { selected ->
            model.queueGroups.addSelection(group,if(group.isWorks) emptyList() else selected,if(group.isWorks) selected.map(::CollectionWork) else null) { picker=false }
        }
    }
    if(converting) ConvertPlaylist(group,state,model,{converting=false}) { newId -> converting=false;open("queue-group:$newId") }
    if(options)PlayerSheet("歌单操作",{options=false}) {
        if(!group.isWorks && ids.isNotEmpty())SettingsLink("整理为作品集","按所属作品另存"){options=false;converting=true}
        if (ids.isNotEmpty()) SettingsLink(if (editing) "完成编辑" else "编辑歌单", "移出条目或调整播放顺序") { options = false; editing = !editing }
        SettingsLink("重命名",""){options=false;renaming=true}
        if(compatible.indexOf(group)>0)SettingsLink("上移歌单",""){model.queueGroups.moveGroup(id,-1);options=false}
        if(compatible.indexOf(group)<compatible.lastIndex)SettingsLink("下移歌单",""){model.queueGroups.moveGroup(id,1);options=false}
        SettingsLink("删除歌单","保留音频文件与当前播放队列"){model.queueGroups.delete(group){options=false;back()}}
    }
}

internal data class PlaylistChoice(val id:String,val title:String,val subtitle:String)

@Composable
internal fun PlaylistMemberChoices(choices:List<PlaylistChoice>, existing:List<String>, busy:Boolean, verb:String, max:Int,
    initiallySelected:List<String> = emptyList(), enabled:Boolean = true, submit:(List<String>)->Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(initiallySelected) }
    val filtered=remember(query,choices) { choices.filter { it.title.contains(query.trim(),true) || it.subtitle.contains(query.trim(),true) } }
    Column(Modifier.fillMaxWidth()) {
        PageSearch(query,{query=it},"搜索名称")
        LazyColumn(Modifier.weight(1f,fill=false)) {
            if(filtered.isEmpty()) item { Text("没有符合条件的条目",Modifier.padding(vertical=12.dp)) }
            items(filtered,key={it.id}) { choice ->
                val included=choice.id in existing
                val checked=choice.id in selected
                val editable=!busy && !included && (checked || existing.size+selected.size<max)
                val selectedColor = if (checked) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent
                Row(Modifier.fillMaxWidth().background(motionColor(selectedColor), androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                    .clickable(enabled=editable){selected=if(checked) selected-choice.id else selected+choice.id}.padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(included || checked,null,enabled=editable)
                    Column(Modifier.weight(1f)) {
                        Text(choice.title,maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                        Text(if(included) "已加入" else choice.subtitle,style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        MotionButton({submit(choices.map { it.id }.filter { it in selected })},Modifier.fillMaxWidth().padding(vertical=8.dp),enabled=enabled && !busy && selected.isNotEmpty()){Text("$verb（${selected.size}）")}
    }
}

@UnstableApi
@Composable
private fun ConvertPlaylist(group:QueueGroup,state:PlayerScreenState,model:PlayerViewModel,close:()->Unit,done:(String)->Unit) {
    val data by model.queueGroups.state.collectAsStateWithLifecycle()
    val choices=remember(group,state.lookup,state.showNsfw,state.includeUnrated) {
        group.ids().mapNotNull { id->state.lookup.forVersion(id)?.takeIf { visibleRating(it.rating,state) }?.let { it to id } }
            .groupBy({ it.first.id },{ it }).map { (id,members)->
                val work=members.first().first
                val versions=members.mapTo(hashSetOf()) { it.second }
                val tracks=work.versions.filter { it.id in versions }.distinctBy { it.trackId }.size
                PlaylistChoice(id,work.title,"已收 $tracks / ${work.versions.distinctBy { it.trackId }.size} 轨")
            }
    }
    var name by rememberSaveable(group.id) { mutableStateOf(group.name.take(74)+" · 作品集") }
    PlayerSheet("整理为作品集",close,contentScrolls=true) {
        Column {
            OutlinedTextField(name,{name=it.take(80)},Modifier.fillMaxWidth(),singleLine=true,label={ Text("新作品集名称") })
            GroupFeedback(data)
            PlaylistMemberChoices(choices,emptyList(),data.busy,"另存为作品集",Int.MAX_VALUE,choices.map { it.id },name.isNotBlank()) { ids->
                model.queueGroups.create(name,works=ids.map(::CollectionWork),done=done)
            }
        }
    }
}

@UnstableApi
@Composable
internal fun AddTracksToGroup(ids:List<String>, model:PlayerViewModel, works:List<CollectionWork>?=null, close:()->Unit={}) {
    val data by model.queueGroups.state.collectAsStateWithLifecycle()
    var creating by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val label=if(works!=null) "作品集" else "音轨歌单"
    val recent=model.queueGroups.recent()
    val groups=data.groups.filter { it.isWorks==(works!=null) && it.name.contains(query.trim(),true) }
        .sortedBy { recent.indexOf(it.id).takeIf { i->i>=0 } ?: Int.MAX_VALUE }
    val members=works?.map { it.id } ?: ids
    Column(Modifier.fillMaxWidth()) {
        GroupFeedback(data)
        PageSearch(query,{query=it},"搜索$label")
        LazyColumn(Modifier.weight(1f,fill=false)) {
            if(data.ready && groups.isEmpty())item { Text("没有符合条件的$label",Modifier.padding(vertical=12.dp)) }
            items(groups,key={it.id}) { group->
                val included=members.all { it in group.ids() }
                Row(Modifier.fillMaxWidth().heightIn(min=56.dp).clickable(enabled=!included && !data.busy) { model.queueGroups.addSelection(group,ids,works,close) },verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(group.name,style=MaterialTheme.typography.titleSmall);Text("${group.ids().size} ${if(works!=null) "部作品" else "首音轨"}",style=MaterialTheme.typography.bodySmall) }
                    AppGlyph(if(included) Glyph.Check else Glyph.GroupAdd)
                }
            }
        }
        MotionOutlinedButton({creating=true},Modifier.fillMaxWidth(),enabled=!data.busy && members.isNotEmpty()){AppGlyph(Glyph.Plus);Text("新建并加入")}
    }
    if(creating)NewPlaylistDialog(label,data.busy,data.error,{name->model.queueGroups.create(name,ids,works){creating=false;close()}},{creating=false})
}
