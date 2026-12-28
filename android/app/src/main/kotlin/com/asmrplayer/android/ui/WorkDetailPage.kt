package com.asmrplayer.android.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.*
import com.asmrplayer.android.data.WorkAsset
import com.asmrplayer.android.library.LibraryIndex
import com.asmrplayer.android.online.versionId
import com.asmrplayer.android.data.PlaybackPosition
import com.asmrplayer.android.data.preferredDirectory
import com.asmrplayer.android.data.preferredDirectoryOrder
import com.asmrplayer.android.data.FolderSequence
import com.asmrplayer.android.data.VersionDetail
import com.asmrplayer.android.data.WorkOrder
import com.asmrplayer.android.data.WorkPlaybackQueues
import com.asmrplayer.android.online.BrowseFilters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@UnstableApi
@Composable
internal fun WorkDetailPage(
    state: PlayerScreenState, model: PlayerViewModel, workId: String, open: (String) -> Unit, back: () -> Unit,
    origin: String? = null, sourceId: String? = null, bottom: Dp = 24.dp, coverVisible: (Boolean) -> Unit = {},
) {
    val observedOnline by model.online.state.collectAsStateWithLifecycle()
    val online = routeSnapshot(observedOnline)
    val observedDetail by model.details.state.collectAsStateWithLifecycle()
    val detailState = routeSnapshot(observedDetail)
    val collection by model.collections.state.collectAsStateWithLifecycle()
    val active = LocalRouteActive.current
    if (active) DisposableEffect(workId,origin,sourceId) {
        model.details.select(workId)
        if(origin!=null&&sourceId!=null)model.online.loadDetail(origin,sourceId)
        onDispose {
            if (model.details.state.value.workId == workId) model.details.select(null)
            if (origin != null && model.online.state.value.detailOrigin == origin && model.online.state.value.detailId == sourceId) model.online.leaveDetail()
        }
    }
    val local=state.lookup.byId[workId]
    val isOnline = origin != null && sourceId != null
    val requestedDetail = isOnline && online.detailOrigin == origin && online.detailId == sourceId
    val remote = online.detail.takeIf { requestedDetail }
    val onlineError = online.detailError.takeIf { requestedDetail }
    val waitingForTracks = isOnline && remote == null && onlineError == null
    val localTracks = if (waitingForTracks) emptyList() else local?.versions.orEmpty()
    fun retryDetail() {
        if (origin != null && sourceId != null) model.online.loadDetail(origin, sourceId, force = true)
    }
    val meta=state.metadata[workId]
    // The browse card already has the hero metadata. Show it during the network request so
    // the cover has a destination on the first navigation frame.
    val preview = remember(online.page, origin, online.account.apiBase, sourceId) {
        if (origin == online.account.apiBase) online.page?.items?.firstOrNull { it.sourceId == sourceId } else null
    }
    val presentedWork = remote?.work ?: preview
    val title=presentedWork?.title?:local?.title
    val audioGroups = remember(remote?.files) {
        remote?.files.orEmpty().filter { it.kind == "audio" }
            .groupBy { it.path.substringBeforeLast('/', "") to it.format }
    }
    val localGroups = remember(localTracks) { localTracks.groupBy { it.groupPath to it.format } }
    val groups = remember(remote != null, audioGroups, localGroups, state.filePreferences) {
        preferredDirectoryOrder(if (remote != null) audioGroups.keys.toList() else localGroups.keys.toList(), state.filePreferences)
    }
    var group by rememberSaveable(workId, state.filePreferences){mutableStateOf("")}
    var format by rememberSaveable(workId, state.filePreferences){mutableStateOf("")}
    var order by remember(workId) { mutableStateOf(model.workOrders.read(workId)) }
    var ordering by rememberSaveable(workId) { mutableStateOf(false) }
    val mode = order.mode ?: state.filePreferences.continuation
    // Resolve online IDs once per directory listing, never in a row's composition.
    val remoteIds = remember(workId, remote?.files) {
        remote?.files.orEmpty().asSequence().filter { it.kind == "audio" }.associateWith { it.versionId(workId) }
    }
    val allTracks = remember(remoteIds, remote != null, localTracks) {
        if (remote != null) remoteIds.map { (file, id) ->
            VersionDetail(id, id, workId, file.title, file.path.substringBeforeLast('/', ""), file.format, true, file.durationMs)
        } else localTracks
    }
    val remotePaths = remember(remoteIds) { remoteIds.entries.associate { it.value to it.key.path } }
    LaunchedEffect(detailState.notice) { detailState.notice?.let { model.feedback(it); model.details.clearNotice() } }
    val positions = remember(detailState.positions) { detailState.positions.associateBy { it.versionId } }
    val groupsByVersion = remember(allTracks) {
        allTracks.asSequence().filter { it.available }.associate { it.id to (it.groupPath to it.format) }
    }
    val selected = remember(groups, group, format, groupsByVersion, positions, state.filePreferences) {
        groups.firstOrNull { it.first == group && it.second == format } ?: run {
            val last = groupsByVersion.keys.mapNotNull(positions::get).latestUnfinished()
            preferredDirectory(groups, state.filePreferences, groupsByVersion[last?.versionId])
        }
    }
    val versions = localGroups[selected].orEmpty()
    val files = audioGroups[selected].orEmpty()
    val versionsById = remember(localTracks) { localTracks.associateBy { it.id } }
    val tasksByVersion = remember(online.tasks) {
        buildMap { online.tasks.forEach { task -> task.versionId?.let { putIfAbsent(it, task) } } }
    }
    val favoriteIds = remember(collection.favorites) { collection.favorites.mapTo(HashSet()) { it.versionId } }
    val listState = rememberLazyListState()
    var sorting by rememberSaveable(workId) { mutableStateOf(false) }
    var page by rememberSaveable(workId){mutableStateOf("tracks")}
    var image by remember {mutableStateOf<String?>(null)}
    var pickingTracks by rememberSaveable(workId) { mutableStateOf(false) }
    var fileInfo by remember {mutableStateOf<String?>(null)}
    var metadataInput by rememberSaveable(workId) { mutableStateOf<String?>(null) }
    var binding by remember {mutableStateOf<WorkAsset?>(null)}
    val available = remember(versions) { versions.filter { it.available }.map { it.id } }
    val groupVersions = if (remote != null) remember(files, remoteIds) { files.map(remoteIds::getValue) } else available
    val chosenGroup = if (format.isNotEmpty()) groupVersions.firstOrNull() else null
    val edits = order
    val prefs = state.filePreferences
    // Sort and resolve alternative formats off the main thread, once per visible directory.
    // A new input gets its own empty state, never a queue left over from the previous directory.
    val queues = remember(allTracks, edits, prefs, groupVersions, chosenGroup) {
        mutableStateOf<WorkPlaybackQueues?>(null)
    }
    LaunchedEffect(queues) {
        queues.value = withContext(Dispatchers.Default) {
            FolderSequence.queues(allTracks, prefs, edits, groupVersions, chosenGroup != null)
        }
    }
    val queueIds = queues.value?.work.orEmpty()
    val trackQueue = queues.value?.fromTrack.orEmpty()
    val resumeCandidates = if (chosenGroup != null) groupVersions else queueIds
    val latest = remember(resumeCandidates, positions) { resumeCandidates.mapNotNull(positions::get).latestUnfinished() }
    val current=state.queue.getOrNull(state.index)?.id
    val busy=detailState.busy||online.working
    val attachments = if (page == "assets") remember(workId, detailState.assets, remote?.files, detailState.remoteAssets) {
        detailAttachments(workId, detailState.assets, remote?.files.orEmpty(), detailState.remoteAssets)
    } else emptyList()
    val tasksByAsset = remember(online.tasks, page) {
        if (page == "assets") online.tasks.filter { it.assetId != null }.associateBy { it.assetId } else emptyMap()
    }
    val playable = state.connected && !busy && queueIds.isNotEmpty()
    fun playTracks(restart: Boolean = false, clicked: String? = null) {
        val ids = if (clicked != null) trackQueue else queueIds
        val start = clicked ?: latest?.versionId?.takeUnless { restart }
            ?: chosenGroup?.let { ids.firstOrNull { id -> groupsByVersion[id] == selected } }
        if (remote != null) {
            model.online.act(if (restart) "restart" else "play", ids.map(remotePaths::getValue),
                startPath = start?.let(remotePaths::get)) { open("player") }
        } else {
            model.playGroup(ids, fromStart = restart, startVersion = start)
            open("player")
        }
    }
    fun download(ids: Set<String>? = null, paths: Set<String>? = null) {
        model.downloadPlan.open(workId, origin ?: detailState.remoteOrigin, sourceId ?: detailState.remoteId,
            initialIds = ids, initialPaths = paths)
    }
    fun act(action:String,ids:List<String> = available,paths:List<String> = files.map{it.path}) {
        if(remote!=null) {
            model.online.act(action,paths)
            return
        }
        else when(action) {
            "playlist" -> model.choosePlaylist(ids)
            "enqueue","next" -> model.enqueue(ids,action=="next")
        }
    }
    val voices=presentedWork?.voices?:meta?.voices().orEmpty()
    val tags=presentedWork?.tags?:meta?.tags().orEmpty()
    val circle=presentedWork?.circle?:meta?.circle.orEmpty()
    fun discover(tag:String?=null,voice:String?=null) {
        model.online.search("",conditions=BrowseFilters(tags=listOfNotNull(tag),voices=listOfNotNull(voice)));open("discover")
    }
    val workActions: CardMenu = {close->
        DropdownMenuItem(text={Text("从头播放")},enabled=playable,onClick={close();playTracks(restart = true)})
        CardAction("加入作品集", close, !busy && (presentedWork != null || local != null)) {
            if (presentedWork != null && origin != null) model.online.chooseWork(presentedWork,origin,selected?.first,selected?.second)
            else model.chooseWork(workId,selected?.first,selected?.second)
        }
        if(remote!=null||detailState.remoteId!=null) DropdownMenuItem(text={Text("下载作品")},enabled=!busy,onClick={close();download()})
        DropdownMenuItem(text={Text("加入队列")},enabled=!busy && !waitingForTracks && queueIds.isNotEmpty(),
            onClick={close();act("enqueue", ids=queueIds, paths=queueIds.mapNotNull(remotePaths::get))})
        if(remote!=null)DropdownMenuItem(text={Text(if(local?.inLibrary!=true)"加入音频库" else "刷新作品信息")},onClick={close();if(local?.inLibrary==true&&origin!=null)model.details.refresh(remote.work.sourceId,origin) { model.online.loadDetail(origin, remote.work.sourceId) } else model.online.act("save")})
        else if(detailState.remoteId!=null&&detailState.remoteOrigin!=null)DropdownMenuItem(text={Text("刷新作品信息")},onClick={close();model.details.refresh(detailState.remoteId!!,detailState.remoteOrigin!!)})
        else if (!isOnline && local != null) CardAction("同步元数据", close, !busy) {
            val input = meta?.takeIf { it.origin == online.account.apiBase }?.sourceId?.takeIf { it.isNotBlank() }
                ?: local.code?.takeIf { it.isNotBlank() } ?: LibraryIndex.workCode(local.title)
                ?: local.versions.firstNotNullOfOrNull { LibraryIndex.workCode(it.title) }
            if (input == null) metadataInput = "" else model.details.syncLocalMetadata(workId, input)
        }
        if(local!=null)DropdownMenuItem(text={Text(if(local.nsfw)"取消 NSFW 标记" else "标记为 NSFW")},onClick={close();model.setNsfw(workId,!local.nsfw)})
        DropdownMenuItem(text={Text("下载管理")},onClick={close();open("downloads")})
    }
    val hidden = local != null && !visibleRating(local.rating, state)
    if (title == null || hidden) {
        LaunchedEffect(active) { if (active) coverVisible(false) }
        Column(Modifier.fillMaxSize().statusBarsPadding().padding(bottom = bottom)) {
            RouteHeader("作品详情", back)
            when {
                hidden -> EmptyContent("内容已隐藏", "可在内容显示设置中调整。", Glyph.Eye)
                waitingForTracks -> LoadingRing("正在加载音轨目录")
                onlineError != null -> Column(Modifier.padding(20.dp)) {
                    Text(onlineError, color = MaterialTheme.colorScheme.error)
                    MotionTextButton(::retryDetail) { Text("重新加载") }
                }
                else -> EmptyContent("作品不可用", "请返回音频库检查作品来源。", Glyph.Library)
            }
        }
        return
    }
    val trackLabel = if (waitingForTracks) "音轨" else "音轨 ${if (remote != null) files.size else versions.size}"
    val entrance = Modifier.sectionEntrance(page to selected.takeIf { page == "tracks" }, when (page) {
        "tracks" -> 0
        "info" -> 1
        else -> 2
    })
    val folders = remember(groups, allTracks) { detailFolders(groups, allTracks) }
    val inDirectory = current != null && current in groupVersions && !state.ended && state.connected
    val resumeId = if (inDirectory) current else latest?.versionId
    val resume = resumeId?.let { id ->
        val p = positions[id]
        state.trackProgress(inDirectory, model.positionMs, allTracks.firstOrNull { it.id == id }?.durationMs,
            p?.positionMs, p?.durationMs, p?.completed == true)
    }
    // Keep the work queue plan when changing directories or ordering, even if the same track is paused.
    val toggleCurrent = inDirectory && (state.playRequested || (state.queue.size == queueIds.size &&
        queueIds.indices.all { state.queue[it].id == queueIds[it] }))
    val tabScroll = rememberWorkTabScroll(listState, page)
    fun selectPage(next: String) {
        tabScroll.switch(page, next)
        page = next
    }
    val artwork = presentedWork?.coverUrl ?: local?.coverUri
    WorkDetailLayout(title, artwork, workId, voices, circle,
        listState, bottom, back, workActions, coverVisible,
        modifier = Modifier.workPageSwipe(page, tabScroll, ::selectPage),
        actions = {
            WorkDetailActionRow(
                resume = resume, playing = inDirectory && state.playRequested,
                collected = local?.inLibrary == true, liked = local?.favorite == true,
                playEnabled = playable && (detailState.ready || detailState.error != null),
                actionsEnabled = !busy,
                onPlay = { if (toggleCurrent) model.togglePlayback() else playTracks(clicked = resumeId.takeIf { inDirectory }) },
                onCollect = { if (local != null) model.toggleLibraryMembership(workId) else model.online.act("save") },
                onLike = { if (local != null) model.toggleFavorite(workId) else model.online.act("favorite") },
            )
            detailState.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        },
        tabs = {
            WorkTabs(page, trackLabel, tabScroll, ::selectPage)
            // Give the toolbar its final height on the first frame. The body fades in without
            // pushing every visible row down a second time as the header opens.
            if (page == "tracks" && groups.isNotEmpty()) Box(entrance) {
                DetailTrackTools(groups, selected, folders, mode, !busy, groupVersions.isNotEmpty(),
                    choose = { tabScroll.resetDirectory(); group = it.first; format = it.second },
                    order = { ordering = true }, pick = { pickingTracks = true })
            }
        },
    ) { narrow ->
        if (page == "info") {
            sectionItem(entrance) {
                WorkInformation(
                    code = presentedWork?.code ?: local?.code, circle = circle,
                    authors = meta?.authors.orEmpty(), dlsite = meta?.metadataProvider == "dlsite",
                    voices = voices, tags = tags, release = remote?.work?.release ?: meta?.release.orEmpty(),
                    description = remote?.work?.description ?: meta?.description.orEmpty(),
                    duration = folders[selected]?.duration,
                    voice = { discover(voice = it) }, tag = { discover(tag = it) },
                )
            }
        } else if (page == "tracks") {
            if (waitingForTracks) sectionItem(entrance) { LoadingRing("正在加载音轨目录") }
            if (onlineError != null) sectionItem(entrance) {
                Column(Modifier.padding(20.dp)) {
                    Text(onlineError, color = MaterialTheme.colorScheme.error)
                    MotionTextButton(::retryDetail) { Text("重新加载") }
                }
            }
            if (!waitingForTracks && onlineError == null && groups.isEmpty() && detailState.ready && detailState.error == null) {
                sectionItem(entrance) { EmptyContent("暂无音轨", "可以切换到附件查看其他文件。", Glyph.Music) }
            }
            if(remote!=null) itemsIndexed(files,key={_,it->it.path}) {index,file ->
                val id=remoteIds.getValue(file)
                val version = versionsById[id]
                val task = version?.let { tasksByVersion[it.id] }
                val liked = id in favoriteIds
                val saved = positions[id]
                DetailTrackRow(entrance, file.title, task?.let { downloadLabel(it.state) },
                    state.trackProgress(id == current, model.positionMs, file.durationMs ?: version?.durationMs,
                        saved?.positionMs, saved?.durationMs, saved?.completed == true),
                    { playTracks(clicked = id) },!busy && trackQueue.isNotEmpty(),index,id==current,liked,
                    divider = index > 0 && remoteIds[files[index - 1]] != current, narrow = narrow,
                    like = {if(version!=null)model.collections.favorite(version.id,!liked) else act("favorite-track",paths=listOf(file.path))}) { close ->
                    DropdownMenuItem(text={Text("下一首播放")},onClick={close();act("next",paths=listOf(file.path))})
                    DropdownMenuItem(text={Text("加入队列")},onClick={close();act("enqueue",paths=listOf(file.path))})
                    DropdownMenuItem(text={Text("加入音轨歌单")},onClick={close();act("playlist",paths=listOf(file.path))})
                    DropdownMenuItem(text={Text("下载音轨")},onClick={close();download(paths=setOf(file.path))})
                    DropdownMenuItem(text={Text("文件信息")},onClick={close();fileInfo="${file.path}\n${file.format.uppercase()} · ${byteSize(file.bytes)}"})
                }
            } else itemsIndexed(versions,key={_,it->it.id}) {index,version ->
                val p=positions[version.id]
                val task = tasksByVersion[version.id]
                val favorite = version.id in favoriteIds
                DetailTrackRow(entrance, version.title, if (!version.available) "文件不可用" else task?.let { downloadLabel(it.state) },
                    state.trackProgress(version.id == current, model.positionMs, version.durationMs,
                        p?.positionMs, p?.durationMs, p?.completed == true),
                    { playTracks(clicked = version.id) },version.available && trackQueue.isNotEmpty(),index,version.id==current,favorite,
                    divider = index > 0 && versions[index - 1].id != current, narrow = narrow,
                    like = {model.collections.favorite(version.id,!favorite)}) { close ->
                    DropdownMenuItem(text={Text("下一首播放")},enabled=version.available,onClick={close();model.enqueue(listOf(version.id),true)})
                    DropdownMenuItem(text={Text("加入队列")},enabled=version.available,onClick={close();model.enqueue(listOf(version.id))})
                    DropdownMenuItem(text={Text("加入音轨歌单")},onClick={close();model.choosePlaylist(listOf(version.id))})
                    if(detailState.remoteId!=null)DropdownMenuItem(text={Text("下载音轨")},onClick={close();download(ids=setOf(version.id))})
                    DropdownMenuItem(text={Text("文件信息")},onClick={close();fileInfo="${version.groupPath}/${version.title}"})
                }
            }
        } else {
            val pictures = attachments.filter { it.picture }
            val documents = attachments.filterNot { it.picture }
            fun downloadAttachment(entry: DetailAttachment) {
                if (entry.remote != null) download(paths = setOf(entry.path))
                else if (entry.reference != null) download(ids = setOf(entry.reference.id))
            }
            if (waitingForTracks) sectionItem(entrance) { LoadingRing("正在加载附件") }
            if (onlineError != null) sectionItem(entrance) {
                Column(Modifier.padding(20.dp)) {
                    Text(onlineError, color = MaterialTheme.colorScheme.error)
                    MotionTextButton(::retryDetail) { Text("重新加载") }
                }
            }
            val canCacheCover = remote?.work?.coverUrl != null
            val extraCover = artwork?.takeIf { address -> address.isNotBlank() && pictures.none { it.uri == address } }
            val pictureCount = pictures.size + if (extraCover == null) 0 else 1
            if (detailState.ready && !waitingForTracks && onlineError == null && attachments.isEmpty() &&
                detailState.error == null && pictureCount == 0) sectionItem(entrance) {
                EmptyContent("暂无附件", "字幕、图片与文档会出现在这里。", Glyph.Library)
            }
            if (pictureCount > 0) sectionItem(entrance) {
                AttachmentHeading("图片", "$pictureCount 张") {
                    if (canCacheCover) {
                        val coverId = remember(workId) { LibraryIndex.id(workId, "cover") }
                        AttachmentDownloadIcon("封面", tasksByAsset[coverId], busy,
                            download = { download(ids = setOf(coverId)) }, defaultLabel = "缓存封面")
                    }
                }
                if (extraCover != null) AttachmentCover(extraCover, workId) { image = extraCover }
            }
            items(pictures, key = { "picture:${it.id}" }) { entry ->
                AttachmentImageCard(entry, tasksByAsset[entry.id], busy,
                    modifier = entrance.padding(horizontal = 20.dp).padding(bottom = 8.dp),
                    resolve = model.details::attachmentImageUrl, preview = { image = it },
                    download = { downloadAttachment(entry) }, info = { fileInfo = entry.path })
            }
            if (documents.isNotEmpty()) sectionItem(entrance) {
                val label = if (documents.any { LibraryIndex.isVideoFormat(it.format) }) "其他附件" else "文本与字幕"
                AttachmentHeading(label, "${documents.size} 个文件")
            }
            itemsIndexed(documents, key = { _, entry -> "attachment:${entry.id}" }) { i, entry ->
                Box(entrance.padding(horizontal = 20.dp).background(MaterialTheme.colorScheme.surfaceContainerLow,
                    RoundedCornerShape(topStart = if (i == 0) 16.dp else 0.dp, topEnd = if (i == 0) 16.dp else 0.dp,
                        bottomStart = if (i == documents.lastIndex) 16.dp else 0.dp, bottomEnd = if (i == documents.lastIndex) 16.dp else 0.dp))) {
                    AttachmentFileRow(entry, tasksByAsset[entry.id], busy,
                        download = { downloadAttachment(entry) },
                        previewSubtitle = { entry.local?.let(model.details::preview) },
                        menu = { close ->
                            CardAction("文件信息", close) { fileInfo = entry.path }
                            if (entry.available) entry.local?.let { asset ->
                                LocalAssetMenu(asset, close, { image = it }, model.details::preview, { binding = it })
                            } else if (entry.downloadable) {
                                val running = tasksByAsset[entry.id]?.state in setOf("QUEUED", "DOWNLOADING", "VERIFYING")
                                CardAction("下载附件", close, !busy && !running) { downloadAttachment(entry) }
                            }
                        })
                }
            }
        }
        workTabTail(tabScroll)
    }
    if (busy && active && !state.opening) RouteLoadingIndicator()
    image?.let { uri -> FullscreenArtwork(uri, workId = workId.takeIf { uri == artwork }, label = "附件图片") { image = null } }
    fun saveOrder(next: WorkOrder) {
        model.workOrders.save(workId, next)
        order = next
        group = ""
        format = ""
        tabScroll.resetDirectory()
        ordering = false
        sorting = false
    }
    if (ordering) DetailOrderPicker(state.filePreferences, order.mode,
        close = { ordering = false }, editFolders = { ordering = false; sorting = true },
        choose = { saveOrder(order.copy(mode = it)) })
    if (sorting) FolderOrderSheet(allTracks, state.filePreferences, order, { sorting = false }, ::saveOrder)
    if (pickingTracks) {
        val choices = remember(remote, files, versions) {
            if (remote != null) files.map { DetailChoice(it.path, it.title, it.durationMs) }
            else versions.filter { it.available }.map { DetailChoice(it.id, it.title, it.durationMs) }
        }
        DetailTrackPicker(selected?.first.orEmpty(), choices, busy, { pickingTracks = false }) { chosen ->
            pickingTracks = false
            if (remote != null) act("playlist", paths = chosen) else model.choosePlaylist(chosen)
        }
    }
    metadataInput?.let { input ->
        PlayerAlertDialog(
            onDismissRequest = { metadataInput = null },
            title = { Text("同步元数据") },
            text = { OutlinedTextField(input, { metadataInput = it }, singleLine = true,
                label = { Text("作品编号") }, placeholder = { Text("RJ、VJ、BJ 编号或站内 ID") }) },
            confirmButton = { MotionTextButton({
                metadataInput = null
                model.details.syncLocalMetadata(workId, input.trim())
            }, enabled = input.isNotBlank()) { Text("同步") } },
            dismissButton = { MotionTextButton({ metadataInput = null }) { Text("取消") } },
        )
    }
    fileInfo?.let {text->PlayerSheet("文件信息",{fileInfo=null}){Text(text)}}
    detailState.preview?.let {text->PlayerSheet("字幕预览",model.details::closePreview,contentScrolls=true){LazyColumn(Modifier.fillMaxWidth().padding(horizontal=20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){items(text.split("\n\n")){Text(it)}}}}
    binding?.let {asset->
        var selectedVersion by remember(asset.id){mutableStateOf(versions.firstOrNull()?.id.orEmpty())}
        PlayerSheet("关联字幕",{binding=null},contentScrolls=true){Column(Modifier.fillMaxWidth().padding(horizontal=20.dp)) {
            Text(asset.relativePath.substringAfterLast('/'),style=MaterialTheme.typography.bodySmall)
            LazyColumn(Modifier.weight(1f, fill = false)){items(versions,key={it.id}){v->Row(Modifier.fillMaxWidth().clickable{selectedVersion=v.id},verticalAlignment=Alignment.CenterVertically){RadioButton(selectedVersion==v.id,{selectedVersion=v.id});Text(v.title,style=MaterialTheme.typography.bodyMedium)}}}
            Row {
                MotionTextButton({model.details.bind(asset,selectedVersion,false);binding=null},enabled=selectedVersion.isNotBlank()){Text("设为原文")}
                MotionTextButton({model.details.bind(asset,selectedVersion,true);binding=null},enabled=selectedVersion.isNotBlank()){Text("设为译文")}
            }
        }}
    }
}
@Composable
private fun LocalAssetMenu(asset: WorkAsset, close: () -> Unit, image: (String) -> Unit, preview: (WorkAsset) -> Unit, bind: (WorkAsset) -> Unit) {
    if (asset.format in LibraryIndex.imageExtensions) CardAction("查看图片", close) { image(asset.uri) }
    if (asset.format in LibraryIndex.subtitleExtensions) {
        CardAction("预览字幕", close) { preview(asset) }
        CardAction("关联音轨", close) { bind(asset) }
    }
}

@Composable
internal fun DetailTrackRow(
    modifier: Modifier, title: String, subtitle: String?, progress: TrackProgress, play: () -> Unit,
    enabled: Boolean, index: Int, current: Boolean, favorite: Boolean, divider: Boolean,
    like: () -> Unit, narrow: Boolean = false, menu: CardMenu,
) {
    val colors = MaterialTheme.colorScheme
    val display = remember(title) { trackDisplayTitle(title) }
    var show by remember { mutableStateOf(false) }
    val textColor = motionColor(when {
        current -> colors.primary
        !enabled -> colors.onSurfaceVariant
        else -> colors.onSurface
    })
    val background = motionColor(if (current) colors.primaryContainer else Color.Transparent)
    val leading = if (narrow) 34.dp else 42.dp
    CardActions(display, modifier = modifier.padding(horizontal = 12.dp), menu = menu) {
        if (divider && !current) HorizontalDivider(Modifier.padding(start = leading, end = 12.dp), color = colors.outlineVariant)
        Row(Modifier.fillMaxWidth().background(background, RoundedCornerShape(14.dp))
            .heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                .clickable(enabled = enabled, onClick = play).heightIn(min = 64.dp).padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(leading).padding(end = 4.dp), contentAlignment = Alignment.Center) {
                    if (current) AppGlyph(Glyph.Audio, Modifier.size(19.dp).semantics { contentDescription = "当前音轨" }, colors.primary)
                    else Text((index + 1).toString().padStart(2, '0'), style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(display, style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, color = textColor)
                    TrackProgressLine(progress, detail = true, narrow = narrow, current = current)
                    if (!subtitle.isNullOrBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant)
                }
            }
            MotionIconToggleButton(favorite, { like() }, Modifier.size(48.dp)
                .semantics { contentDescription = if (favorite) "取消书签" else "添加书签" }) {
                AppGlyph(Glyph.TrackBookmark, Modifier.size(18.dp), filled = favorite,
                    tint = motionColor(if (favorite) colors.primary else colors.onSurfaceVariant))
            }
            MotionIconButton({ show = true }, Modifier.size(48.dp).semantics { contentDescription = "音轨操作" }) {
                AppGlyph(Glyph.More, Modifier.size(21.dp), colors.onSurfaceVariant)
            }
        }
    }
    if (show) PlayerSheet("音轨操作", { show = false }) {
        SelectionContainer { Text(display, style = MaterialTheme.typography.titleMedium) }
        Column { menu { show = false } }
    }
}

internal fun List<PlaybackPosition>.latestUnfinished(): PlaybackPosition? =
    filter { it.positionMs > 0 && !it.completed }.maxByOrNull { it.updatedMs }
