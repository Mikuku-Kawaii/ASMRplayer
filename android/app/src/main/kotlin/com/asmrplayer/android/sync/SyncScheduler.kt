package com.asmrplayer.android.sync

import android.content.Context
import androidx.work.*
import com.asmrplayer.android.data.AndroidBackend
import com.asmrplayer.android.data.LocalChange
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AutoSyncPolicy(
    val foreground: Boolean = false,
    val periodic: Boolean = false,
    val intervalMinutes: Int = 30,
)

object SyncScheduler {
    private const val PERIODIC = "device-sync-periodic"
    private const val FOREGROUND = "device-sync-foreground"
    private const val CHANGE = "device-sync-change"
    private const val EDIT_WINDOW_MS = 600L
    private const val POSITION_INTERVAL_MS = 120_000L
    private val queued = mutableMapOf<Storage, LocalChange>()

    private fun saved(c: Context): Storage? {
        val value =
            c.getSharedPreferences("sync-selection", Context.MODE_PRIVATE)
                .getString("provider", null)
        return Storage.entries.find { it.name == value }
    }

    fun selected(c: Context): Storage = saved(c) ?: Storage.GITHUB

    fun confirm(c: Context, id: Storage) {
        if (saved(c) == null)
            check(
                c.getSharedPreferences("sync-selection", Context.MODE_PRIVATE)
                    .edit()
                    .putString("provider", id.name)
                    .commit()
            )
    }

    @Synchronized
    fun select(c: Context, id: Storage) {
        val old = saved(c)
        check(
            c.getSharedPreferences("sync-selection", Context.MODE_PRIVATE)
                .edit()
                .putString("provider", id.name)
                .commit()
        )
        if (old != null && old != id) discard(c, old)
        WorkManager.getInstance(c).cancelUniqueWork(FOREGROUND)
        configure(c)
    }

    private fun prefs(c: Context, id: Storage) =
        c.getSharedPreferences("device-sync-auto-${id.name}", Context.MODE_PRIVATE)

    fun policy(c: Context, id: Storage = selected(c)): AutoSyncPolicy {
        val p = prefs(c, id)
        return AutoSyncPolicy(
            p.getBoolean("foreground", false),
            p.getBoolean("periodic", false),
            p.getInt("interval", 30),
        )
    }

    fun error(c: Context, id: Storage) = prefs(c, id).getString("error", "") ?: ""

    @Synchronized
    fun save(c: Context, p: AutoSyncPolicy, id: Storage) {
        require(p.intervalMinutes in listOf(15, 30, 60, 180, 360))
        check(
            prefs(c, id)
                .edit()
                .putBoolean("foreground", p.foreground)
                .putBoolean("periodic", p.periodic)
                .putInt("interval", p.intervalMinutes)
                .commit()
        )
        if (!p.periodic) discard(c, id)
        configure(c)
        if (!p.foreground) WorkManager.getInstance(c).cancelUniqueWork(FOREGROUND)
    }

    fun onLogin(c: Context, id: Storage) {
        if (!prefs(c, id).contains("periodic")) save(c, policy(c, id).copy(periodic = true), id)
    }

    fun configure(c: Context) {
        val id = selected(c)
        val p = policy(c, id)
        val wm = WorkManager.getInstance(c)
        if (saved(c) != null && p.periodic)
            wm.enqueueUniquePeriodicWork(
                PERIODIC,
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<AutoSyncWorker>(
                        p.intervalMinutes.toLong(),
                        TimeUnit.MINUTES,
                    )
                    .setInitialDelay(p.intervalMinutes.toLong(), TimeUnit.MINUTES)
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                    )
                    .setInputData(workDataOf("periodic" to true, "provider" to id.name))
                    .build(),
            )
        else wm.cancelUniqueWork(PERIODIC)
    }

    fun foreground(c: Context) {
        val id = selected(c)
        if (
            saved(c) == null ||
                !policy(c, id).foreground ||
                System.currentTimeMillis() - prefs(c, id).getLong("attempt", 0) < 60_000
        )
            return
        WorkManager.getInstance(c)
            .enqueueUniqueWork(
                FOREGROUND,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<AutoSyncWorker>()
                    .setInputData(workDataOf("provider" to id.name))
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                    )
                    .build(),
            )
    }

    // Keep the first deadline, even with frequent playback checkpoints.
    // An edit may overtake a pending position, never the other way around.
    @Synchronized
    internal fun changed(c: Context, change: LocalChange) {
        val id = saved(c) ?: return
        if (queued[id] == LocalChange.EDIT || queued[id] == change || !policy(c, id).periodic) return
        val batch = prefs(c, id).getLong("batch", 1L)
        val delay = if (change == LocalChange.EDIT) EDIT_WINDOW_MS else POSITION_INTERVAL_MS
        try {
            val request = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf("provider" to id.name, "batch" to batch))
                .addTag("$CHANGE-$id")
                .build()
            WorkManager.getInstance(c).enqueueUniqueWork(
                "$CHANGE-$id-$batch-$change", ExistingWorkPolicy.KEEP, request
            )
            queued[id] = change
        } catch (_: Exception) {
            // A scheduling failure must not turn a committed edit into a UI error.
            result(c, false, id)
        }
    }

    // Advance before taking the snapshot. Changes during an upload therefore
    // have a different work name and cannot be dropped by KEEP.
    @Synchronized
    internal fun attempted(c: Context, id: Storage): Long {
        queued.remove(id)
        val p = prefs(c, id)
        val batch = p.getLong("batch", 1L)
        p.edit().putLong("batch", batch + 1).putLong("attempt", System.currentTimeMillis()).apply()
        return batch
    }

    @Synchronized
    internal fun discard(c: Context, id: Storage) {
        queued.remove(id)
        val p = prefs(c, id)
        val batch = p.getLong("batch", 1L)
        p.edit().putLong("batch", batch + 1).putLong("covered", batch).apply()
        WorkManager.getInstance(c).cancelAllWorkByTag("$CHANGE-$id")
    }

    internal fun shouldRun(c: Context, id: Storage, batch: Long, periodic: Boolean): Boolean {
        if (saved(c) != id) return false
        val policy = policy(c, id)
        val p = prefs(c, id)
        if (batch > 0) return policy.periodic && batch > p.getLong("covered", 0L)
        if (!(if (periodic) policy.periodic else policy.foreground)) return false
        return System.currentTimeMillis() - p.getLong("success", 0L) !in 0L until 60_000L
    }

    internal fun result(c: Context, success: Boolean, id: Storage, batch: Long = 0L) {
        prefs(c, id)
            .edit()
            .apply {
                if (success) putLong("covered", batch).putLong("success", System.currentTimeMillis())
            }
            .putString("error", if (success) "" else "自动同步未完成，将在下次触发时重试；可手动同步查看原因")
            .apply()
    }
}

class AutoSyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val id =
                Storage.entries.find { it.name == inputData.getString("provider") }
                    ?: return@withContext Result.success()
            val batch = inputData.getLong("batch", 0L)
            val periodic = inputData.getBoolean("periodic", false)
            if (!SyncScheduler.shouldRun(applicationContext, id, batch, periodic)) return@withContext Result.success()
            try {
                val repo = AndroidBackend.get(applicationContext).sync
                repo.syncAutomatically(id, batch, periodic)
                Result.success()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                SyncScheduler.result(applicationContext, false, id)
                if (runAttemptCount < 2) Result.retry() else Result.failure()
            }
        }
}
