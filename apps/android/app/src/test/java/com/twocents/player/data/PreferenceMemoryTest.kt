package com.twocents.player.data

import org.junit.Assert.*
import org.junit.Test

class PreferenceMemoryTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    @Test fun searchesExpireAndNewestUniqueQueriesDriveRetrieval() {
        val memory = PreferenceMemory()
        memory.record("search", "old", timestamp = now - 3 * day, now = now)
        memory.record("search", "Singer A", timestamp = now - 2, now = now)
        memory.record("search", "Singer B", timestamp = now - 1, now = now)
        memory.record("search", "Singer A", timestamp = now, now = now)
        assertEquals(listOf("Singer A", "Singer B"), memory.recentSearchQueries(now))
        assertTrue(memory.recentSearchQueries(now + 3 * day).isEmpty())
        val request = RadioRecommendationPlanner().buildRequest(emptyList(), RadioHistorySnapshot(), RadioSessionState(sessionId = 1L))
            .copy(tasteProfile = TasteProfile(recentSearchQueries = memory.recentSearchQueries(now)))
        val method = AiRecommendationRepository::class.java.getDeclaredMethod("buildLocalSearchQueries", RadioRecommendationRequest::class.java)
        method.isAccessible = true
        assertEquals(listOf("Singer A", "Singer B"), method.invoke(AiRecommendationRepository(), request))
    }
    @Test fun rolloverRoundTripAndIdempotency() {
        val memory = PreferenceMemory()
        memory.record("search", "Singer", timestamp = now, now = now)
        memory.record("search", "Singer", timestamp = now + 1, now = now + 1)
        assertEquals(listOf(now, now + 1), memory.today.map { it.lastMs })
        memory.compact(now + day)
        assertTrue(memory.today.isEmpty())
        assertEquals(2, memory.summaries.single().count)
        assertEquals(now, memory.summaries.single().firstMs)
        val restored = PreferenceMemory(memory.json())
        restored.compact(now + day)
        assertEquals(memory.summaries, restored.summaries)
        restored.compact(now + 31 * day)
        assertTrue(restored.summaries.isEmpty())
    }
    @Test fun boundsAndOverflowPreserveCounts() {
        val memory = PreferenceMemory()
        repeat(510) { memory.record("play", "song", timestamp = now + it, now = now + it) }
        assertEquals(500, memory.today.size)
        assertEquals(10, memory.summaries.sumOf { it.count })
        memory.compact(now + day)
        assertEquals(510, memory.summaries.single().count)
        repeat(100) { memory.record("search", "query$it", timestamp = now, now = now + day) }
        assertTrue(memory.summaries.size <= 64)
    }
}
