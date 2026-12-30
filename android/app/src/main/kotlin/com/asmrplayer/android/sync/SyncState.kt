package com.asmrplayer.android.sync

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import java.util.UUID

@Entity(tableName = "device_sync_state")
data class SyncState(@PrimaryKey val id: Int = 1, val json: String)

private fun storedJournal(db: SupportSQLiteDatabase): JSONObject? {
    // The journal can exceed CursorWindow's row limit. A scalar statement returns
    // the TEXT directly, including for existing installations with large playlists.
    val json = db.compileStatement("SELECT (SELECT json FROM device_sync_state WHERE id=1)")
        .use { it.simpleQueryForString() }
    return json?.let { JSONObject(it) }
}

// A reset must only target the ID that was persisted before an upload. A new
// installation has no file to delete, even if a status page has opened.
internal fun savedSyncDevice(db: SupportSQLiteDatabase): String? =
    storedJournal(db)?.getString("device")?.also { require(snapshot.matches(filename(it))) }

internal fun readSyncJournal(db: SupportSQLiteDatabase): JSONObject {
    val stored = storedJournal(db) ?: return JSONObject()
        .put("device", UUID.randomUUID().toString())
        .put("doc", SyncProtocol.empty())
        .put("baseline", JSONObject())
        .put("cache", JSONObject())
    return stored.also { SyncProtocol.expand(it.getJSONObject("doc")) }
}

internal fun writeSyncJournal(db: SupportSQLiteDatabase, journal: JSONObject) {
    // Only the serialized representation needs split library/playlist records.
    // Keep the in-memory document expanded for the caller and the status summary.
    val stored = JSONObject()
    for (key in journal.keys()) {
        stored.put(key, if (key == "doc") SyncProtocol.wire(journal.getJSONObject(key)) else journal.get(key))
    }
    db.execSQL("INSERT OR REPLACE INTO device_sync_state(id,json) VALUES(1,?)", arrayOf(stored.toString()))
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `device_sync_state` (`id` INTEGER NOT NULL, `json` TEXT NOT NULL, PRIMARY KEY(`id`))")
    }
}
