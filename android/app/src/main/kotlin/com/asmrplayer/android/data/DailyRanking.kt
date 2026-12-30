package com.asmrplayer.android.data

import java.time.LocalDateTime
import kotlin.math.ln1p
import kotlin.math.pow
import kotlin.math.roundToLong

internal fun recommendationDay(now: LocalDateTime = LocalDateTime.now()) = now.minusHours(6).toLocalDate().toEpochDay()

data class DailyOptions(val enabled: Boolean = false, val count: Int = 12, val explore: Int = 1, val offline: Boolean = true)

data class DailyPick(val key: String, val title: String = "", val tags: List<String> = emptyList(),
    val voices: List<String> = emptyList(), val circle: String = "", val cover: String? = null,
    val score: Double? = null, val sourceId: String? = null, val workId: String? = null,
    val rating: String = "UNRATED", val favorite: Boolean = false, val why: String = "")

data class DailyFeedback(val item: DailyPick, val day: Long, val scope: String, val offline: Boolean, val index: Int,
    val replacement: String?, val kind: String = "work", val value: String = "") {
    fun valid() = when (kind) {
        "work", "heard" -> value.isEmpty()
        "tag" -> value in item.tags
        "voice" -> value in item.voices
        "circle" -> value.isNotBlank() && value == item.circle
        else -> false
    }

    fun penalty(p: DailyPick, today: Long): Double {
        val amount = when (kind) {
            "tag" -> if (value in p.tags) 20.0 else 0.0
            "voice" -> if (value in p.voices) 20.0 else 0.0
            "circle" -> if (value == p.circle) 20.0 else 0.0
            "work" -> 3.0 * item.tags.count { it in p.tags } / item.tags.size.coerceAtLeast(1)
            else -> 0.0
        }
        return amount * decay(today - day)
    }
}

internal fun dailyTags(names: List<String>) = names.mapNotNull {
    when (it.trim().lowercase()) {
        "", "成人向", "全年龄", "r18", "r-18", "nsfw", "sfw" -> null
        "耳かき", "耳掻き", "掏耳朵" -> "掏耳"
        "囁き", "ささやき", "耳語" -> "耳语"
        "睡眠導入" -> "睡眠"
        "雨音" -> "雨声"
        "asmr" -> "ASMR"
        else -> it.trim()
    }
}.distinct()

// Only standalone bonus labels, never a full title advertising bundled extras.
private val standaloneBonus = Regex("""(?i)^[\s【「(\[（]*(?:(?:期間|初回|数量|早期|予約|購入者?|店舗|首发|限时|先着|限定|限量|购入|追加|同梱|DLsite|附赠|特別)\s*)*(?:特典(?:音声|音频|音訊|ボイス|トラック|データ|ファイル|セット|版)?|おまけ(?:音声|ボイス|トラック)?|bonus(?:[ _-]*(?:track|audio|voice))?)[\s】」)\]）0-9０-９._-]*$""")

private fun usable(p: DailyPick) =
    (p.sourceId == null || (p.title.isNotBlank() && p.tags.isNotEmpty())) && !standaloneBonus.matches(p.title)

private fun generic(tag: String) = when (tag) {
    "ASMR", "双耳录音", "バイノーラル", "双声道立体声/人头麦" -> true
    else -> false
}

private typealias Evidence = MutableMap<String, MutableSet<String>>

private fun Evidence.remember(label: String, key: String) {
    if (label.isNotBlank()) getOrPut(label) { mutableSetOf() }.add(key)
}

private fun Evidence.repeated(label: String) = (get(label)?.size ?: 0) >= 2

private fun decay(days: Long) = 0.5.pow(days.coerceAtLeast(0) / 30.0)
private fun tie(key: String, day: Long) = key.toByteArray().fold(day.toInt()) { s, b ->
    (s * 16777619) xor (b.toInt() and 255)
}.toUInt()

internal class DailyProfile {
    val weights = sortedMapOf<String, Double>()
    val recent = sortedMapOf<String, Double>()
    val heard = mutableSetOf<String>()
    val blocked = mutableSetOf<String>()
    val local = linkedMapOf<String, DailyPick>()
    var samples = 0
    private val tagWorks: Evidence = mutableMapOf()
    private val recentWorks: Evidence = mutableMapOf()
    private val voices: Evidence = mutableMapOf()
    private val circles: Evidence = mutableMapOf()
    private val popular = mutableSetOf<String>()
    private val releases = mutableSetOf<String>()

    fun noteChart(order: String, key: String) {
        if (weights.isEmpty()) when (order) {
            "popular" -> popular.add(key)
            "release" -> releases.add(key)
        }
    }

    private fun spotlight(n: Int, p: DailyPick): String? = when {
        n % 3 == 1 && p.key in popular -> "热门榜"
        n % 3 == 2 && p.key in releases -> "新作榜"
        else -> null
    }

    fun learn(item: DailyPick, ms: Long, finished: Boolean, days: Long, estimated: Boolean) {
        if (ms < 30000 && !finished) return
        heard.add(item.key)
        if (ms <= 0) return
        item.voices.forEach { voices.remember(it, item.key) }
        circles.remember(item.circle, item.key)
        if (item.tags.isEmpty()) return
        samples++
        val gain = ln1p(ms.coerceIn(0, 5400000) / 60000.0) * decay(days) *
            (if (finished) 1.2 else 1.0) * (if (item.favorite) 1.5 else 1.0) *
            (if (estimated) 0.25 else 1.0) / item.tags.size
        if (gain <= 0) return
        for (tag in item.tags) {
            val amount = gain * when (tag) { "ASMR", "双耳录音", "バイノーラル" -> 0.15; else -> 1.0 }
            tagWorks.remember(tag, item.key)
            weights[tag] = (weights[tag] ?: 0.0) + amount
            if (days <= 7) {
                recentWorks.remember(tag, item.key)
                recent[tag] = (recent[tag] ?: 0.0) + amount
            }
        }
    }

    fun top(lastWeek: Boolean = false) = (if (lastWeek) recent else weights)
        .entries.sortedByDescending { it.value }.map { it.key }

    private data class Ranked(
        val age: Long, val value: Long, val order: UInt, val topics: List<String>,
        val discover: Boolean, val pick: DailyPick
    )

    private inner class Rotation {
        private val shown = mutableMapOf<String, Int>()
        private val pairs = mutableMapOf<List<String>, Int>()
        private val named = mutableMapOf<String, Int>()
        private val credits = mutableSetOf<String>()

        // Price repeated topics softly so even a one-topic library can fill the list.
        fun cost(r: Ranked, n: Int, personal: Boolean): Long {
            val leading = r.topics.take(2)
            val excess = leading.sumOf { (2 * shown.getOrDefault(it, 0) - n).coerceAtLeast(0) }
            val pair = pairs.getOrDefault(leading, 0)
            return (4 * excess + 3 * pair).coerceAtMost(18) * if (personal) 10000L else 1000L
        }

        fun choose(r: Ranked, feedback: List<DailyFeedback>, n: Int): DailyPick {
            val p = r.pick
            p.tags.forEach { shown[it] = shown.getOrDefault(it, 0) + 1 }
            if (r.topics.size >= 2) {
                val pair = r.topics.take(2)
                pairs[pair] = pairs.getOrDefault(pair, 0) + 1
            }
            fun allowed(kind: String, name: String) = feedback.none { it.kind == kind && it.value == name }
            val matches = r.topics.filter { it in weights && allowed("tag", it) }
                .sortedByDescending { weights.getValue(it) / (1 + named.getOrDefault(it, 0)) }
            val credit = buildList {
                for (voice in p.voices) {
                    if (voices.repeated(voice) && allowed("voice", voice)) add("常听声优 $voice")
                }
                if (circles.repeated(p.circle) && allowed("circle", p.circle)) add("常听社团 ${p.circle}")
            }.firstOrNull { it !in credits }
            val first = matches.firstOrNull()
            val suggestion = r.topics.firstOrNull { allowed("tag", it) }
            if (first != null) named[first] = named.getOrDefault(first, 0) + 1
            val source = spotlight(n, p) ?: "高分作品".takeIf { (p.score ?: 0.0) >= 4.5 }
            val why = when {
                credit != null -> {
                    credits.add(credit)
                    listOfNotNull(credit, first ?: suggestion).joinToString(" · ")
                }
                first != null -> {
                    val prefix = when {
                        recentWorks.repeated(first) -> "最近常听"
                        tagWorks.repeated(first) -> "常听"
                        else -> "听过"
                    }
                    matches.getOrNull(1)?.let { named[it] = named.getOrDefault(it, 0) + 1 }
                    prefix + matches.take(2).joinToString(" · ")
                }
                source != null -> listOfNotNull(source, suggestion).joinToString(" · ")
                suggestion != null -> "试试$suggestion"
                else -> "探索新作品"
            }
            return p.copy(why = why)
        }
    }

    fun rank(pool: List<DailyPick>, feedback: List<DailyFeedback>, seen: Map<String, Long>, today: Long, opt: DailyOptions): List<DailyPick> {
        val excluded = feedback.mapTo(hashSetOf()) { it.item.key }
        val items = pool.filter { it.key !in heard && it.key !in blocked && it.key !in excluded && usable(it) }
            .distinctBy { it.key }.map { it.copy(score = it.score?.takeIf { score -> score > 0 && score <= 5 }) }
        val scores = items.mapNotNull { it.score }.sorted()
        val prior = if (scores.isEmpty()) 4.0 else
            (0.9 * (scores[scores.size / 2] + scores[(scores.size - 1) / 2]) / 2.0).coerceAtMost(4.0)
        val max = weights.values.maxOrNull() ?: 0.0
        val confidence = (samples / 3.0).coerceAtMost(1.0)
        val leaders = top().filterNot(::generic).take(2)
        val ranked = items.map { p ->
            val matches = p.tags.filter { it in weights }.sortedByDescending { weights[it] }
            val factors = listOf(0.6, 0.3, 0.1).take(matches.size)
            val sum = factors.indices.sumOf { weights.getValue(matches[it]) * factors[it] }
            val affinity = if (max > 0 && matches.isNotEmpty()) 100 * sum / factors.sum() / max else 0.0
            val age = seen[p.key]?.let { (today - it).coerceIn(0,30) } ?: 30L
            val penalty = feedback.sumOf { it.penalty(p, today) }.coerceAtMost(40.0)
            val score = affinity * 0.65 * confidence + (p.score ?: prior) * 5 + age / 3.0 - penalty
            val topics = matches.filterNot(::generic).take(3)
                .ifEmpty { p.tags.filterNot(::generic).take(3) }.ifEmpty { p.tags.take(1) }
            val discover = leaders.isNotEmpty() && topics.isNotEmpty() && !generic(topics.first()) &&
                leaders.none { it in p.tags }
            Ranked(age.coerceAtMost(7), (score * 10000).roundToLong(), tie(p.key, today), topics, discover, p)
        }.toMutableList()
        val out = mutableListOf<DailyPick>()
        val rotation = Rotation()
        val slots = (opt.count * opt.explore + 3) / 6
        while (ranked.isNotEmpty() && out.size < opt.count * 3) {
            val n = out.size
            val exploreSlot = n < opt.count && (n + 1) * slots / opt.count > n * slots / opt.count
            val best = ranked.indices.minWith(compareByDescending<Int> { ranked[it].age }.thenBy { i ->
                val p = ranked[i].pick
                (p.circle.isNotEmpty() && out.count { it.circle == p.circle } >= 2) ||
                    p.voices.any { v -> out.count { v in it.voices } >= 3 }
            }.thenBy { exploreSlot && !ranked[it].discover }
                .thenBy { ranked[it].pick.tags.isNotEmpty() && out.lastOrNull()?.tags == ranked[it].pick.tags }
                .thenBy { i ->
                    val r = ranked[i]
                    val boost = if (r.pick.score != null && spotlight(n, r.pick) != null) 20000L else 0L
                    rotation.cost(r, n, max > 0) - r.value - boost
                }
                .thenBy { ranked[it].order }.thenBy { ranked[it].pick.key })
            out += rotation.choose(ranked.removeAt(best), feedback, n)
        }
        return out
    }
}
