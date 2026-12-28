package com.asmrplayer.android.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

// Only compact, stable version IDs cross the session boundary for a work.
// Direct file opens, download batches and saved track playlists retain their own limits.
internal const val MAX_PLAYBACK_VERSIONS = 2_000

/** Only folder keys and explicit differences are persisted. New directories keep their automatic selection. */
internal data class WorkOrder(
    val mode: ContinuationMode? = null,
    val order: List<String> = emptyList(),
    val included: Set<String> = emptySet(),
    val excluded: Set<String> = emptySet(),
) {
    fun select(folder: PlaybackFolder, checked: Boolean): WorkOrder = copy(
        included = if (checked && !folder.automatic) included + folder.key else included - folder.key,
        excluded = if (!checked && folder.automatic) excluded + folder.key else excluded - folder.key,
    )
}

internal class WorkOrderStore(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("work-folder-order-v1", Context.MODE_PRIVATE)

    fun read(id: String): WorkOrder {
        val text = store.getString(id, null) ?: return WorkOrder()
        val obj = try { JSONObject(text) } catch (_: org.json.JSONException) { return WorkOrder() }
        fun list(name: String) = obj.optJSONArray(name)?.let { a -> List(a.length()) { a.optString(it) }.distinct() }.orEmpty()
        return WorkOrder(ContinuationMode.entries.find { it.key == obj.optString("mode") },
            list("order"), list("included").toSet(), list("excluded").toSet())
    }

    fun save(id: String, value: WorkOrder) {
        val editor = store.edit()
        if (value == WorkOrder()) editor.remove(id) else editor.putString(id, JSONObject()
            .put("mode", value.mode?.key).put("order", JSONArray(value.order))
            .put("included", JSONArray(value.included)).put("excluded", JSONArray(value.excluded)).toString())
        editor.apply()
    }
}

internal data class PlaybackFolder(
    val key: String, val path: String, val format: String, val tracks: List<VersionDetail>,
    val automaticTracks: List<VersionDetail> = tracks, val reason: String = "",
) {
    val automatic get() = automaticTracks.isNotEmpty()
    fun selected(edits: WorkOrder) = key !in edits.excluded && (automatic || key in edits.included)
}

internal data class FolderPlan(val folders: List<PlaybackFolder>, val ids: List<String>)

internal data class WorkPlaybackQueues(val work: List<String>, val fromTrack: List<String>)

/** Mirrors the desktop work_order planner. Only inspect directory and track metadata. */
internal object FolderSequence {
    /** A row anchors its folder, while the exact start index is supplied separately to playback. */
    fun queues(versions: List<VersionDetail>, prefs: FilePreferences, edits: WorkOrder,
               visible: List<String>, explicitFolder: Boolean): WorkPlaybackQueues {
        if ((edits.mode ?: prefs.continuation) == ContinuationMode.Off) return WorkPlaybackQueues(visible, visible)
        val first = visible.firstOrNull()
        val work = plan(versions, prefs, edits, first.takeIf { explicitFolder })
        val fromTrack = if (first == null || explicitFolder || (work.folders.size == 1 && work.ids.isNotEmpty()))
            work.ids else plan(versions, prefs, edits, first).ids
        return WorkPlaybackQueues(work.ids, fromTrack)
    }

    private fun fold(text: String) = buildString {
        text.forEach { c -> when (c) {
            in '！'..'～' -> append(c - 0xfee0)
            in '①'..'⑳' -> append(c.code - 0x245f)
            in 'Ⅰ'..'Ⅻ' -> append(c.code - 0x215f)
            in 'ⅰ'..'ⅻ' -> append(c.code - 0x216f)
            else -> append(c)
        } }
    }.lowercase(Locale.ROOT)

    private val ordinal = Regex("""^[^\p{L}\d]*(?:(?:track|chapter|part|disc|disk|cd|day|vol|scene|episode|ep|tr|第)[\s._#-]*)?([0-9]{1,5}|[零〇一二两兩三四五六七八九十百]{1,6}|[ivx]{1,5})(.*)$""")
    private val unit = Regex("""^\s*(?:k?hz|bit|kbps|mbps|ch\b|分|秒|年|月|歳|岁|時間|小时|min|hour|d\b|d音|dサウンド)""")
    private val roman = "i ii iii iv v vi vii viii ix x xi xii xiii xiv xv xvi xvii xviii xix xx".split(" ")

    private fun number(name: String): Int? {
        val text = fold(name)
        val (num, tail) = ordinal.matchEntire(text)?.destructured ?: return null
        if (unit.containsMatchIn(tail)) return null
        num.toIntOrNull()?.let { return it.takeUnless { n -> n in 1900..2099 || tail.firstOrNull()?.isDigit() == true } }
        if (num.first() in 'a'..'z') {
            if (tail.firstOrNull()?.let { it in 'a'..'z' } == true) return null
            return (roman.indexOf(num) + 1).takeIf { it > 0 }
        }
        if ('第' !in text && tail.isNotEmpty() && tail.first().isLetter() && tail.first() !in "章話话部卷回夜日幕集編篇") return null
        var value = 0
        var digit = 0
        for (c in num) {
            if (c == '十' || c == '百') {
                value += digit.coerceAtLeast(1) * (if (c == '十') 10 else 100)
                digit = 0
            } else digit = digit * 10 + if (c == '两' || c == '兩') 2 else "零一二三四五六七八九".indexOf(c).coerceAtLeast(0)
        }
        return value + digit
    }

    private val promo = Regex("试听|試聽|試聴|体験版|體驗版|サンプル|预告|預告|予告|trailer|preview|sample|过往作品|過往作品")
    private val talk = Regex("自由谈话|自由談話|フリートーク|freetalk|free talk|free_talk|杂谈|雜談|ng集|ng片段|額外循環音效|额外循环音效")
    private val bonus = Regex("特典|おまけ|bonus|extra|ボーナス")
    private val intro = Regex("序章|序幕|开场|開場|プロローグ|prologue|opening")
    private val after = Regex("后日谈|後日談|after story|afterstory|アフターストーリー")
    private val end = Regex("终章|終章|エピローグ|epilogue|ending")
    private val first = Regex("前編|前篇|上篇|前半|本編|本篇|正片|正篇")
    private val last = Regex("後編|后篇|下篇|後半|后半")
    private fun category(s: String) = when {
        promo.containsMatchIn(s) -> "试听"
        talk.containsMatchIn(s) -> "花絮"
        bonus.containsMatchIn(s) -> "特典"
        else -> ""
    }
    private fun phase(name: String): Int {
        val s = fold(name)
        return when (category(s)) {
            "试听" -> 7
            "花絮" -> 6
            "特典" -> 5
            else -> when {
                intro.containsMatchIn(s) -> -1
                after.containsMatchIn(s) -> 4
                end.containsMatchIn(s) -> 3
                last.containsMatchIn(s) -> 2
                first.containsMatchIn(s) -> 0
                else -> 1
            }
        }
    }

    private fun <T> sequence(items: List<T>, name: (T) -> String): List<T> =
        items.groupBy { phase(name(it)) }.toSortedMap().values.flatMap { run ->
            val numbered = run.mapIndexedNotNull { i, item -> number(name(item))?.let { it to i } }
            val result = run.toMutableList()
            numbered.zip(numbered.sortedBy { it.first }) { slot, source -> result[slot.second] = run[source.second] }
            result
        }

    private val edition = Regex("""(?:se|効果音|效果音|音效)[\s_.-]*(?:なし|無し|ナシ|無|あり|有り|アリ|有)|[无無有含带帶]\s*(?:se\s*(?:音效|效果音)?|効果音|效果音|音效)|(?:without|no|with)[\s_.-]*se\b|なし版|無し版|あり版|有り版""")
    private val dry = Regex("""[无無](?:背景音[乐樂]|bgm)|bgm\s*(?:なし|無し|ナシ|無)|no[ _-]*bgm|差分版""")
    private val codec = Regex("""(^|[^a-z])(?:wav|wave|flac|mp3|m4a|opus|aac|ogg|alac|aiff)(?:版|形式)?($|[^a-z])""")
    private val generic = setOf("", "正片", "本編", "本篇", "音频", "音声", "形式")
    private fun logical(part: String): String? {
        val s = fold(part)
        val base = s.replace(edition, " ").replace(dry, " ").replace(codec, "$1 $2")
        if (base == s) return s
        val stem = base.filter { it.isLetterOrDigit() }.removeSuffix("版")
        return stem.takeUnless { it.trimStart { c -> c.isDigit() } in generic }
    }

    private fun stem(title: String) = fold(title).replace(edition, "").replace(codec, "$1$2").filter { it.isLetterOrDigit() }
    private fun sameDuration(a: Long?, b: Long?) = a == null || b == null || a <= 0 || b <= 0 ||
        abs(a-b) <= maxOf(2500L, maxOf(a,b)/20)

    private class Group(val folder: PlaybackFolder) {
        val physical = folder.path.split('/', '\\').filter { it.isNotEmpty() }
        val logical = physical.mapNotNull(::logical)
        val effect = directoryEffects(folder.path)
        val noBgm = dry.containsMatchIn(fold(folder.path))
    }

    private fun branches(groups: List<Group>, physical: Boolean, depth: Int = 0): List<Group> {
        if (groups.size < 2 || depth >= 128) return groups
        val children = groups.groupBy { (if (physical) it.physical else it.logical).getOrNull(depth) }
        return children[null].orEmpty() + sequence(children.keys.filterNotNull()) { it }
            .flatMap { branches(children.getValue(it), physical, depth+1) }
    }

    fun plan(versions: List<VersionDetail>, prefs: FilePreferences, edits: WorkOrder, start: String? = null): FolderPlan {
        val mode = edits.mode ?: prefs.continuation
        val playable = versions.filter { it.available }.distinctBy { it.id }
        if (mode == ContinuationMode.Off) {
            val byPath = playable.groupBy { it.groupPath to it.format }
            val folder = playable.find { it.id == start }?.let { it.groupPath to it.format }
                ?: preferredDirectory(byPath.keys.toList(), prefs, null)
            return FolderPlan(emptyList(), byPath[folder].orEmpty().map { it.id })
        }
        val groups = playable.groupBy { it.format.lowercase(Locale.ROOT) + ":" + it.groupPath }
            .map { (key, items) ->
                val track = items.first()
                Group(PlaybackFolder(key, track.groupPath, track.format.lowercase(Locale.ROOT), sequence(items) { it.title }))
            }
        val anchor = groups.find { it.folder.tracks.any { track -> track.id == start } }
        val effect = anchor?.effect?.takeUnless { it == EffectPreference.Any } ?: prefs.effects
        val format = anchor?.folder?.format ?: prefs.format.key
        val common = groups.firstOrNull()?.logical?.indices?.takeWhile { i ->
            groups.all { it.logical.getOrNull(i) == groups.first().logical[i] }
        }?.size ?: 0
        val byPreference = groups.sortedWith(compareBy<Group> { it != anchor }
            .thenBy { if (effect == EffectPreference.Any || it.effect == effect) 0 else if (it.effect == EffectPreference.Any) 1 else 2 }
            .thenBy { it.noBgm != (anchor?.noBgm ?: false) }.thenBy { it.folder.format != format })
        val claimed = mutableMapOf<Pair<List<String>, String>, MutableList<Pair<Group, Long?>>>()
        val choices = byPreference.associateWith { group ->
            val folder = group.folder
            val label = category(group.logical.drop(common).joinToString("/"))
            if (mode == ContinuationMode.All) folder
            else if (label.isNotEmpty() && !(label == "特典" && prefs.includeBonus)) folder.copy(automaticTracks = emptyList(), reason = label)
            else {
                val tracks = folder.tracks.filter { track ->
                    val name = stem(track.title)
                    val known = claimed.getOrPut(group.logical to name) { mutableListOf() }
                    val duplicate = name.isNotEmpty() && known.any { (other, duration) ->
                        (other.folder.format != folder.format || other.effect != group.effect || other.noBgm != group.noBgm) &&
                            sameDuration(track.durationMs, duration)
                    }
                    if (!duplicate) known.add(group to track.durationMs)
                    !duplicate
                }
                folder.copy(automaticTracks = tracks, reason = when (tracks.size) {
                    0 -> "其他版本"
                    folder.tracks.size -> ""
                    else -> "仅补缺失音轨"
                })
            }
        }
        val folders = branches(groups, mode == ContinuationMode.All).map { choices.getValue(it) }.toMutableList()
        if (folders.isNotEmpty() && folders.none { it.automatic }) {
            folders[0] = folders[0].copy(automaticTracks = folders[0].tracks, reason = "")
        }
        val rank = edits.order.withIndex().associate { it.value to it.index }
        folders.sortBy { rank[it.key] ?: Int.MAX_VALUE }
        val ids = folders.flatMap { folder ->
            when {
                folder.key == anchor?.folder?.key -> folder.tracks
                !folder.selected(edits) -> emptyList()
                folder.key in edits.included -> folder.tracks
                else -> folder.automaticTracks
            }.map { it.id }
        }
        return FolderPlan(folders, ids)
    }
}
