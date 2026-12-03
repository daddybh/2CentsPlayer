package com.twocents.player.data

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class PlaybackHistoryDatabaseTest {
    @Test
    fun storeMigratesPreferencesAndReadsOrdinaryPlayback() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.deleteDatabase("playback_history.db")
        val now = System.currentTimeMillis()
        val preferences = context.getSharedPreferences("two_cents_player", Context.MODE_PRIVATE)
        preferences.edit().clear().putString("radio_track_exposures_v1",
            """[{"trackId":"old","artistKey":"artist","timestampMs":$now}]""").commit()
        val store = RadioHistoryStore.fromContext(context)
        assertEquals(listOf("old"), store.loadSnapshot().recentTrackIds)
        store.recordTasteExposure(RadioExposureEvent("ordinary", "artist", now + 1))
        assertEquals(setOf("old", "ordinary"), store.loadSnapshot(now + 2).recentTrackIds.toSet())
        assertEquals(2, RadioHistoryStore.fromContext(context).loadSnapshot(now + 2).recentTrackIds.size)
    }

    @Test
    fun migrationIsIdempotentAndRepeatedPlaysSurviveReopen() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.deleteDatabase("playback_history.db")
        val now = 1_800_000_000_000L
        val event = RadioExposureEvent("same", "artist", now - 1000)
        PlaybackHistoryDatabase(context).use { db ->
            db.migrateLegacy(listOf(event))
            db.migrateLegacy(listOf(event))
            db.record(event.copy(timestampMs = now), "ordinary", now)
        }
        PlaybackHistoryDatabase(context).use { db ->
            db.migrateLegacy(listOf(event))
            assertEquals(listOf(now - 1000, now), db.recent(now).map { it.timestampMs })
            repeat(250) { db.record(event.copy(trackId = "track$it", timestampMs = now), "radio", now) }
            assertEquals(252, db.recent(now).size)
            db.record(event.copy(timestampMs = now + PlaybackHistoryDatabase.RETENTION_MS + 1),
                "radio", now + PlaybackHistoryDatabase.RETENTION_MS + 1)
            assertEquals(1, db.recent(now + PlaybackHistoryDatabase.RETENTION_MS + 1).size)
        }
    }
}
