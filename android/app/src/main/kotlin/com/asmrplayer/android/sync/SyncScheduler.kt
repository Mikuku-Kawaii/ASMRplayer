package com.asmrplayer.android.sync

import android.content.Context
import androidx.work.*
import com.asmrplayer.android.data.AndroidBackend
import com.asmrplayer.android.data.LocalChange
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AutoSyncPolicy(
    val foreground: Boolean = false,
    val periodic: Boolean = false,
    val intervalMinutes: Int = 30,
    val positionIntervalMinutes: Int = 5,
    val peerIntervalSeconds: Int = 30,
) {
    companion object {
        val idleMinutes = listOf(15, 30, 60, 180, 360)
        val playbackMinutes = listOf(1, 2, 5, 10, 15, 30)
        val checkSeconds = listOf(8, 15, 30, 60, 120, 300)
    }

    fun positionDelay(elapsedMs: Long): Long =
        (TimeUnit.MINUTES.toMillis(positionIntervalMinutes.toLong()) - elapsedMs.coerceAtLeast(0)).coerceAtLeast(0)

    fun peerDelay(failures: Int): Long {
        val base = TimeUnit.SECONDS.toMillis(peerIntervalSeconds.toLong())
        return (base shl failures.coerceIn(0,4)).coerceAtMost(maxOf(60_000L,base * 2))
    }
}

object SyncScheduler {
    private const val PERIODIC = "device-sync-periodic"
    private const val FOREGROUND = "device-sync-foreground"
    private const val CHANGE = "device-sync-change"
    private const val EDIT_WINDOW_MS = 600L
    private val queued = mutableMapOf<Storage, LocalChange>()
    private val immediate = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var visible = false
    private var receiver: Job? = null
    private var receiverInterval: Int? = null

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
            p.getInt("interval", 30).takeIf { it in AutoSyncPolicy.idleMinutes } ?: 30,
            p.getInt("positionIntervalMinutes", 5).takeIf { it in AutoSyncPolicy.playbackMinutes } ?: 5,
            p.getInt("peerIntervalSeconds", 30).takeIf { it in AutoSyncPolicy.checkSeconds } ?: 30,
        )
    }

    fun error(c: Context, id: Storage) = prefs(c, id).getString("error", "") ?: ""

    @Synchronized
    fun save(c: Context, p: AutoSyncPolicy, id: Storage) {
        require(p.intervalMinutes in AutoSyncPolicy.idleMinutes)
        require(p.positionIntervalMinutes in AutoSyncPolicy.playbackMinutes)
        require(p.peerIntervalSeconds in AutoSyncPolicy.checkSeconds)
        val previous = policy(c,id)
        val store = prefs(c,id)
        check(
            store
                .edit()
                .putBoolean("foreground", p.foreground)
                .putBoolean("periodic", p.periodic)
                .putInt("interval", p.intervalMinutes)
                .putInt("positionIntervalMinutes", p.positionIntervalMinutes)
                .putInt("peerIntervalSeconds", p.peerIntervalSeconds)
                .commit()
        )
        if (!p.periodic) discard(c, id)
        val first = store.getLong("positionSince", 0L)
        if (p.periodic && saved(c) == id && first > 0 && queued[id] != LocalChange.EDIT &&
            p.positionIntervalMinutes != previous.positionIntervalMinutes) {
            // Keep the original checkpoint as the anchor, even across process restarts.
            enqueueChange(c,id,LocalChange.POSITION,p,first,replace=true)
        }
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
        refreshReceiver(c)
    }

    @Synchronized
    private fun refreshReceiver(c: Context, resumed: Boolean = false) {
        val p = if (visible && saved(c) == Storage.SUPABASE)
            policy(c, Storage.SUPABASE).takeIf { it.periodic } else null
        if (receiver?.isActive == true && receiverInterval == p?.peerIntervalSeconds) return
        receiver?.cancel()
        receiver = null
        receiverInterval = p?.peerIntervalSeconds
        if (p == null) return
        val app = c.applicationContext
        receiver = immediate.launch {
            var failures = 0
            if (resumed) delay(3_000L) else delay(p.peerDelay(0))
            while (isActive) {
                try {
                    if (saved(app) == Storage.SUPABASE && policy(app, Storage.SUPABASE).periodic &&
                        app.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork != null) {
                        AndroidBackend.get(app).sync.receiveSupabase()
                    }
                    failures = 0
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { failures = (failures + 1).coerceAtMost(4) }
                delay(p.peerDelay(failures))
            }
        }
    }

    fun foreground(c: Context) {
        visible = true
        refreshReceiver(c, resumed=true)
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

    @Synchronized
    fun background() {
        visible = false
        receiver?.cancel()
        receiver = null
        receiverInterval = null
    }

    // WorkManager is durable but its start time depends on the OS. Race it
    // with one in-process attempt while the app is open. Both use the same
    // batch ID and recheck coverage under the repository's run gate.
    private fun sendEdit(app: Context, id: Storage, batch: Long) {
        immediate.launch {
            delay(EDIT_WINDOW_MS)
            if (!visible || !shouldRun(app, id, batch, false)) return@launch
            try {
                val network = app.getSystemService(android.net.ConnectivityManager::class.java)
                if (network?.activeNetwork == null) return@launch
                AndroidBackend.get(app).sync.syncAutomatically(id, batch, false)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { /* The durable worker owns retries. */ }
        }
    }

    // Keep the first deadline, even with frequent playback checkpoints.
    // An edit may overtake a pending position, never the other way around.
    @Synchronized
    internal fun changed(c: Context, change: LocalChange) {
        val id = saved(c) ?: return
        if (queued[id] == LocalChange.EDIT || queued[id] == change) return
        val p = policy(c,id)
        if (!p.periodic) return
        val first = prefs(c,id).getLong("positionSince", 0L)
        enqueueChange(c,id,change,p,first,replace=false)
    }

    private fun enqueueChange(c: Context, id: Storage, change: LocalChange, p: AutoSyncPolicy, first: Long, replace: Boolean) {
        val batch = prefs(c, id).getLong("batch", 1L)
        val now = System.currentTimeMillis()
        val delay = if (change == LocalChange.EDIT) EDIT_WINDOW_MS
            else p.positionDelay(if (first == 0L) 0L else now - first)
        try {
            val request = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf("provider" to id.name, "batch" to batch))
                .addTag("$CHANGE-$id")
                .build()
            WorkManager.getInstance(c).enqueueUniqueWork(
                "$CHANGE-$id-$batch-$change", if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request
            )
            if (change == LocalChange.POSITION && first == 0L) {
                prefs(c,id).edit().putLong("positionSince", now).apply()
            }
            queued[id] = change
            if (change == LocalChange.EDIT && visible) sendEdit(c.applicationContext, id, batch)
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
        p.edit().remove("positionSince").putLong("batch", batch + 1).putLong("attempt", System.currentTimeMillis()).apply()
        return batch
    }

    @Synchronized
    internal fun discard(c: Context, id: Storage) {
        queued.remove(id)
        val p = prefs(c, id)
        val batch = p.getLong("batch", 1L)
        p.edit().remove("positionSince").putLong("batch", batch + 1).putLong("covered", batch).apply()
        WorkManager.getInstance(c).cancelAllWorkByTag("$CHANGE-$id")
    }

    internal fun shouldRun(c: Context, id: Storage, batch: Long, periodic: Boolean): Boolean {
        if (saved(c) != id) return false
        val policy = policy(c, id)
        val p = prefs(c, id)
        if (batch > 0) return policy.periodic && batch > p.getLong("covered", 0L)
        if (!(if (periodic) policy.periodic else policy.foreground)) return false
        val now = System.currentTimeMillis()
        val first = p.getLong("positionSince", 0L)
        // Idle work should not preempt the user's longer playback interval.
        if (periodic && first > 0L && now - first in 0L until policy.positionDelay(0)) return false
        return now - p.getLong("success", 0L) !in 0L until 60_000L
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
