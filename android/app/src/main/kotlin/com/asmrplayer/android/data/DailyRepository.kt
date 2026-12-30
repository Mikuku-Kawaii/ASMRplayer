package com.asmrplayer.android.data

import androidx.room.withTransaction
import com.asmrplayer.android.library.LibraryIndex
import com.asmrplayer.android.online.*
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private fun LibraryPreference.allows(rating: String) =
    (includeNsfw || rating != "NSFW") && (includeUnrated || rating != "UNRATED")

private fun identity(code: String?, origin: String, source: String?, local: String): String {
    val site = if (origin.isEmpty() || origin in ProviderAccount.OFFICIAL_BASES) "" else LibraryIndex.id(origin) + ":"
    return site + (code?.trim()?.uppercase()?.takeIf { it.matches(Regex("(RJ|VJ|BJ)[0-9]+")) }
        ?: source?.takeIf { it.isNotBlank() }?.let { "asmr:$it" } ?: "local:$local")
}

private data class Source(val account: ProviderAccountState, val prefs: LibraryPreference) {
    val scope = LibraryIndex.id(account.apiBase, account.cacheScope, account.accountName.orEmpty(), prefs.toString())
}

private fun DailyPick.card() = OnlineWork(requireNotNull(sourceId),key.substringAfterLast(':'),
    title,circle,voices,tags,cover,rating,score=score)

class DailyRepository internal constructor(private val backend: AndroidBackend, private val io: CoroutineScope) {
    private val db = backend.database
    private val dao = db.daily()
    private val online = backend.online
    private val library = backend.library
    private val gate = Mutex()
    private val generation = AtomicLong()
    private val writing = Mutex()
    internal val clockEpoch = db.dailyClockEpoch
    private val optionsState = MutableStateFlow(DailyOptions())
    val options = optionsState.asStateFlow()
    val syncRevision = dao.revision("syncRevision").distinctUntilChanged()
    val syncedPreferences = dao.revision("syncPreferences").distinctUntilChanged()
    val scopeKey = combine(online.account.state, library.preferences) { account, prefs -> Source(account, prefs).scope }.distinctUntilChanged()
    private val initialized = io.async { optionsState.value = dao.options() }

    suspend fun configure(next: DailyOptions, reset: Boolean = false) = withContext(Dispatchers.IO) {
        initialized.await()
        require(next.count in listOf(6,12,18) && next.explore in 0..2)
        writing.withLock {
            generation.incrementAndGet()
            db.withTransaction {
                if (next.offline != options.value.offline) dao.clearOffline()
                if (reset) {
                    val stamp = maxOf(System.currentTimeMillis(),(dao.read("syncReset")?.toLong() ?: 0L)+1)
                    dao.clearListening()
                    dao.clearDocuments()
                    dao.write(DailyDocument("syncReset",stamp.toString()))
                    dao.write(DailyDocument("seeded","true"))
                } else if (next.enabled && dao.read("seeded") == null) {
                    val zone = ZoneId.systemDefault()
                    for (rows in dao.initial().groupBy { it.trackId }.values) {
                        val row = rows.maxBy { it.estimate() }
                        val day = recommendationDay(Instant.ofEpochMilli(row.updatedMs).atZone(zone).toLocalDateTime())
                        dao.insert(DailyListen(row.versionId,day,true,row.estimate(),rows.any { it.completed }))
                    }
                    dao.write(DailyDocument("seeded","true"))
                }
                dao.write(DailyDocument("options",next.json()))
            }
            if (reset || next.enabled != options.value.enabled) clockEpoch.incrementAndGet()
            optionsState.value = next
            if (reset) db.onLocalChange(LocalChange.EDIT)
        }
    }

    internal fun record(id: String, day: Long, ms: Long, finished: Boolean, epoch: Long) {
        io.launch {
            // Only the playback service submits deltas. A failed statistics write must not interrupt audio.
            runCatching {
                writing.withLock {
                    if (!options.value.enabled || epoch != clockEpoch.get()) return@withLock
                    db.withTransaction {
                        if (epoch != clockEpoch.get()) return@withTransaction
                        dao.insert(DailyListen(id,day,false,0,false))
                        dao.add(id,day,ms,finished)
                    }
                    db.onLocalChange(LocalChange.POSITION)
                }
            }
        }
    }

    private suspend fun source() = Source(online.account.state.value, library.preferences.first())
    private suspend fun profile(today: Long, src: Source, dictionary: DailyTagIndex? = null): DailyProfile {
        val index = dictionary ?: DailyTagIndex.load(dao,src.scope)
        val prefs = src.prefs
        val profile = DailyProfile()
        val meta = db.metadata().observe().first().associateBy { it.workId }
        val offline = db.metadata().offlineWorks().first().toHashSet()
        val heard = dao.heard().toHashSet()
        val items = mutableMapOf<String,DailyPick>()
        for (work in library.works.first()) {
            val m = meta[work.id]
            val key = identity(work.code, m?.origin.orEmpty(), m?.sourceId, work.id)
            if (!prefs.allows(work.rating)) { profile.blocked.add(key); continue }
            if (work.id in heard) profile.heard.add(key)
            val p = DailyPick(key,work.title,index.names(m?.tags().orEmpty()),m?.voices().orEmpty(),m?.circle.orEmpty(),
                work.coverUri,m?.score,workId=work.id,rating=work.rating,favorite=work.favorite)
            if (work.id in offline) profile.local[key] = p
            items[work.id] = p
        }
        val history = dao.mergedHistory().filter { it.workId in items }
        val totals = mutableMapOf<String,Long>()
        val rows = history.groupBy { Triple(items.getValue(it.workId).key,it.day,it.estimated) }
        for ((group, signals) in rows.entries.sortedBy { it.key.first }) {
            if (group.third && Triple(group.first,group.second,false) in rows) continue
            val ms = signals.sumOf { it.ms }
            val finished = signals.any { it.finished }
            val total = (totals[group.first] ?: 0L) + ms
            totals[group.first] = total
            if (total >= 30000 || finished) profile.heard += group.first
            if (group.first in profile.blocked) continue
            val works = signals.map { items.getValue(it.workId) }
            val item = works.firstOrNull { it.favorite } ?: works.first()
            profile.learn(item,ms,finished,today-group.second,group.third)
        }
        return profile
    }
    suspend fun preferences() = withContext(Dispatchers.IO) {
        initialized.await()
        val src = source()
        val profile = profile(recommendationDay(), src)
        val negative = dao.feedback().filter { src.prefs.allows(it.item.rating) && it.item.key !in profile.blocked }
        check(src == source())
        profile.top().take(15) to negative
    }

    private suspend fun checkCurrent(src: Source, token: Long) {
        currentCoroutineContext().ensureActive()
        check(generation.get() == token && options.value.enabled && src == source()) { "每日推荐已更新，请重新打开。" }
    }

    private suspend fun candidates(profile: DailyProfile, src: Source, token: Long, index: DailyTagIndex): List<DailyPick> {
        val top = profile.top().take(3)
        val terms = (top + profile.top(true).filterNot(top::contains).take(2)).map(index::raw).filter { it.length <= 100 && it.none { ch -> ch == '$' || ch.isISOControl() } }
        val list = mutableListOf<DailyPick>()
        val queries = buildList {
            val charts = listOf("rate_average_2dp","release","popular")
            for (order in charts) add(Triple(order,1,""))
            for (page in 1..3) {
                if (terms.isEmpty() && page > 1) for (order in listOf("popular","rate_average_2dp","release")) add(Triple(order,page,""))
                for (tag in terms) add(Triple(if (page == 1) "dl_count" else "release",page,tag))
            }
        }
        withTimeoutOrNull(15000) {
            for ((order,page,tag) in queries.take(12)) {
                checkCurrent(src,token)
                val result = try {
                    online.browse(page=page, order=order, filters=BrowseFilters(tags=listOf(tag).filter(String::isNotBlank)))
                } catch (e: CancellationException) { throw e }
                catch (_: IllegalArgumentException) { continue }
                catch (_: Exception) { break }
                for (w in result.items) {
                    val key = identity(w.code,src.account.apiBase,w.sourceId,"")
                    if (tag.isEmpty()) profile.noteChart(order, key)
                    list += DailyPick(key,w.title,index.names(w.tags),
                        w.voices,w.circle,w.coverUrl,w.score,w.sourceId,rating=w.rating)
                }
                if (list.size >= 144) break
            }
        }
        return list
    }

    suspend fun feed(forceOffline: Boolean = false): DailyFeed = withContext(Dispatchers.IO) {
        initialized.await()
        gate.withLock {
            val today = recommendationDay()
            val src = source()
            val token = generation.get()
            checkCurrent(src,token)
            val opt = options.value
            val revision = dao.read("syncRevision")
            var index = DailyTagIndex.load(dao,src.scope)
            var profile = profile(today,src,index)
            val feedback = dao.feedback()
            val live = dao.feed(false)?.takeIf { it.accepts(today,src.scope) }
            if (!forceOffline && live != null) {
                checkCurrent(src,token)
                return@withLock live.filtered(profile,feedback)
            }
            var limited = false
            if (!forceOffline && profile.weights.isNotEmpty() && (index.rows.isEmpty() || today - index.day >= 7)) {
                checkCurrent(src,token)
                val fresh = withTimeoutOrNull(4000) {
                    try {
                        val base = src.account.apiBase
                        val response = online.provider.http.text("$base/api/tags/",online.account.headers(base))
                        DailyTagIndex.fromResponse(today,src.scope,response)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        limited = e is OnlineException && e.code == OnlineError.RATE_LIMITED
                        null
                    }
                }
                if (fresh != null) {
                    index = fresh
                    writing.withLock {
                        checkCurrent(src,token)
                        dao.write(DailyDocument("tag-index",fresh.json()))
                    }
                    profile = profile(today,src,index)
                }
            }
            val pool = if (forceOffline || limited) emptyList() else candidates(profile,src,token,index)
            checkCurrent(src,token)
            val offline = pool.isEmpty()
            val cached = if (offline) dao.feed(true)?.takeIf { it.accepts(today,src.scope) } else null
            if (cached != null) {
                val valid = cached.filtered(profile,feedback)
                if (valid.items.isNotEmpty() || profile.local.isEmpty()) return@withLock valid
            }
            val pinned = if (!offline) emptyList() else live?.items.orEmpty().mapNotNull { p ->
                profile.local[p.key]?.copy(why=p.why)?.takeUnless { item -> feedback.any { it.item.key == item.key } || item.key in profile.blocked }
            }
            val available = if (offline && opt.offline) profile.local.values.toList() else pool
            val ranked = profile.rank(available,feedback,dao.seen(),today,opt)
            val picks = (pinned + ranked).distinctBy { it.key }
            val result = DailyFeed(today,src.scope,offline,picks.take(opt.count),picks.drop(opt.count))
            writing.withLock {
                checkCurrent(src,token)
                check(recommendationDay() == today) { "新一期已更新，请重试。" }
                if (result.items.isNotEmpty()) db.withTransaction {
                    check(revision == dao.read("syncRevision")) { "每日推荐已更新，请重新打开。" }
                    dao.saveFeed(result)
                }
            }
            result
        }
    }
    suspend fun change(feed: DailyFeed, key: String, action: String, kind: String = "", value: String = "") =
        withContext(Dispatchers.IO) {
            writing.withLock {
                val src = source()
                val today = recommendationDay()
                val profile = profile(today,src)
                db.withTransaction {
                    val current = requireNotNull(dao.feed(feed.offline))
                    val negative = dao.feedback().toMutableList()
                    val filtered = current.filtered(profile,negative)
                    check(filtered == feed && feed.accepts(today,src.scope) && options.value.enabled && src == source()) {
                        "每日推荐已更新，请重新打开。"
                    }
                    val items = filtered.items.toMutableList()
                    val reserve = filtered.reserve.filterNot { it.key in profile.heard }.toMutableList()
                    when (action) {
                        "reject" -> {
                            val i = items.indexOfFirst { it.key == key }
                            require(i >= 0)
                            val item = items.removeAt(i)
                            val next = reserve.removeFirstOrNull()
                            if (next != null) items.add(i,next)
                            negative.add(0,DailyFeedback(item,today,src.scope,feed.offline,i,next?.key))
                        }
                        "reason", "undo" -> {
                            val i = negative.indexOfFirst { it.item.key == key && it.scope == src.scope && it.day == today && it.offline == feed.offline }
                            require(i >= 0)
                            val f = negative[i]
                            if (action == "reason") {
                                negative[i] = f.copy(kind=kind,value=value).also { require(it.valid() && value.toByteArray().size <= 1024) }
                            } else {
                                negative.removeAt(i)
                                if (key !in profile.blocked && (!feed.offline || key in profile.local)) {
                                    val replacement = items.indexOfFirst { it.key == f.replacement }
                                    if (replacement >= 0) reserve.add(0,items.removeAt(replacement))
                                    items.add(f.index.coerceAtMost(items.size),f.item)
                                }
                            }
                        }
                        else -> error("无效的推荐操作")
                    }
                    val result = feed.copy(items=items,reserve=reserve)
                    dao.saveFeed(result)
                    dao.saveFeedback(negative)
                    dao.markFeedback(key)
                    generation.incrementAndGet()
                    result
                }.also { db.onLocalChange(LocalChange.EDIT) }
            }
        }

    suspend fun restore(key: String) = withContext(Dispatchers.IO) {
        writing.withLock {
            generation.incrementAndGet()
            db.withLocalEdit {
                dao.saveFeedback(dao.feedback().filterNot { it.item.key == key })
                dao.markFeedback(key)
            }
        }
    }

    private suspend fun verify(feed: DailyFeed, src: Source, token: Long) {
        checkCurrent(src,token)
        check(feed.scope == src.scope && feed.items.isNotEmpty()) { "推荐已更新，请重新打开。" }
    }

    // Likes can change in the library or during sync without changing today's saved order.
    internal fun favoriteKeys(items: List<DailyPick>, base: String): Flow<Set<String>> {
        if (items.isEmpty()) return flowOf(emptySet())
        val cards = items.filter { it.workId == null }.associate { it.key to it.card() }
        val ids = items.mapNotNull { it.workId } + cards.values.map { LibraryIndex.id("asmr_one",base,it.sourceId) }
        return db.metadata().observeCardEntries(ids, cards.values.map { it.sourceId }, cards.values.map { it.code })
            .map { rows ->
                val index = AccountLibraryImport.LibraryIndexBySource(rows,base)
                buildSet {
                    for (item in items) {
                        val work = if (item.workId != null) index.byId[item.workId] else index.existing(cards.getValue(item.key))
                        if (work?.favorite == true) add(item.key)
                    }
                }
            }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    private suspend fun resolveCard(item: DailyPick, src: Source) =
        item.workId ?: online.accountLibrary.cacheCard(item.card(),src.account)

    suspend fun setFavorite(feed: DailyFeed, key: String, favorite: Boolean) = withContext(Dispatchers.IO) {
        val src = source()
        val token = generation.get()
        verify(feed,src,token)
        val item = feed.items.single { it.key == key }
        db.withLocalEdit {
            val saved = dao.feed(feed.offline)
            check(saved != null && saved.accepts(recommendationDay(),src.scope) &&
                saved.day == feed.day && item in saved.items) { "每日推荐已更新，请重新打开。" }
            val id = resolveCard(item,src)
            verify(feed,src,token)
            check(db.library().favorite(id,favorite) == 1) { "作品已移除，请重新打开每日推荐。" }
        }
    }

    suspend fun save(feed: DailyFeed, name: String) = withContext(Dispatchers.IO) {
        val src = source()
        val token = generation.get()
        verify(feed,src,token)
        val works = feed.items.map { CollectionWork(resolveCard(it,src)) }
        verify(feed,src,token)
        backend.queueGroups.create(name,works=works)
    }

    suspend fun versions(feed: DailyFeed, prefs: FilePreferences, shuffle: Boolean, key: String? = null) = withContext(Dispatchers.IO) {
        val src = source()
        val token = generation.get()
        verify(feed,src,token)
        val positions = library.positions.first().filter { !it.completed && it.positionMs > 0 }.associateBy { it.versionId }
        val local = if (feed.offline) dao.offlineVersions().toHashSet() else null
        val works = feed.items.filter { key == null || it.key == key }
        val result = mutableListOf<String>()
        for (p in if (shuffle) works.shuffled() else works) {
            verify(feed,src,token)
            val id = try {
                if(p.sourceId == null) requireNotNull(p.workId)
                else online.importWork(requireNotNull(p.sourceId),addToLibrary=false,reuseDetail=true).workId
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { continue }
            val work = library.work(id) ?: continue
            if (!src.prefs.allows(work.rating)) continue
            val versions = library.versions(id).first().filter { local == null || it.id in local }
            val last = versions.mapNotNull { positions[it.id] }.maxByOrNull { it.updatedMs }
            result += collectionChapters(CollectionWork(id),versions,prefs,last?.versionId)
        }
        verify(feed,src,token)
        check(result.isNotEmpty()) { "没有可播放的作品，当前队列已保留。" }
        result.toList()
    }
}
