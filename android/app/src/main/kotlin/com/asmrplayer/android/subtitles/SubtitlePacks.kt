package com.asmrplayer.android.subtitles

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.edit
import com.asmrplayer.android.data.SubtitleSource
import com.asmrplayer.android.library.LibraryIndex
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

private const val ORIGIN = "https://one.10071008.xyz/"
private const val MIB = 1024 * 1024
private const val INDEX_TTL_MS = 3_600_000L
private const val RETRY_DELAY_MS = 300_000L
private val codePattern = Regex("(?i)(?<![a-z0-9])((?:RJ|BJ|VJ))([0-9]{5,9})(?![a-z0-9])")
private val directoryPattern = Regex("(?:[a-zA-Z0-9_-]+/)+")
private val labels = linkedMapOf(
    "local" to "本地包", "official" to "DLsite 官中 · YAAS",
    "fenghua" to "风花雪月 · YAAS", "arctic" to "北极 · YAAS", "manual" to "来春屋·人工",
    "one" to "ASMR.one 合集 · YAAS", "lrclib" to "LRCLIB", "ai" to "来春屋·AI",
    "github" to "日中字幕库 · AI", "whisper" to "Whisper · YAAS",
)

internal fun packTier(kind: String) = when (kind) {
    "local" -> 0
    "official" -> 1
    "fenghua", "arctic", "manual" -> 2
    "one", "lrclib" -> 3
    else -> 4
}

private val aiTag = Regex("""(?i)(?:^|[^a-z])(?:ai|whisper)(?:[^a-z]|$)|机翻|機翻|机器翻译""")
internal fun onlineTier(path: String) = when {
    aiTag.containsMatchIn(path) -> 4
    "官中" in path || "官方中文" in path -> 1
    "人工" in path || "汉化组" in path || "漢化組" in path -> 2
    else -> 3
}

internal fun packCode(value: String?): String? {
    val match = codePattern.find(value.orEmpty()) ?: return null
    return match.groupValues[1].uppercase() + match.groupValues[2].padStart(6, '0')
}

// Normalize once per index refresh, not once per track in the queue.
internal class PackIndex(index: JSONObject) {
    private class Source(val kind: String, val dir: String, val codes: Set<String>)
    private val sources = buildList {
        val rows = index.getJSONArray("sources")
        for (i in 0 until rows.length()) {
            val source = rows.optJSONObject(i) ?: continue
            val dir = source.optString("dir").removePrefix(ORIGIN).removePrefix("/")
            if (!directoryPattern.matches(dir)) continue
            val ids = source.optJSONArray("ids") ?: continue
            val codes = (0 until ids.length()).mapNotNullTo(hashSetOf()) { packCode(ids.optString(it)) }
            val kind = if (source.optString("key") == "manual") "manual" else "ai"
            add(Source(kind, dir, codes))
        }
    }

    fun urls(code: String): Map<String, String> = buildMap {
        require(packCode(code) == code)
        for (source in sources) if (code in source.codes) {
            put(source.kind, "$ORIGIN${source.dir}$code.zip")
        }
    }
}

private fun InputStream.copyBounded(out: OutputStream, limit: Int) {
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        total += n
        require(total <= limit) { "字幕包或字幕文件过大" }
        out.write(buffer, 0, n)
    }
}

private fun InputStream.bounded(limit: Int) =
    ByteArrayOutputStream().also { copyBounded(it, limit) }.toByteArray()

// Archive paths are display names only. Never extract on-disk paths from the ZIP.
internal fun packEntries(zip: ZipFile, code: String): List<String> {
    require(zip.size() <= 512) { "字幕包内文件过多" }
    val paths = linkedSetOf<String>()
    var total = 0L
    for (entry in zip.entries()) {
        val name = entry.name
        if (entry.isDirectory || name.length > 512 || name.startsWith("__MACOSX/") ||
            name.any { it.isISOControl() || it == '\\' || it == ':' } ||
            name.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
            name.substringAfterLast('.', "").lowercase() !in LibraryIndex.subtitleExtensions ||
            packCode(name)?.let { it != code } == true) continue
        require(entry.size in 1..8L * MIB && paths.add(name)) { "字幕包内文件无效" }
        total += entry.size
        require(total <= 32L * MIB) { "解压后字幕过大" }
    }
    require(paths.isNotEmpty()) { "字幕包内没有本作品的可用字幕" }
    return paths.toList()
}

internal val SubtitleSource.isPack get() = uri.startsWith("subtitle-pack:")

internal class PackLookupFailure(val reason: String, val status: Int? = null) : Exception(reason)

internal class SubtitlePacks(
    private val context: Context,
    private val client: Lazy<OkHttpClient> = lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(20, TimeUnit.SECONDS).build()
    },
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val prefs = context.getSharedPreferences("subtitle-packs", Context.MODE_PRIVATE)
    val enabled = MutableStateFlow(prefs.getBoolean("online", false))
    val changes = MutableStateFlow(0)
    private val mutex = Mutex()
    private var index: Pair<Long, PackIndex>? = null
    private val retryAfter = mutableMapOf<String, Long>()

    fun enable(value: Boolean) {
        prefs.edit { putBoolean("online", value) }
        enabled.value = value
        if (!value && client.isInitialized()) client.value.dispatcher.cancelAll()
    }

    private fun file(kind: String, code: String): File {
        require(kind in labels && packCode(code) == code)
        val base = if (kind == "local") context.filesDir else context.cacheDir
        return File(base, "subtitle-packs/$code-$kind.zip")
    }

    // Called on Dispatchers.IO under mutex. A cancelled playback session must
    // release the connection so the next track doesn't wait for its timeout.
    private suspend fun <T> fetch(request: Request, force: Boolean, read: (InputStream) -> T): T {
        currentCoroutineContext().ensureActive()
        check(enabled.value || force)
        val url = if (allowedDistribution(request.url.toString())) YAAS else request.url.toString()
        if (!force && url in retryAfter) throw PackLookupFailure("字幕源暂不可用，已暂停自动重试。")
        try {
            val result = suspendCancellableCoroutine<T> { continuation ->
                val call = client.value.newCall(request.newBuilder()
                    .header("User-Agent", "ASMRplayer/${com.asmrplayer.android.BuildConfig.VERSION_NAME} (https://github.com/Mikuku-Kawaii/ASMRplayer)").build())
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resumeWith(runCatching {
                    call.execute().use { response ->
                        if (response.code != 200) throw PackLookupFailure("字幕源返回 HTTP ${response.code}。", response.code)
                        read(requireNotNull(response.body).byteStream())
                    }
                })
            }
            retryAfter.remove(url)
            return result
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (enabled.value) retryAfter[url] = now() + RETRY_DELAY_MS
            throw e
        }
    }

    // Called with the current track during playback. A hit for another track
    // must not prevent the next source from filling a gap.
    suspend fun lookup(code: String, force: Boolean, target: PackTrack? = null,
        needsAi: suspend () -> Boolean = { true },
        onVerification: () -> Unit = {}): Int = withContext(Dispatchers.IO) {
        mutex.withLock {
            val session = currentCoroutineContext()
            session.ensureActive()
            check(enabled.value || force)
            require(packCode(code) == code)
            val start = now()
            retryAfter.entries.removeAll { it.value <= start }
            val catalog = SubtitleCatalog { req, limit -> fetch(req, force) { it.bounded(limit) } }
            var legacy: Map<String, String>? = null
            var hits: List<PackHit>? = null
            var failure: Exception? = null
            var blocked = false
            var refreshed = false
            var count = 0
            for (kind in labels.keys) {
                session.ensureActive()
                if (!force && !enabled.value) break
                if (kind == "local") continue
                if (kind == "ai" && !needsAi()) break
                val original = kind == "manual" || kind == "ai"
                if (!original && !code.startsWith("RJ")) continue
                val yaas = !original && kind != "github" && kind != "lrclib"
                val pack = file(kind, code)
                val key = "$kind:$code"
                if ((force || !pack.isFile) && !(yaas && blocked) && (force || key !in retryAfter)) {
                    try {
                        val bytes = when {
                            yaas -> {
                                if (hits == null) {
                                    hits = emptyList()
                                    hits = catalog.search(code)
                                }
                                hits.firstOrNull { it.kind == kind }?.let { catalog.download(it) }
                            }
                            original -> {
                                if (legacy == null) {
                                    legacy = emptyMap()
                                    val data = index?.takeIf { !force && start - it.first in 0 until INDEX_TTL_MS }?.second
                                        ?: fetch(Request.Builder().url(ORIGIN + "api/index.json").build(), force) {
                                            PackIndex(JSONObject(it.bounded(8 * MIB).toString(Charsets.UTF_8)))
                                        }.also { index = now() to it }
                                    legacy = data.urls(code)
                                }
                                legacy[kind]?.let { url ->
                                    fetch(Request.Builder().url(url).build(), force) { it.bounded(16 * MIB) }
                                }
                            }
                            kind == "github" -> catalog.github(code)
                            else -> catalog.lrclib(code)
                        }
                        if (bytes != null) {
                            session.ensureActive()
                            save(kind, code, bytes.inputStream(), force) { session.ensureActive() }
                            refreshed = true
                            retryAfter.remove(key)
                        } else if (!original) retryAfter[key] = now() + RETRY_DELAY_MS
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        session.ensureActive()
                        if (yaas && e is PackLookupFailure && e.status == 403) {
                            blocked = true
                            onVerification()
                        }
                        if (failure == null) failure = e
                        if (!original) retryAfter[key] = now() + RETRY_DELAY_MS
                    }
                }
                if (!pack.isFile || !available(kind, code)) continue
                count++
                if (target != null && matches(pack, code, target)) break
            }
            if (!blocked && (count == 0 || (force && !refreshed))) failure?.let { throw it }
            count
        }
    }

    private fun matches(file: File, code: String, target: PackTrack) = runCatching {
        ZipFile(file).use { zip ->
            val paths = packEntries(zip, code)
            paths.any { path ->
                SubtitleMatcher.score(path, target.title, target.directory, target.count, paths.size) > 0 &&
                    runCatching { decode(zip, path).cues.isNotEmpty() }.getOrDefault(false)
            }
        }
    }.getOrDefault(false)

    suspend fun importZip(code: String, uri: Uri) = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            save("local", code, input) { ensureActive() }
        }
    }

    private fun save(kind: String, code: String, input: InputStream, manual: Boolean = false, checkActive: () -> Unit) {
        val target = file(kind, code)
        val folder = requireNotNull(target.parentFile)
        folder.mkdirs()
        val temp = File.createTempFile("pack", ".tmp", folder)
        try {
            temp.outputStream().use { input.copyBounded(it, 16 * MIB) }
            checkActive()
            ZipFile(temp).use { zip ->
                val valid = packEntries(zip, code).any { path ->
                    runCatching { decode(zip, path).cues.isNotEmpty() }.getOrDefault(false)
                }
                require(valid) { "字幕包没有可读取的时间轴" }
            }
            checkActive()
            check(kind == "local" || manual || enabled.value)
            check(temp.renameTo(target)) { "无法保存字幕包" }
            if (manual) prefs.edit { putBoolean("fetched:$code:$kind", true) }
            changes.update { it + 1 }
        } finally {
            temp.delete()
        }
    }

    private fun available(kind: String, code: String) =
        kind == "local" || enabled.value || prefs.getBoolean("fetched:$code:$kind", false)

    fun sources(version: String, code: String): List<SubtitleSource> = labels.flatMap { (kind, label) ->
        val path = file(kind, code)
        if (!available(kind, code) || !path.isFile) return@flatMap emptyList()
        runCatching {
            ZipFile(path).use { zip ->
                packEntries(zip, code).map { entry ->
                    val id = "pack-" + LibraryIndex.id(version, code, kind, entry)
                    SubtitleSource(id, version, null, entry, "subtitle-pack:$kind:$code", "$label · $entry",
                        entry.substringAfterLast('.').lowercase())
                }
            }
        }.getOrDefault(emptyList())
    }

    fun read(source: SubtitleSource): SubtitleTimeline {
        val (_, kind, code) = source.uri.split(':')
        check(available(kind, code))
        return ZipFile(file(kind, code)).use { zip -> decode(zip, source.relativePath) }
    }

    private fun decode(zip: ZipFile, path: String): SubtitleTimeline {
        val entry = requireNotNull(zip.getEntry(path))
        val data = zip.getInputStream(entry).use { it.bounded(8 * MIB) }
        return SubtitleParser.decode(data, path.substringAfterLast('.').lowercase())
    }
}
