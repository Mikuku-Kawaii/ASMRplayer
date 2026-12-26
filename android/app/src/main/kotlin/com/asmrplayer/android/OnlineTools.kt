package com.asmrplayer.android

import android.content.Context
import com.asmrplayer.android.data.*
import com.asmrplayer.android.online.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class SiteLibraryDialog(val account: ProviderAccountState, val preview: AccountLibraryPreview? = null,
    val saving: Boolean = false, val error: String? = null, val selection: AccountLibrarySelection = AccountLibrarySelection())

enum class SiteSelectionGroup { All, Works, Playlists }

data class OnlineScreenState(
    val account: ProviderAccountState = ProviderAccountState(ProviderAccount.DEFAULT_BASE, false),
    val filters:BrowseFilters=BrowseFilters(), val query: String = "", val order: String = "popular", val ascending: Boolean = false,
    val page: OnlinePage? = null, val requestedPage: Int = 1, val loading: Boolean = false, val error: String? = null,
    val loadingMore: Boolean = false, val moreError: String? = null, val feedRevision: Long = 0,
    val detailId: String? = null, val detailOrigin: String? = null, val detail: OnlineDetail? = null,
    val detailLoading: Boolean = false, val detailError: String? = null,
    val savingWorks:Set<String> = emptySet(), val working: Boolean = false, val accountSaving: Boolean = false, val accountError: String? = null,
    val accountNotice: String? = null, val notice: String? = null, val actionError: String? = null,
    val siteLibrary: SiteLibraryDialog? = null, val siteLibraryNotice: String? = null,
    val tagOptions:List<String> = emptyList(), val tagCounts:Map<String, Int> = emptyMap(), val tagsError:String?=null,
    val tasks: List<DownloadTask> = emptyList(), val tasksReady: Boolean = false, val tasksError: String? = null,
    val taskBusy: Set<String> = emptySet(), val assets: Map<String, RemoteAsset> = emptyMap(),
)

internal val OnlineScreenState.hasMore: Boolean get() = page?.let {
    it.page < 100_000 && it.page.toLong() * it.pageSize.coerceAtLeast(1) < it.total
} == true

/** UI orchestration only. Repository owns credentials, stable media identities and download execution. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnlineTools(context: Context, private val scope: CoroutineScope, private val enqueue:(List<String>,Boolean)->Unit = {_,_->}, private val feedback: ((String,String?,(() -> Unit)?) -> Unit)? = null, private val playlist:(List<String>)->Unit = {}, private val collection:(String,String?,String?)->Unit = {_,_,_->},
    private val workQueue: ((List<VersionDetail>) -> List<String>)? = null,
    private val play: (List<String>, Boolean, String?) -> Unit) {
    private val backend = AndroidBackend.get(context)
    private val mutable = MutableStateFlow(OnlineScreenState(account = backend.online.account.state.value))
    val state = mutable.asStateFlow()
    private var browseJob: Job? = null
    private var detailJob: Job? = null
    private var prefetchJob: Job? = null
    private var prefetchTarget: Pair<String, String>? = null
    private var actionJob: Job? = null
    private var siteLibraryJob: Job? = null
    private var tasksJob: Job? = null
    private var browseGeneration = 0L
    private var detailGeneration = 0L
    private var browsing = false
    private var filters = LibraryPreference()

    init {
        scope.launch {
            combine(backend.online.account.state, backend.library.preferences) { account, prefs -> account to prefs }
                .collect { (account, prefs) ->
                    val changed = account != mutable.value.account || prefs != filters
                    if (account != mutable.value.account) {
                        if (mutable.value.siteLibrary?.account != account) {
                            siteLibraryJob?.cancel()
                            mutable.update { it.copy(siteLibrary = null) }
                        }
                        mutable.update { it.copy(siteLibraryNotice = null) }
                    }
                    mutable.update { it.copy(account = account, tagOptions=if(it.account.apiBase==account.apiBase)it.tagOptions else emptyList(),tagCounts=if(it.account.apiBase==account.apiBase)it.tagCounts else emptyMap(),tagsError=null) }; filters = prefs
                    if (changed) {
                        ++browseGeneration; browseJob?.cancel(); prefetchJob?.cancel()
                        mutable.update { it.copy(page = null, requestedPage = 1, loading = false, error = null, loadingMore = false, moreError = null, feedRevision = it.feedRevision + 1) }
                        if (browsing) search()
                        val current = mutable.value
                        if (current.detailId != null && current.detailOrigin != null) loadDetail(current.detailOrigin, current.detailId)
                    }
                }
        }
        observeTasks()
        scope.launch {
            backend.database.library().observeAllRemoteAssets().map { rows -> rows.associateBy { it.id } }
                .flowOn(Dispatchers.Default).catch { /* Download tasks can still be displayed. */ }
                .collect { assets -> mutable.update { it.copy(assets = assets) } }
        }
    }

    fun chooseWork(work: OnlineWork, origin: String, directory: String? = null, format: String? = null) {
        val account = backend.online.account.state.value
        if(account.apiBase != origin) return
        scope.launch {
            try { val id = backend.online.accountLibrary.cacheCard(work,account); if(account == backend.online.account.state.value) collection(id,directory,format) }
            catch(e: CancellationException) { throw e }
            catch(_: Exception) { feedback?.invoke("无法读取作品，请重试",null,null) }
        }
    }

    enum class CardAction { Save, Remove, Like, Unlike, Play, Next, Queue, Download }

    fun cardAction(origin: String, id: String, action: CardAction) {
        val account = mutable.value.account
        if (origin != account.apiBase || id in mutable.value.savingWorks) return
        mutable.update { it.copy(savingWorks = it.savingWorks + id, actionError = null) }
        scope.launch {
            try {
                if (account != backend.online.account.state.value) return@launch
                val workId = com.asmrplayer.android.library.LibraryIndex.id("asmr_one", origin, id)
                when (action) {
                    CardAction.Remove -> backend.library.setMembership(workId, false)
                    CardAction.Unlike -> backend.library.setFavorite(workId, false)
                    CardAction.Save -> backend.online.importWork(id, true, reuseDetail = true)
                    CardAction.Like -> {
                        val imported = backend.online.importWork(id, false, reuseDetail = true)
                        backend.library.setFavorite(imported.workId, true)
                    }
                    CardAction.Play, CardAction.Next, CardAction.Queue, CardAction.Download -> {
                        val imported = backend.online.importWork(id, action == CardAction.Download, reuseDetail = true)
                        val importedIds = imported.versionIds.toHashSet()
                        val versions = backend.library.versions(imported.workId).first().filter { it.available && it.id in importedIds }
                        val first = versions.firstOrNull() ?: error("没有可用音轨")
                        val ids = if (action != CardAction.Download && workQueue != null) workQueue.invoke(versions)
                            else versions.filter { it.groupPath == first.groupPath && it.format == first.format }.map { it.id }
                        if (action == CardAction.Download) require(ids.size <= 500)
                        require(ids.isNotEmpty())
                        if (account != backend.online.account.state.value) return@launch
                        when (action) {
                            CardAction.Play -> play(ids, false, null)
                            CardAction.Next -> enqueue(ids, true)
                            CardAction.Queue -> enqueue(ids, false)
                            CardAction.Download -> backend.downloads.enqueue(ids)
                            else -> error("Unsupported track action")
                        }
                    }
                }
                val notice = when (action) {
                    CardAction.Save -> "已加入音频库"
                    CardAction.Remove -> "已移出音频库"
                    CardAction.Like -> "已加入喜欢"
                    CardAction.Unlike -> "已取消喜欢"
                    CardAction.Download -> "已提交音轨下载"
                    else -> null // The playback controller reports queue results.
                }
                if (notice != null) feedback?.invoke(notice, null, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (account == mutable.value.account) mutable.update { it.copy(actionError = onlineMessage(e)) }
            } finally {
                mutable.update { it.copy(savingWorks = it.savingWorks - id) }
            }
        }
    }

    fun loadTags() {
        val account=mutable.value.account
        val suggestions=mutable.value.page?.items.orEmpty().flatMap{it.tags}.distinct()
        mutable.update{it.copy(tagOptions=(it.tagOptions+suggestions).distinct(),tagsError=null)}
        scope.launch {
            try {
                val provider=backend.online.provider
                val a=org.json.JSONArray(provider.http.text(account.apiBase+"/api/tags/",provider.account.headers(account.apiBase)))
                val rows = List(a.length()) { a.getJSONObject(it) }.sortedByDescending { it.optLong("count") }
                val names = rows.map { it.optString("name") }.filter { it.isNotBlank() }.distinct()
                val counts = rows.mapNotNull { row -> row.optInt("count", -1).takeIf { it >= 0 }?.let { row.optString("name") to it } }.toMap()
                if (account == mutable.value.account) mutable.update { it.copy(tagOptions = names, tagCounts = counts, tagsError = null) }
            } catch(e:CancellationException){throw e}catch(_:Exception){if(account==mutable.value.account)mutable.update{it.copy(tagsError="完整标签表暂不可用，先显示当前结果中的标签；也可输入名称。")}}
        }
    }
    fun browsing(active: Boolean) {
        browsing = active
        if (active && mutable.value.page == null && !mutable.value.loading) search()
        if (!active) { ++browseGeneration; browseJob?.cancel(); mutable.update { it.copy(loading = false, loadingMore = false) } }
    }
    fun search(query: String = mutable.value.query, order: String = mutable.value.order,
        ascending: Boolean = mutable.value.ascending, page: Int = 1, conditions:BrowseFilters=mutable.value.filters) {
        if (query.length > 1024 || page !in 1..100_000) return
        val generation = ++browseGeneration
        browseJob?.cancel()
        prefetchJob?.cancel()
        val old = mutable.value
        val identityChanged = old.query != query.trim() || old.order != order || old.ascending != ascending || old.filters != conditions
        mutable.update { it.copy(filters=conditions, query = query.trim(), order = order, ascending = ascending, requestedPage = page,
            page = if (identityChanged) null else it.page, loading = true, error = null, loadingMore = false, moreError = null) }
        browseJob = scope.launch {
            try {
                val result = backend.online.browse(query.trim(), page, order, ascending, conditions)
                ensureActive()
                if (generation == browseGeneration) mutable.update { it.copy(page = result.copy(items = result.items.distinctBy { work -> work.sourceId }), feedRevision = it.feedRevision + 1) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                browseFailed(generation, e, loadingMore = false)
            }
            finally { if (generation == browseGeneration) mutable.update { it.copy(loading = false) } }
        }
    }

    /** Append only the next server page. Request generation also guards source/filter changes. */
    fun loadNextPage() {
        val old = mutable.value
        val current = old.page ?: return
        if (!browsing || old.loading || old.loadingMore || old.error != null || !old.hasMore) return
        val next = current.page + 1
        val generation = ++browseGeneration
        browseJob?.cancel()
        mutable.update { it.copy(loadingMore = true, moreError = null, requestedPage = next) }
        browseJob = scope.launch {
            try {
                val result = backend.online.browse(old.query, next, old.order, old.ascending, old.filters)
                ensureActive()
                if (generation == browseGeneration) mutable.update {
                    it.copy(page = result.copy(page = next, items = (current.items + result.items).distinctBy { work -> work.sourceId }))
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                browseFailed(generation, e, loadingMore = true)
            } finally {
                if (generation == browseGeneration) mutable.update { it.copy(loadingMore = false) }
            }
        }
    }

    private fun browseFailed(generation: Long, error: Exception, loadingMore: Boolean) {
        if (generation != browseGeneration) return
        mutable.update { state ->
            when {
                state.order == "recommend" && error is OnlineException && error.code == OnlineError.AUTH_REQUIRED ->
                    state.copy(page = null, requestedPage = 1, moreError = null, error = "站点登录已失效，请重新登录 asmr.one。")
                loadingMore -> state.copy(moreError = onlineMessage(error))
                error is IllegalArgumentException -> state.copy(error = "筛选条件无效：关键词最多 200 字，条件名称不能包含 $ 或换行。")
                state.order == "popular" && state.query.isBlank() && error is OnlineException && error.code == OnlineError.NETWORK ->
                    state.copy(error = "热门榜暂时无法加载，请重试。")
                else -> state.copy(error = onlineMessage(error))
            }
        }
    }

    /** Warm only a settled viewport. Opening the same work can join its existing cache fill. */
    internal fun prefetchDetails(origin: String, ids: List<String>) {
        val account = mutable.value.account
        if (!browsing || account.apiBase != origin || ids.isEmpty()) return
        if (prefetchJob?.isActive == true && prefetchTarget?.let { it.first == origin && it.second in ids } == true) return
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            for (id in ids.take(2)) {
                if (!browsing || mutable.value.detailId != null || backend.online.account.state.value != account) break
                prefetchTarget = origin to id
                try { withTimeoutOrNull(6_000) { backend.online.detail(id) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { break }
            }
        }
    }

    fun loadDetail(origin: String, id: String, force: Boolean = false) {
        val generation = ++detailGeneration
        if (force || prefetchTarget != (origin to id)) prefetchJob?.cancel()
        detailJob?.cancel(); actionJob?.cancel()
        val cached = backend.online.cachedDetail(origin, id)?.takeIf { allowed(it.work.rating) }
        mutable.update { it.copy(detailId = id, detailOrigin = origin, detail = cached, detailLoading = cached == null,
            detailError = null, working = false, actionError = null, notice = null) }
        detailJob = scope.launch {
            try {
                require(origin == mutable.value.account.apiBase) { "来源已切换" }
                val result = backend.online.detail(id, force)
                ensureActive()
                if (generation == detailGeneration && origin == mutable.value.account.apiBase) {
                    if (allowed(result.work.rating)) mutable.update { it.copy(detail = result) }
                    else mutable.update { it.copy(detail = null, detailError = "此作品被当前内容显示设置隐藏。") }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == detailGeneration) mutable.update { it.copy(detail = backend.online.cachedDetail(origin, id)?.takeIf { work -> allowed(work.work.rating) }, detailError =
                if (origin != it.account.apiBase) "来源已切换，请返回发现页重新选择作品。" else onlineMessage(e)) } }
            finally { if (generation == detailGeneration) mutable.update { it.copy(detailLoading = false) } }
        }
    }
    private fun allowed(rating: String) = (filters.includeNsfw || rating != "NSFW") && (filters.includeUnrated || rating != "UNRATED")
    fun leaveDetail() {
        ++detailGeneration; detailJob?.cancel(); actionJob?.cancel()
        mutable.update { it.copy(detailId = null, detailOrigin = null, detail = null, detailLoading = false, working = false) }
    }

    /** Import once per explicit action; resolve selected paths against the repository's stable versions. */
    fun act(action: String, paths: List<String> = emptyList(), startPath: String? = null, completed: (() -> Unit)? = null) {
        val snapshot = mutable.value
        val detail = snapshot.detail ?: return
        if (snapshot.working || snapshot.accountSaving || !allowed(detail.work.rating)) return
        val generation = detailGeneration
        mutable.update { it.copy(working = true, actionError = null, notice = null) }
        actionJob = scope.launch {
            var succeeded = false
            try {
                val existingId = com.asmrplayer.android.library.LibraryIndex.id("asmr_one",snapshot.account.apiBase,detail.work.sourceId)
                val wasInLibrary = backend.library.work(existingId)?.inLibrary == true
                val imported = backend.online.importWork(detail.work.sourceId, action in setOf("save", "download", "assets", "cover"), reuseDetail = true)
                ensureActive()
                if (generation != detailGeneration || snapshot.detailOrigin != mutable.value.account.apiBase) return@launch
                when (action) {
                    "save" -> Unit
                    "favorite" -> backend.library.setFavorite(imported.workId, true)
                    "cover" -> backend.downloads.cacheCover(imported.workId)
                    "assets" -> {
                        val ids = backend.online.assets(imported.workId).first().filter { it.available && it.relativePath in paths }.map { it.id }
                        require(ids.size == paths.distinct().size && ids.isNotEmpty())
                        backend.downloads.enqueueAssets(ids)
                    }
                    "play", "restart", "enqueue", "next", "download", "favorite-track", "playlist" -> {
                        val orderedPaths = paths.distinct()
                        require(orderedPaths.isNotEmpty())
                        if (action !in setOf("play", "restart", "enqueue", "next")) require(orderedPaths.size <= 500)
                        val ids = orderedPaths.map { imported.versionsByPath.getValue(it) }
                        when (action) {
                            "play", "restart" -> {
                                require(startPath == null || startPath in orderedPaths)
                                play(ids, action == "restart", startPath?.let(imported.versionsByPath::getValue))
                            }
                            "playlist" -> playlist(ids)
                            "favorite-track" -> ids.forEach { backend.library.collections.setVersionFavorite(it, true) }
                            "enqueue", "next" -> enqueue(ids, action == "next")
                            else -> backend.downloads.enqueue(ids)
                        }
                    }
                    else -> error("未知操作")
                }
                succeeded = true
                val notice = when (action) {
                    "playlist" -> "请选择要加入的歌单。"
                    "enqueue","next" -> "已加入播放队列。"
                    "restart","play" -> "已发送播放请求，可打开播放器查看状态。"
                    "download", "assets", "cover" -> "下载任务已提交，可在下载管理中查看状态。"
                    "favorite", "favorite-track" -> "已加入喜欢。"
                    else -> "已保存到音频库。"
                }
                if(action=="save"&&feedback!=null&&!wasInLibrary) feedback.invoke("已加入音频库","撤销") {
                    scope.launch { try {backend.library.setMembership(imported.workId,false)} catch(e:CancellationException){throw e} catch(_:Exception){mutable.update{it.copy(actionError="撤销未完成，请重试。")}} }
                } else mutable.update { it.copy(notice=notice) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == detailGeneration) mutable.update { it.copy(actionError = onlineMessage(e)) } }
            finally { if (generation == detailGeneration) mutable.update { it.copy(working = false) } }
            if (succeeded && generation == detailGeneration) completed?.invoke()
        }
    }

    fun dismissAccountFeedback() {
        mutable.update { it.copy(accountError = null, accountNotice = null) }
    }
    fun previewSiteLibrary() {
        val account = backend.online.account.state.value
        if (!account.hasToken || mutable.value.siteLibrary?.saving == true) return
        siteLibraryJob?.cancel()
        mutable.update { it.copy(siteLibrary = SiteLibraryDialog(account), siteLibraryNotice = null) }
        siteLibraryJob = scope.launch {
            try {
                val preview = backend.online.accountLibrary.preview()
                if (backend.online.account.state.value == account) mutable.update { it.copy(siteLibrary = SiteLibraryDialog(account, preview, selection = AccountLibrarySelection.all(preview))) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (backend.online.account.state.value == account) {
                    val reason = if (e is OnlineException && e.code == OnlineError.SCHEMA_CHANGED) e.message else null
                    mutable.update { it.copy(siteLibrary = SiteLibraryDialog(account, error = reason ?: onlineMessage(e))) }
                }
            }
        }
    }
    fun rejectSiteLibrary() {
        if (mutable.value.siteLibrary?.saving == true) return
        siteLibraryJob?.cancel()
        mutable.update { it.copy(siteLibrary = null) }
    }
    fun selectSiteItems(group: SiteSelectionGroup, checked: Boolean, id: String? = null) {
        mutable.update { state ->
            val dialog = state.siteLibrary ?: return@update state
            val preview = dialog.preview ?: return@update state
            if (dialog.saving) return@update state
            fun selected(current: Set<String>, all: () -> Set<String>): Set<String> = when {
                id == null -> if (checked) all() else emptySet()
                checked -> current + id
                else -> current - id
            }
            val current = dialog.selection
            val works = if (group == SiteSelectionGroup.Playlists) current.workIds
                else selected(current.workIds) { preview.works.mapTo(mutableSetOf()) { it.sourceId } }
            val lists = if (group == SiteSelectionGroup.Works) current.playlistIds
                else selected(current.playlistIds) { preview.lists.mapTo(mutableSetOf()) { it.id } }
            state.copy(siteLibrary = dialog.copy(selection = AccountLibrarySelection(works, lists)))
        }
    }

    fun acceptSiteLibrary() {
        val dialog = mutable.value.siteLibrary ?: return
        val preview = dialog.preview ?: return
        val selection = dialog.selection
        if (selection.workIds.isEmpty() && selection.playlistIds.isEmpty()) return
        if (dialog.saving || dialog.account != backend.online.account.state.value) return
        mutable.update { it.copy(siteLibrary = dialog.copy(saving = true, error = null)) }
        siteLibraryJob = scope.launch {
            try {
                val added = backend.online.accountLibrary.confirm(preview, selection)
                if (backend.online.account.state.value == dialog.account) mutable.update {
                    it.copy(siteLibrary = null, siteLibraryNotice = "已加入 ${added} 部作品。" + if (selection.playlistIds.isNotEmpty()) "已保存 ${selection.playlistIds.size} 个作品集。" else "")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (backend.online.account.state.value == dialog.account) mutable.update { it.copy(siteLibrary = dialog.copy(error = onlineMessage(e))) }
            }
        }
    }
    fun saveOrigin(value: String, saved: () -> Unit = {}) = accountChange {
        backend.online.account.setApiBase(value)
        saved()
    }
    fun saveToken(origin: String, value: String?, done: () -> Unit) = accountChange {
        require(origin == backend.online.account.state.value.apiBase)
        backend.online.account.setToken(value); done()
    }
    fun loginSiteAccount(origin: String, name: String, password: String, done: () -> Unit) = accountChange(login = true) {
        backend.online.account.login(origin, name, password)
        done()
    }

    private fun accountChange(login: Boolean = false, change: suspend () -> Unit) {
        if (mutable.value.accountSaving || mutable.value.working) return
        mutable.update { it.copy(accountSaving = true, accountError = null, accountNotice = null) }
        scope.launch {
            try {
                change(); mutable.update { it.copy(accountNotice = if (login) "已登录 asmr.one。" else "来源设置已保存。") }
                if (login) previewSiteLibrary()
                // Replacing a token can leave hasToken unchanged; still invalidate authenticated results.
                ++browseGeneration; browseJob?.cancel()
                mutable.update { it.copy(page = null, requestedPage = 1, loading = false, loadingMore = false, moreError = null, feedRevision = it.feedRevision + 1) }
                if (browsing) search()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.update { it.copy(accountError = when {
                login && e is OnlineException -> e.message
                e is IllegalArgumentException -> "设置未保存。请检查来源地址与输入内容。"
                else -> onlineMessage(e)
            }) } }
            finally { mutable.update { it.copy(accountSaving = false) } }
        }
    }
    fun observeTasks() {
        tasksJob?.cancel()
        mutable.update { it.copy(tasksReady = false, tasksError = null) }
        tasksJob = scope.launch {
            try {
                backend.downloads.awaitReady()
                backend.downloads.tasks.collect { tasks -> mutable.update { it.copy(tasks = tasks, tasksReady = true) } }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.update { it.copy(tasksError = onlineMessage(e), tasksReady = true) } }
        }
    }
    fun taskAction(id: String, action: String) {
        if (id in mutable.value.taskBusy) return
        mutable.update { it.copy(taskBusy = it.taskBusy + id, actionError = null, notice = null) }
        scope.launch {
            try {
                when (action) {
                    "pause" -> backend.downloads.pause(id)
                    "resume" -> backend.downloads.resume(id)
                    "remove" -> backend.downloads.remove(id)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.update { it.copy(actionError = onlineMessage(e)) } }
            finally { mutable.update { it.copy(taskBusy = it.taskBusy - id) } }
        }
    }
    fun dismiss() { mutable.update { it.copy(actionError = null, notice = null) } }
}

internal fun onlineMessage(error: Exception): String = when ((error as? OnlineException)?.code) {
    OnlineError.AUTH_REQUIRED -> "来源需要认证或权限不足，请在在线来源设置中检查 Token。"
    OnlineError.NOT_FOUND -> "来源未找到作品或文件，请刷新作品。"
    OnlineError.RATE_LIMITED -> "来源请求过于频繁，请稍后重试。"
    OnlineError.SCHEMA_CHANGED -> "来源响应格式已变化，暂时无法读取。"
    OnlineError.SOURCE_CHANGED -> "远端文件已变化，请刷新作品后重新选择。"
    OnlineError.STORAGE -> "无法保存数据，请检查可用存储空间与文件权限。"
    OnlineError.NETWORK -> "网络或后台任务请求失败，请检查连接后重试。"
    null -> if (error is IllegalArgumentException) "选择的文件已变化或超过 500 项，请刷新作品后重新选择。" else "操作未完成，请重试。"
}
