package com.twocents.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioListeningContextTest {
    private val now = 1_800_000_000_000L
    private val hour = RadioListeningContextBuilder.HOUR_MS
    private val day = RadioListeningContextBuilder.DAY_MS

    private fun skip(title: String, artist: String, at: Long, heardMs: Long, duration: Long = 200_000L, origin: String = "recommendation") =
        RadioFeedbackEvent("netease:$title", artist.lowercase(), RadioFeedbackType.MILD_NEGATIVE, at, title, artist,
            positionMs = heardMs, durationMs = duration, observedPlayedMs = heardMs, origin = origin)

    private fun done(title: String, artist: String, at: Long) =
        RadioFeedbackEvent("netease:$title", artist.lowercase(), RadioFeedbackType.POSITIVE, at, title, artist,
            positionMs = 190_000L, durationMs = 200_000L, observedPlayedMs = 190_000L)

    @Test
    fun earlySkipIsSuppressedForTwoWeeksButLateSkipIsNot() {
        val context = RadioListeningContextBuilder.build(
            nowMs = now,
            memory = null,
            events = listOf(
                skip("早跳", "A", now - 10 * day, heardMs = 3_000L),
                skip("太久以前", "A", now - 20 * day, heardMs = 3_000L),
                skip("快听完", "B", now - 1 * day, heardMs = 180_000L),
                skip("中段", "C", now - 2 * day, heardMs = 60_000L),
                skip("中段过期", "C", now - 5 * day, heardMs = 60_000L),
            ),
            exposures = emptyList(),
        )
        assertTrue(radioBaseTrackKey("早跳", "A") in context.suppressedKeys)
        assertFalse(radioBaseTrackKey("太久以前", "A") in context.suppressedKeys)
        assertFalse(radioBaseTrackKey("快听完", "B") in context.suppressedKeys)
        assertTrue(radioBaseTrackKey("中段", "C") in context.suppressedKeys)
        assertFalse(radioBaseTrackKey("中段过期", "C") in context.suppressedKeys)
    }

    @Test
    fun songSkippedTwiceIsSuppressedForAMonth() {
        val context = RadioListeningContextBuilder.build(
            nowMs = now,
            memory = null,
            events = listOf(
                skip("慢慢离开你", "金润吉", now - 25 * day, heardMs = 60_000L),
                skip("慢慢离开你", "金润吉", now - 20 * day, heardMs = 60_000L),
            ),
            exposures = emptyList(),
        )
        assertTrue(radioBaseTrackKey("慢慢离开你", "金润吉") in context.suppressedKeys)
    }

    @Test
    fun undoNegativeLiftsSuppression() {
        val memory = PreferenceMemory()
        memory.record("undoNegative", "早跳", "A", now - hour, now)
        val context = RadioListeningContextBuilder.build(
            nowMs = now,
            memory = memory,
            events = listOf(skip("早跳", "A", now - 2 * hour, heardMs = 2_000L)),
            exposures = emptyList(),
        )
        assertFalse(radioBaseTrackKey("早跳", "A") in context.suppressedKeys)
    }

    @Test
    fun anythingPlayedInLastTwelveHoursIsHeardRecentlyRegardlessOfSource() {
        val context = RadioListeningContextBuilder.build(
            nowMs = now,
            memory = null,
            events = emptyList(),
            exposures = listOf(
                RadioExposureEvent("netease:1", "许飞", now - 2 * hour, radioBaseTrackKey("那年夏天", "许飞"), "那年夏天", "许飞"),
                RadioExposureEvent("netease:2", "许飞", now - 13 * hour, radioBaseTrackKey("人间", "许飞"), "人间", "许飞"),
            ),
        )
        assertTrue(radioBaseTrackKey("那年夏天", "许飞") in context.heardRecentlyKeys)
        assertFalse(radioBaseTrackKey("人间", "许飞") in context.heardRecentlyKeys)
        assertEquals("netease:1", context.trackIdsByKey[radioBaseTrackKey("那年夏天", "许飞")])
    }

    @Test
    fun hotAndColdArtistsComeFromTheLastThreeHours() {
        val context = RadioListeningContextBuilder.build(
            nowMs = now,
            memory = null,
            events = listOf(
                done("Going home", "Kenny G", now - 30 * 60_000L),
                done("Sentimental", "Kenny G", now - 20 * 60_000L),
                skip("赛勒斯的爱", "张敬轩", now - 15 * 60_000L, heardMs = 500L),
                skip("俏郎君", "张敬轩", now - 14 * 60_000L, heardMs = 500L),
                done("旧的", "Old", now - 5 * hour),
                done("旧的2", "Old", now - 5 * hour + 1),
            ),
            exposures = emptyList(),
        )
        assertEquals(listOf("kenny g"), context.hotArtistKeys)
        assertEquals(setOf("张敬轩"), context.coldArtistKeys)
        assertEquals("Sentimental", context.recentCompletions.first().title)
        assertEquals(2, context.recentEarlySkips.size)
    }

    @Test
    fun anotherVersionOfAHeardSongIsAlsoBlocked() {
        val context = RadioListeningContextBuilder.build(
            nowMs = now,
            memory = null,
            events = listOf(skip("后会友期 (综艺《后会友期》片尾曲)", "许飞", now - hour, heardMs = 22_000L)),
            exposures = emptyList(),
        )
        assertTrue(radioBaseTrackKey("后会友期 (DEMO版)", "许飞") in context.suppressedKeys)
        assertEquals(radioBaseTrackKey("Love Story", "Taylor Swift"), radioBaseTrackKey("Love Story (Taylor's Version)", "Taylor Swift"))
    }

    @Test
    fun steerExpiresAfterSixHours() {
        val fresh = RadioSteer.custom("下雨天的爵士", now - hour)
        val stale = RadioSteer.custom("下雨天的爵士", now - 7 * hour)
        assertEquals("下雨天的爵士", RadioListeningContextBuilder.build(now, null, emptyList(), emptyList(), steer = fresh).steer?.label)
        assertEquals(null, RadioListeningContextBuilder.build(now, null, emptyList(), emptyList(), steer = stale).steer)
    }

    @Test
    fun djPromptIsCompactAndParsesBothPickForms() {
        val request = RadioRecommendationPlanner().buildRequest(
            favorites = listOf(Track(id = "netease:1", sourceId = "1", title = "春秋", artist = "张敬轩")),
            history = RadioHistorySnapshot(evaluatedAtMs = now, listeningContext = RadioListeningContext(nowMs = now, steer = RadioSteer.preset("放松", now))),
            session = RadioSessionState(sessionId = 1, startedAtMs = now),
        )
        val shortlist = (1..40).map {
            RadioCandidate(Track(id = "netease:$it", title = "歌曲$it", artist = "歌手$it"), setOf(RadioSources.SIMILAR), seedTitle = "春秋", familiarity = "新歌手")
        }
        val prompt = RadioDjPrompt.system(8) + RadioDjPrompt.user(request, shortlist)
        assertTrue("prompt too long: ${prompt.length}", prompt.length < 4_000)
        assertTrue(prompt.contains("轻松舒缓"))

        val parsed = RadioDjPrompt.parse(
            """```json
            {"intent":"放松一下","picks":[{"id":"c3","r":"安静"},{"t":"晴天","a":"周杰伦","r":"经典"},{"r":"缺字段"}]}
            ```""",
        )
        assertEquals("放松一下", parsed.intent)
        assertEquals(2, parsed.picks.size)
        assertEquals(2, RadioDjPrompt.candidateIndex(parsed.picks[0].candidateId))
        assertTrue(parsed.picks[1].isOutOfPool)
    }
}
