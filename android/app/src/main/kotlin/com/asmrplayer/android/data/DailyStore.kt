package com.asmrplayer.android.data

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "daily_listening", primaryKeys = ["versionId", "day", "estimated"])
internal data class DailyListen(val versionId: String, val day: Long, val estimated: Boolean,
    val elapsedMs: Long, val finished: Boolean)

@Entity(tableName = "daily_documents")
internal data class DailyDocument(@PrimaryKey val name: String, val value: String)

internal data class DailyHistory(val workId: String, val day: Long, val estimated: Boolean, val ms: Long, val finished: Boolean)
internal data class RemoteHistory(val workId:String, val value:String)
internal data class InitialPosition(val versionId: String, val trackId: String, val positionMs: Long, val durationMs: Long,
    val completed: Boolean, val updatedMs: Long) {
    fun estimate() = when {
        durationMs <= 0 -> 0L
        completed -> durationMs
        else -> positionMs.coerceIn(0, durationMs)
    }
}

@Dao
internal interface DailyDao {
    @Query("SELECT coalesce((SELECT value FROM daily_documents WHERE name=:key),'')")
    fun revision(key: String): Flow<String>
    @Query("""SELECT t.workId,d.value FROM daily_documents d
        JOIN track_versions v ON v.id=substr(d.name,12) JOIN tracks t ON t.id=v.trackId
        WHERE d.name GLOB 'remoteTime:*'""")
    suspend fun remoteHistory(): List<RemoteHistory>
    @Query("SELECT value FROM daily_documents WHERE name=:key")
    suspend fun read(key: String): String?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun write(row: DailyDocument)
    @Query("DELETE FROM daily_documents") suspend fun clearDocuments()
    @Query("DELETE FROM daily_documents WHERE name='offline'") suspend fun clearOffline()
    @Query("DELETE FROM daily_listening") suspend fun clearListening()
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(row: DailyListen)
    @Query("""UPDATE daily_listening SET elapsedMs=elapsedMs+:ms, finished=max(finished,:done)
        WHERE versionId=:id AND day=:day AND estimated=0""")
    suspend fun add(id: String, day: Long, ms: Long, done: Boolean)
    @Query("""SELECT t.workId,d.day,d.estimated,sum(d.elapsedMs) AS ms,max(d.finished) AS finished FROM daily_listening d
        JOIN track_versions v ON d.versionId=v.id JOIN tracks t ON t.id=v.trackId
        GROUP BY t.workId,d.day,d.estimated ORDER BY t.workId,d.day,d.estimated""")
    suspend fun history(): List<DailyHistory>
    @Query("""SELECT p.versionId,v.trackId,p.positionMs,coalesce(nullif(v.durationMs,0),p.durationMs) AS durationMs,
        p.completed,p.updatedMs FROM playback_positions p JOIN track_versions v ON v.id=p.versionId
        WHERE p.positionMs>0 OR p.completed""")
    suspend fun initial(): List<InitialPosition>
    @Query("""SELECT DISTINCT t.workId FROM playback_positions p JOIN track_versions v ON p.versionId=v.id
        JOIN tracks t ON t.id=v.trackId WHERE p.completed OR p.positionMs>=30000""")
    suspend fun heard(): List<String>
    @Query("""SELECT DISTINCT versionId FROM media_sources WHERE available=1 AND kind IN ('local_imported','local_downloaded')""")
    suspend fun offlineVersions(): List<String>
}

val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE catalog_metadata ADD COLUMN score REAL")
        db.execSQL("""CREATE TABLE daily_listening (versionId TEXT NOT NULL, day INTEGER NOT NULL,
            estimated INTEGER NOT NULL, elapsedMs INTEGER NOT NULL, finished INTEGER NOT NULL, PRIMARY KEY(versionId,day,estimated))""")
        db.execSQL("CREATE TABLE daily_documents (name TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)")
    }
}
