package com.twocents.player.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Append-only playback events, retained for 30 days. Preferences remain for taste/settings. */
class PlaybackHistoryDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "playback_history.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE plays (id INTEGER PRIMARY KEY AUTOINCREMENT, track_id TEXT NOT NULL, artist_key TEXT NOT NULL, played_at INTEGER NOT NULL, stable_key TEXT NOT NULL, title TEXT NOT NULL, artist TEXT NOT NULL, source TEXT NOT NULL)")
        db.execSQL("CREATE INDEX plays_time ON plays(played_at)")
        db.execSQL("CREATE INDEX plays_track_time ON plays(track_id, played_at)")
        db.execSQL("CREATE TABLE migrations (name TEXT PRIMARY KEY)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun migrateLegacy(events: List<RadioExposureEvent>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val migrated = db.rawQuery("SELECT 1 FROM migrations WHERE name = 'preferences_v1'", null).use { it.moveToFirst() }
            if (!migrated) {
                events.forEach { insert(db, it, "radio") }
                db.execSQL("INSERT INTO migrations(name) VALUES ('preferences_v1')")
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized
    fun record(event: RadioExposureEvent, source: String, now: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            insert(db, event, source)
            db.delete("plays", "played_at < ?", arrayOf((now - RETENTION_MS).toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun recent(now: Long): List<RadioExposureEvent> = readableDatabase.rawQuery(
        "SELECT track_id, artist_key, played_at, stable_key, title, artist FROM plays WHERE played_at BETWEEN ? AND ? ORDER BY played_at, id",
        arrayOf((now - RETENTION_MS).toString(), now.toString()),
    ).use { cursor -> buildList {
        while (cursor.moveToNext()) add(RadioExposureEvent(cursor.getString(0), cursor.getString(1),
            cursor.getLong(2), cursor.getString(3), cursor.getString(4), cursor.getString(5)))
    } }

    private fun insert(db: SQLiteDatabase, event: RadioExposureEvent, source: String) {
        db.insertOrThrow("plays", null, ContentValues().apply {
            put("track_id", event.trackId); put("artist_key", event.artistKey)
            put("played_at", event.timestampMs); put("stable_key", event.stableTrackKey)
            put("title", event.title); put("artist", event.artist); put("source", source)
        })
    }
    companion object { const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000 }
}
