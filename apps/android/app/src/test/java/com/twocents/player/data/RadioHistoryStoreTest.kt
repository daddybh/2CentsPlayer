package com.twocents.player.data

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioHistoryStoreTest {
    @Test fun legacyFeedbackBackfillsOnceWithoutInventingDuration() {
        val now = 1_800_000_000_000L
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("radio_feedback_events_v1", JSONArray().put(JSONObject()
            .put("trackId", "song").put("artistKey", "singer").put("type", "MILD_NEGATIVE")
            .put("timestampMs", now - 86_400_000).put("title", "Song").put("artist", "Singer")).toString()).apply()
        val store = RadioHistoryStore(prefs) { now }
        val first = store.loadSnapshot().tasteProfile.memory!!
        val second = store.loadSnapshot().tasteProfile.memory!!
        assertEquals(1, (first.today + first.summaries).sumOf { it.count })
        assertEquals(first.json(), second.json())
        assertEquals(null, second.summaries.single().observedPlayedMs)
    }

    @Test fun ordinarySignalsAndSearchPersistForRecommendation() {
        val prefs = FakeSharedPreferences()
        val store = RadioHistoryStore(prefs) { 1_800_000_000_000L }
        store.recordTasteFeedback(RadioFeedbackEvent("song", "singer", RadioFeedbackType.MILD_NEGATIVE, 1_800_000_000_000L, "Song", "Singer"))
        store.recordSearch("My query")
        val snapshot = RadioHistoryStore(prefs) { 1_800_000_000_000L }.loadSnapshot()
        assertTrue(snapshot.events.isEmpty())
        assertTrue(snapshot.tasteProfile.memoryPrompt.contains("MILD_NEGATIVE"))
        assertTrue(snapshot.tasteProfile.memoryPrompt.contains("My query"))
        assertTrue(snapshot.tasteProfile.memoryPrompt.contains("timestampMs=1800000000000"))
    }

    // Characterization tests: document the current repeat-play defects, not desired policy.
    @Test
    fun recentHistoryDoesNotHardExcludeAnyPlayedSong() {
        var now = 1_800_000_000_000L
        val store = RadioHistoryStore(FakeSharedPreferences()) { now }
        for (i in 0..15) {
            store.recordExposure(RadioExposureEvent("t$i", "artist$i", now,
                "song$i::artist$i", "Song $i", "Artist$i"))
            now += 60_000L
        }
        // Reload from persistence and begin a new session, all plays within 16 minutes.
        val request = RadioRecommendationPlanner().buildRequest(emptyList(),
            store.loadSnapshot(), RadioSessionState(sessionId = 2L))
        val candidates = listOf(0, 15).map { i -> RadioResolvedCandidate(
            recommendation = AiRecommendedTrack(
                track = Track(id = "t$i", title = "Song $i", artist = "Artist$i",
                    audioUrl = "https://example.com/$i.mp3"), reason = "audit"),
            bucket = RadioCandidateBucket.SAFE)
        }
        assertEquals(listOf("t0", "t15"), RadioCandidateScorer().score(candidates, request)
            .map { it.recommendation.track.id })
    }

    @Test
    fun repeatAudit_secondExposureOverwritesFirstTimestamp() {
        var now = 1_800_000_000_000L
        val preferences = FakeSharedPreferences()
        val store = RadioHistoryStore(preferences) { now }
        store.recordExposure(RadioExposureEvent("same", "artist", now))
        now += 60_000L
        store.recordExposure(RadioExposureEvent("same", "artist", now))
        val persisted = JSONArray(preferences.getString("radio_track_exposures_v1", "[]"))
        assertEquals(1, persisted.length())
        assertEquals(now, persisted.getJSONObject(0).getLong("timestampMs"))
    }

    @Test
    fun ordinarySkipsOnlyAffectArtistAfterDifferentSongs() {
        val now = 1_000_000_000_000L
        val store = RadioHistoryStore(FakeSharedPreferences(mutableMapOf())) { now }
        fun skip(id: String) = store.recordTasteFeedback(RadioFeedbackEvent(
            id, "artist", RadioFeedbackType.MILD_NEGATIVE, now, id, "artist"))
        skip("one")
        skip("one")
        assertTrue(store.loadSnapshot().tasteProfile.artists.none { it.negativeScore > 0 })
        skip("two")
        assertTrue(store.loadSnapshot().tasteProfile.artists.none { it.negativeScore > 0 })
        skip("three")
        assertEquals(1, store.loadSnapshot().tasteProfile.artists.single().negativeScore)
    }

    @Test
    fun negativeArtistSurvivesPositiveCapacityPressure() {
        val now = 1_000_000_000_000L
        val store = RadioHistoryStore(FakeSharedPreferences(mutableMapOf())) { now }
        store.recordTasteFeedback(RadioFeedbackEvent("bad", "bad", RadioFeedbackType.STRONG_NEGATIVE, now, "bad", "bad"))
        repeat(100) { i -> store.recordTasteFeedback(RadioFeedbackEvent(
            "t$i", "a$i", RadioFeedbackType.STRONG_POSITIVE, now, "t$i", "a$i")) }
        assertTrue(store.loadSnapshot().tasteProfile.artists.any { it.key == "bad" && it.negativeScore > 0 })
        assertTrue(store.loadSnapshot().tasteProfile.tracks.any { it.title == "bad" && !it.positive })
    }

    @Test
    fun loadSnapshot_keepsNewestEventsAndPrunesExpiredOnes() {
        val nowMs = 1_000_000_000_000L
        val eventsJson = JSONArray().apply {
            put(
                JSONObject()
                    .put("trackId", "expired-track")
                    .put("artistKey", "expired-artist")
                    .put("type", RadioFeedbackType.POSITIVE.name)
                    .put("timestampMs", nowMs - RadioHistoryStore.MAX_EVENT_AGE_MS - 1L),
            )
            put(
                JSONObject()
                    .put("trackId", "future-track")
                    .put("artistKey", "future-artist")
                    .put("type", RadioFeedbackType.POSITIVE.name)
                    .put("timestampMs", nowMs + 1L),
            )
            for (index in 0 until (RadioHistoryStore.MAX_EVENTS + 5)) {
                put(
                    JSONObject()
                        .put("trackId", "track-$index")
                        .put("artistKey", "artist-$index")
                        .put("type", RadioFeedbackType.POSITIVE.name)
                        .put("timestampMs", nowMs - 10_000L + index),
                )
            }
        }
        val preferences = FakeSharedPreferences(
            mutableMapOf(KEY_EVENTS to eventsJson.toString()),
        )
        val store = RadioHistoryStore(preferences) { nowMs }

        val snapshot = store.loadSnapshot(nowMs)

        assertEquals(RadioHistoryStore.MAX_EVENTS, snapshot.events.size)
        assertEquals("track-5", snapshot.events.first().trackId)
        assertEquals("track-404", snapshot.events.last().trackId)
        assertFalse(snapshot.events.any { it.trackId == "expired-track" })
        assertFalse(snapshot.events.any { it.trackId == "future-track" })
    }

    @Test
    fun loadSnapshot_splitsPositiveAndNegativeSignals() {
        val nowMs = 1_000_000_000_000L
        val eventsJson = JSONArray().apply {
            put(event("t-1", "a-1", RadioFeedbackType.STRONG_POSITIVE, nowMs - 5_000L))
            put(event("t-2", "a-2", RadioFeedbackType.POSITIVE, nowMs - 4_000L))
            put(event("t-3", "a-3", RadioFeedbackType.REPLAY_POSITIVE, nowMs - 3_000L))
            put(event("t-4", "a-4", RadioFeedbackType.MILD_NEGATIVE, nowMs - 2_000L))
            put(event("t-5", "a-5", RadioFeedbackType.STRONG_NEGATIVE, nowMs - 1_000L))
            put(event("t-2", "a-2", RadioFeedbackType.STRONG_NEGATIVE, nowMs - 500L))
        }
        val preferences = FakeSharedPreferences(
            mutableMapOf(KEY_EVENTS to eventsJson.toString()),
        )
        val store = RadioHistoryStore(preferences) { nowMs }

        val snapshot = store.loadSnapshot(nowMs)

        assertEquals(setOf("t-1", "t-3"), snapshot.positiveTrackIds)
        assertEquals(setOf("t-2", "t-5"), snapshot.negativeTrackIds)
        assertEquals(setOf("a-1", "a-3"), snapshot.positiveArtistKeys)
        assertTrue(snapshot.negativeArtistKeys.isEmpty())
        assertTrue(snapshot.recentTrackIds.contains("t-5"))
        assertTrue(snapshot.recentArtistKeys.contains("a-5"))
    }

    @Test
    fun loadSnapshot_latestPositiveOverridesEarlierNegativeSignal() {
        val nowMs = 1_000_000_000_000L
        val eventsJson = JSONArray().apply {
            put(event("target", "artist", RadioFeedbackType.STRONG_NEGATIVE, nowMs - 2_000L))
            put(event("target", "artist", RadioFeedbackType.STRONG_POSITIVE, nowMs - 1_000L))
        }
        val store = RadioHistoryStore(
            FakeSharedPreferences(mutableMapOf(KEY_EVENTS to eventsJson.toString())),
        ) { nowMs }

        val snapshot = store.loadSnapshot(nowMs)

        assertTrue("target" in snapshot.positiveTrackIds)
        assertFalse("target" in snapshot.negativeTrackIds)
        assertTrue("artist" in snapshot.positiveArtistKeys)
        assertFalse("artist" in snapshot.negativeArtistKeys)
    }

    @Test
    fun loadSnapshot_mildNegativeStopsAffectingRecommendationsAfterSevenDays() {
        val nowMs = 1_000_000_000_000L
        val eventsJson = JSONArray().apply {
            put(
                event(
                    "old-skip",
                    "old-artist",
                    RadioFeedbackType.MILD_NEGATIVE,
                    nowMs - RadioHistoryStore.MILD_NEGATIVE_EFFECTIVE_AGE_MS - 1L,
                ),
            )
            put(
                event(
                    "recent-dislike",
                    "recent-artist",
                    RadioFeedbackType.STRONG_NEGATIVE,
                    nowMs - RadioHistoryStore.MILD_NEGATIVE_EFFECTIVE_AGE_MS - 1L,
                ),
            )
        }
        val store = RadioHistoryStore(
            FakeSharedPreferences(mutableMapOf(KEY_EVENTS to eventsJson.toString())),
        ) { nowMs }

        val snapshot = store.loadSnapshot(nowMs)

        assertFalse("old-skip" in snapshot.negativeTrackIds)
        assertFalse("old-artist" in snapshot.negativeArtistKeys)
        assertFalse(snapshot.events.any { it.trackId == "old-skip" })
        assertTrue("recent-dislike" in snapshot.negativeTrackIds)
        assertFalse("recent-artist" in snapshot.negativeArtistKeys)
    }

    @Test
    fun recordEvent_appendsAndPersistsWithExpiryCleanupAndMaxBound() {
        val nowMs = 1_000_000_000_000L
        val eventsJson = JSONArray().apply {
            put(event("expired-track", "expired-artist", RadioFeedbackType.POSITIVE, nowMs - RadioHistoryStore.MAX_EVENT_AGE_MS - 1L))
            put(event("future-track", "future-artist", RadioFeedbackType.POSITIVE, nowMs + 1L))
            for (index in 0 until RadioHistoryStore.MAX_EVENTS) {
                put(event("track-$index", "artist-$index", RadioFeedbackType.POSITIVE, nowMs - 10_000L + index))
            }
        }
        val preferences = FakeSharedPreferences(
            mutableMapOf(KEY_EVENTS to eventsJson.toString()),
        )
        val store = RadioHistoryStore(preferences) { nowMs }

        store.recordEvent(
            RadioFeedbackEvent(
                trackId = "new-track",
                artistKey = "new-artist",
                type = RadioFeedbackType.REPLAY_POSITIVE,
                timestampMs = nowMs,
            ),
        )

        val persistedRaw = preferences.getString(KEY_EVENTS, null) ?: error("Expected persisted events json")
        val persisted = JSONArray(persistedRaw)
        val persistedIds = buildList(persisted.length()) {
            for (index in 0 until persisted.length()) {
                add(persisted.getJSONObject(index).getString("trackId"))
            }
        }

        assertEquals(RadioHistoryStore.MAX_EVENTS, persisted.length())
        assertEquals("track-1", persistedIds.first())
        assertEquals("new-track", persistedIds.last())
        assertFalse(persistedIds.contains("expired-track"))
        assertFalse(persistedIds.contains("future-track"))

        val snapshot = store.loadSnapshot(nowMs)
        assertEquals(RadioHistoryStore.MAX_EVENTS, snapshot.events.size)
        assertEquals("track-1", snapshot.events.first().trackId)
        assertEquals("new-track", snapshot.events.last().trackId)
    }

    @Test
    fun removeLatestNegativeEvent_keepsEarlierAndUnrelatedFeedback() {
        val nowMs = 1_000_000_000_000L
        val preferences = FakeSharedPreferences()
        val store = RadioHistoryStore(preferences) { nowMs }
        store.recordEvent(
            RadioFeedbackEvent(
                trackId = "target",
                artistKey = "artist-target",
                type = RadioFeedbackType.POSITIVE,
                timestampMs = nowMs - 3L,
            ),
        )
        store.recordEvent(
            RadioFeedbackEvent(
                trackId = "target",
                artistKey = "artist-target",
                type = RadioFeedbackType.STRONG_NEGATIVE,
                timestampMs = nowMs - 2L,
            ),
        )
        store.recordEvent(
            RadioFeedbackEvent(
                trackId = "other",
                artistKey = "artist-other",
                type = RadioFeedbackType.MILD_NEGATIVE,
                timestampMs = nowMs - 1L,
            ),
        )

        val removed = store.removeLatestNegativeEvent("target")
        val snapshot = store.loadSnapshot(nowMs)

        assertTrue(removed)
        assertEquals(
            listOf(RadioFeedbackType.POSITIVE),
            snapshot.events.filter { it.trackId == "target" }.map { it.type },
        )
        assertTrue("target" in snapshot.positiveTrackIds)
        assertFalse("target" in snapshot.negativeTrackIds)
        assertFalse("other" in snapshot.negativeTrackIds)
    }

    @Test
    fun recordSeedExposure_rotatesAndBoundsSeedsAcrossSessions() {
        val store = RadioHistoryStore(FakeSharedPreferences())

        store.recordSeedExposure((1..6).map { "seed-$it" })
        store.recordSeedExposure((7..10).map { "seed-$it" })
        store.recordSeedExposure(listOf("seed-5", "seed-11"))

        assertEquals(
            listOf(
                "seed-3",
                "seed-4",
                "seed-6",
                "seed-7",
                "seed-8",
                "seed-9",
                "seed-10",
                "seed-5",
                "seed-11",
            ),
            store.loadRecentSeedIds(),
        )
    }

    @Test
    fun recordExposure_addsCooldownWithoutTurningPlaybackIntoPreferenceFeedback() {
        var nowMs = 1_000_000_000_000L
        val store = RadioHistoryStore(FakeSharedPreferences()) { nowMs }

        store.recordExposure(
            RadioExposureEvent(
                trackId = "heard-track",
                artistKey = "heard-artist",
                timestampMs = nowMs,
                stableTrackKey = "heardtrack::heardartist",
            ),
        )

        val snapshot = store.loadSnapshot(nowMs)
        assertEquals(listOf("heard-track"), snapshot.recentTrackIds)
        assertEquals(listOf("heardtrack::heardartist"), snapshot.recentTrackKeys)
        assertEquals(listOf("heard-artist"), snapshot.recentArtistKeys)
        assertTrue(snapshot.positiveTrackIds.isEmpty())
        assertTrue(snapshot.negativeTrackIds.isEmpty())

        nowMs += RadioHistoryStore.MAX_EXPOSURE_AGE_MS + 1L
        assertTrue(store.loadSnapshot(nowMs).recentTrackIds.isEmpty())
    }

    @Test
    fun artistFeedback_requiresDifferentSongsAndAllowsPositiveRecovery() {
        val now = 1_000_000_000_000L
        val store = RadioHistoryStore(FakeSharedPreferences()) { now }
        fun record(id: String, type: RadioFeedbackType) {
            store.recordEvent(RadioFeedbackEvent(id, "artist", type, now))
        }
        record("a", RadioFeedbackType.STRONG_POSITIVE)
        record("b", RadioFeedbackType.STRONG_NEGATIVE)
        record("b", RadioFeedbackType.STRONG_NEGATIVE)
        assertTrue("artist" in store.loadSnapshot().positiveArtistKeys)
        assertTrue(store.loadSnapshot().negativeArtistKeys.isEmpty())

        record("c", RadioFeedbackType.STRONG_NEGATIVE)
        assertTrue("artist" in store.loadSnapshot().negativeArtistKeys)
        assertTrue(store.loadSnapshot().positiveArtistKeys.isEmpty())

        record("c", RadioFeedbackType.STRONG_POSITIVE)
        assertTrue("artist" in store.loadSnapshot().positiveArtistKeys)
        assertTrue(store.loadSnapshot().negativeArtistKeys.isEmpty())
    }

    @Test
    fun artistFeedback_mildSkipsNeedMoreEvidenceAndExpire() {
        var now = 1_000_000_000_000L
        val store = RadioHistoryStore(FakeSharedPreferences()) { now }
        for (i in 1..2) {
            store.recordEvent(RadioFeedbackEvent("t$i", "artist", RadioFeedbackType.MILD_NEGATIVE, now))
        }
        assertTrue(store.loadSnapshot().negativeArtistKeys.isEmpty())
        store.recordEvent(RadioFeedbackEvent("t3", "artist", RadioFeedbackType.MILD_NEGATIVE, now))
        assertTrue("artist" in store.loadSnapshot().negativeArtistKeys)
        now += RadioHistoryStore.MILD_NEGATIVE_EFFECTIVE_AGE_MS + 1L
        assertTrue(store.loadSnapshot().negativeArtistKeys.isEmpty())
    }

    @Test
    fun recordEvent_buildsHumanReadableTasteProfileAndPlayCounts() {
        val nowMs = 1_000_000_000_000L
        val preferences = FakeSharedPreferences()
        val store = RadioHistoryStore(preferences) { nowMs }

        store.recordExposure(
            RadioExposureEvent(
                trackId = "t-1",
                artistKey = "zhoujielun",
                timestampMs = nowMs - 3_000L,
                stableTrackKey = "qingtian::zhoujielun",
                title = "晴天",
                artist = "周杰伦",
            ),
        )
        store.recordEvent(
            RadioFeedbackEvent(
                trackId = "t-1",
                artistKey = "zhoujielun",
                type = RadioFeedbackType.STRONG_POSITIVE,
                timestampMs = nowMs - 2_000L,
                title = "晴天",
                artist = "周杰伦",
            ),
        )
        store.recordEvent(
            RadioFeedbackEvent(
                trackId = "t-2",
                artistKey = "noiseartist",
                type = RadioFeedbackType.STRONG_NEGATIVE,
                timestampMs = nowMs - 1_000L,
                title = "噪音",
                artist = "噪音歌手",
            ),
        )

        val profile = store.loadSnapshot(nowMs).tasteProfile

        val liked = profile.artists.first { it.key == "zhoujielun" }
        assertEquals("周杰伦", liked.name)
        assertEquals(2, liked.positiveScore)
        assertEquals(1, liked.playCount)
        val disliked = profile.artists.first { it.key == "noiseartist" }
        assertEquals("噪音歌手", disliked.name)
        assertEquals(2, disliked.negativeScore)
        assertTrue(profile.tracks.any { it.title == "晴天" && it.positive })
        assertTrue(profile.tracks.any { it.title == "噪音" && !it.positive })

        val lines = profile.toPromptLines(nowMs = nowMs)
        assertTrue(lines.contains("长期口味画像"))
        assertTrue(lines.contains("周杰伦"))
        assertTrue(lines.contains("晴天 - 周杰伦"))
        assertTrue(lines.contains("噪音歌手"))
        assertTrue(lines.contains("不太接受的歌手"))
    }

    @Test
    fun tasteProfile_persistsAcrossStoreInstancesAndSurvivesEventExpiry() {
        val nowMs = 1_000_000_000_000L
        val preferences = FakeSharedPreferences()
        RadioHistoryStore(preferences) { nowMs }.recordEvent(
            RadioFeedbackEvent(
                trackId = "t-1",
                artistKey = "zhoujielun",
                type = RadioFeedbackType.POSITIVE,
                timestampMs = nowMs,
                title = "晴天",
                artist = "周杰伦",
            ),
        )

        // 短期事件窗口过期后，长期画像仍然保留。
        val laterMs = nowMs + RadioHistoryStore.MAX_EVENT_AGE_MS + 1L
        val reloaded = RadioHistoryStore(preferences) { laterMs }.loadSnapshot(laterMs)

        assertTrue(reloaded.events.isEmpty())
        assertEquals("周杰伦", reloaded.tasteProfile.artists.single { it.key == "zhoujielun" }.name)
    }

    @Test
    fun removeLatestNegativeEvent_reducesArtistTastePenalty() {
        val nowMs = 1_000_000_000_000L
        val store = RadioHistoryStore(FakeSharedPreferences()) { nowMs }
        store.recordEvent(
            RadioFeedbackEvent(
                trackId = "t-1",
                artistKey = "noiseartist",
                type = RadioFeedbackType.STRONG_NEGATIVE,
                timestampMs = nowMs,
                title = "噪音",
                artist = "噪音歌手",
            ),
        )
        assertEquals(2, store.loadSnapshot(nowMs).tasteProfile.artists.single().negativeScore)

        store.removeLatestNegativeEvent("t-1")

        assertEquals(0, store.loadSnapshot(nowMs).tasteProfile.artists.single().negativeScore)
    }

    @Test
    fun recordTasteOnly_updatesProfileWithoutTouchingShortTermWindows() {
        val nowMs = 1_000_000_000_000L
        val store = RadioHistoryStore(FakeSharedPreferences()) { nowMs }

        store.recordTasteExposure(
            RadioExposureEvent(
                trackId = "t-1",
                artistKey = "zhoujielun",
                timestampMs = nowMs,
                stableTrackKey = "qingtian::zhoujielun",
                title = "晴天",
                artist = "周杰伦",
            ),
        )
        store.recordTasteFeedback(
            RadioFeedbackEvent(
                trackId = "t-1",
                artistKey = "zhoujielun",
                type = RadioFeedbackType.STRONG_POSITIVE,
                timestampMs = nowMs,
                title = "晴天",
                artist = "周杰伦",
            ),
        )

        val snapshot = store.loadSnapshot(nowMs)
        val artist = snapshot.tasteProfile.artists.single { it.key == "zhoujielun" }

        assertEquals(1, artist.playCount)
        assertEquals(2, artist.positiveScore)
        // 短期窗口不应被普通播放信号污染
        assertTrue(snapshot.events.isEmpty())
        assertTrue(snapshot.recentTrackIds.isEmpty())
        assertTrue(snapshot.recentTrackKeys.isEmpty())
        assertTrue(snapshot.positiveTrackIds.isEmpty())
    }

    private fun event(
        trackId: String,
        artistKey: String,
        type: RadioFeedbackType,
        timestampMs: Long,
    ): JSONObject {
        return JSONObject()
            .put("trackId", trackId)
            .put("artistKey", artistKey)
            .put("type", type.name)
            .put("timestampMs", timestampMs)
    }

    private class FakeSharedPreferences(
        private val values: MutableMap<String, Any?> = mutableMapOf(),
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? {
            return (values[key] as? String) ?: defValue
        }

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            val value = values[key] as? Set<*>
            @Suppress("UNCHECKED_CAST")
            return (value?.filterIsInstance<String>()?.toMutableSet()) ?: defValues
        }

        override fun getInt(key: String?, defValue: Int): Int = (values[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long = (values[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = (values[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (values[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = values.containsKey(key)

        override fun edit(): SharedPreferences.Editor = FakeEditor(values)

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class FakeEditor(
        private val backing: MutableMap<String, Any?>,
    ) : SharedPreferences.Editor {
        private val staged = mutableMapOf<String, Any?>()
        private var shouldClear = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = values?.toSet()
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = REMOVED
        }

        override fun clear(): SharedPreferences.Editor = apply {
            shouldClear = true
            staged.clear()
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (shouldClear) backing.clear()
            staged.forEach { (key, value) ->
                if (value === REMOVED) {
                    backing.remove(key)
                } else {
                    backing[key] = value
                }
            }
            staged.clear()
            shouldClear = false
        }

        private companion object {
            val REMOVED = Any()
        }
    }

    private companion object {
        const val KEY_EVENTS = "radio_feedback_events_v1"
    }
}
