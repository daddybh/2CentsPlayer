package com.twocents.player.data

import org.junit.Assert.*
import org.junit.Test

class ListeningPreferenceTest {
    private val now = 1_800_000_000_000L
    private val song = Track(id = "netease:1", title = "Song", artist = "Singer")
    @Test fun earlySkipIsStrongerThanLateSkipAndFatigueRecovers() {
        fun profile(heard: Long) = PreferenceMemory().also {
            it.record("MILD_NEGATIVE", "Song", "Singer", now, now, heard, 200_000, heard, "recommendation")
        }.let { TasteProfile(memory = it) }
        val early = profile(5_000); val late = profile(180_000)
        assertTrue(early.preferenceFor(song, now).fatigue > late.preferenceFor(song, now).fatigue)
        assertTrue(early.preferenceFor(song, now + 24 * 3_600_000).fatigue < 2)
        assertEquals(early.preferenceFor(song, now), early.preferenceFor(song.copy(id = "kuwo:9"), now))
    }
    @Test fun explicitReplayRestoresInterestWithoutTreatingPlayAsLike() {
        val memory = PreferenceMemory()
        memory.record("play", "Song", "Singer", now, now)
        val profile = TasteProfile(memory = memory)
        assertEquals(0.0, profile.preferenceFor(song, now).affinity, 0.001)
        memory.record("MILD_NEGATIVE", "Song", "Singer", now + 1, now + 1)
        memory.record("REPLAY_POSITIVE", "Song", "Singer", now + 2, now + 2)
        val result = profile.preferenceFor(song, now + 2)
        assertTrue(result.intent > 0); assertTrue(result.affinity > 0)
        assertEquals(0.0, result.fatigue, 0.001)
    }
    @Test fun archiveKeepsEarlyAndLateEvidenceSeparateAndLegacyIsUnknown() {
        val memory = PreferenceMemory()
        for (heard in listOf(5_000L, 180_000L)) memory.record("MILD_NEGATIVE", "Song", "Singer", now, now, heard, 200_000, heard, "recommendation")
        memory.compact(now + 86_400_000)
        val restored = PreferenceMemory(memory.json())
        assertEquals(setOf("early", "late"), restored.summaries.map(::listeningStage).toSet())
        val legacy = PreferenceMemory("""{"today":[{"day":"2027-01-15","kind":"MILD_NEGATIVE","subject":"Song","artist":"Singer","firstMs":1,"lastMs":1,"count":1}]}""")
        assertEquals("unknown", listeningStage(legacy.today.single()))
    }
    @Test fun recentPlaysStayEligibleButQueueDuplicatesRemainBlocked() {
        val history = RadioHistorySnapshot(recentTrackIds = listOf(song.id), recentTrackKeys = listOf(song.radioStableTrackKey()))
        val planner = RadioRecommendationPlanner()
        assertFalse(song.id in planner.buildRequest(emptyList(), history, RadioSessionState(1L)).avoidTrackIds)
        val queued = RadioSessionState(1L, queuedRecommendations = listOf(AiRecommendedTrack(song, "")))
        val request = planner.buildRequest(emptyList(), history, queued)
        assertTrue(song.id in request.avoidTrackIds)
        assertTrue(song.radioStableTrackKey() in request.avoidTrackKeys)
    }
}
