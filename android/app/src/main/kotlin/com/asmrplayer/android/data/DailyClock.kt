package com.asmrplayer.android.data

import android.os.SystemClock
import java.time.LocalDateTime

/** Called on the player looper. Never infer elapsed listening from media position. */
internal class DailyClock(private val repository: DailyRepository) {
    private var version: String? = null
    private var last: Long? = null
    private var epoch = -1L
    private var date = 0L
    private var pending = 0L

    private fun flush(finished: Boolean = false) {
        val id = version
        if (id != null && (pending > 0 || finished)) repository.record(id,date,pending,finished,epoch)
        pending = 0
    }

    fun tick(id: String?, playing: Boolean, completed: String? = null) {
        if (!repository.options.value.enabled) return
        val currentEpoch = repository.clockEpoch.get()
        if (currentEpoch != epoch) {
            epoch = currentEpoch
            pending = 0
            last = null
            version = null
        }
        val now = SystemClock.elapsedRealtime()
        val wall = LocalDateTime.now()
        val day = recommendationDay(wall)
        val elapsed = last?.let { (now - it).takeIf { n -> n in 0..6000 } } ?: 0L
        if (date != day) {
            val sinceBoundary = (wall.toLocalTime().toNanoOfDay() / 1000000 - 21600000).coerceIn(0, elapsed)
            pending += elapsed - sinceBoundary
            flush()
            date = day
            pending += sinceBoundary
        } else pending += elapsed
        if (id != version || completed != null || !playing || pending >= 5000)
            flush(completed != null && completed == version)
        if (completed != null && completed != version) repository.record(completed,date,0,true,epoch)
        version = id
        last = now.takeIf { playing && id != null }
    }
}
