package com.twocents.player.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioReplenishmentEngineTest {
    private val settings = AiServiceConfig(endpoint = "https://api.example", model = "m", accessKey = "k")
    private val favs = listOf(Track(id = "netease:fav", sourceId = "fav", title = "fav", artist = "Seed Artist"))

    @Test
    fun modelPicksDefineOrderAndIntentBecomesStatus() = runBlocking {
        val pool = listOf(
            track("a1", "Artist A"), track("b1", "Artist B"), track("c1", "Artist C"),
            track("d1", "Artist D"), track("e1", "Artist E"), track("f1", "Artist F"),
        )
        val dj = FakeDj { _, user ->
            // 模型按自己的顺序挑：倒序取候选编号。
            val ids = Regex("""(?m)^c(\d+) ([^ ]+) -""").findAll(user).associate { it.groupValues[2] to it.groupValues[1] }
            RadioDjResult(
                intent = "雨夜慢歌",
                picks = listOf("f1", "e1", "d1", "c1", "b1").map { RadioDjPick(candidateId = "c${ids.getValue(it)}", reason = "理由$it") },
            )
        }
        val engine = engine(pool, dj)

        val result = engine.replenish(settings, favorites = favs, history = RadioHistorySnapshot(), session = RadioSessionState(sessionId = 1))

        assertEquals(listOf("f1", "e1", "d1", "c1", "b1"), result.appendedRecommendations.map { it.track.title })
        assertEquals("理由f1", result.appendedRecommendations.first().reason)
        assertEquals("雨夜慢歌", result.updatedSession.statusLabel)
        assertEquals("雨夜慢歌", result.updatedSession.intentLabel)
        assertEquals(1, dj.calls)
    }

    @Test
    fun modelFailureFallsBackToLocalRanking() = runBlocking {
        val pool = (1..6).map { track("t$it", "Artist $it") }
        val engine = engine(pool, FakeDj { _, _ -> error("timeout") })

        val result = engine.replenish(settings, favs, RadioHistorySnapshot(), RadioSessionState(sessionId = 1))

        assertEquals(RadioReplenishmentEngine.BATCH_SIZE, result.appendedRecommendations.size)
    }

    @Test
    fun fastStartSkipsModelAndReturnsTwoTracks() = runBlocking {
        val pool = (1..6).map { track("t$it", "Artist $it") }
        val dj = FakeDj { _, _ -> RadioDjResult("x", emptyList()) }
        val engine = engine(pool, dj)

        val result = engine.replenish(settings, favs, RadioHistorySnapshot(), RadioSessionState(sessionId = 1), minimumRequiredAppend = 1, preferFastStart = true)

        assertEquals(0, dj.calls)
        assertEquals(RadioReplenishmentEngine.START_BATCH, result.appendedRecommendations.size)
    }

    @Test
    fun recentlyHeardSkippedAndRejectedArtistsNeverReturn() = runBlocking {
        val heard = track("heard", "Artist H")
        val skipped = track("skipped", "Artist S")
        val rejected = track("rejected", "Artist R")
        val fresh = (1..4).map { track("fresh$it", "Fresh $it") }
        val context = RadioListeningContext(
            heardRecentlyKeys = setOf(heard.radioStableTrackKey()),
            suppressedKeys = setOf(skipped.radioStableTrackKey()),
            coldArtistKeys = setOf("artist r"),
        )
        val dj = FakeDj { _, user ->
            assertFalse(user.contains("heard"))
            assertFalse(user.contains("skipped"))
            assertFalse(user.contains("rejected"))
            // 模型试图用池外补充把听过的歌塞回来，也必须被拦下。
            RadioDjResult("x", listOf(RadioDjPick(title = "heard", artist = "Artist H"), RadioDjPick(candidateId = "c1")))
        }
        val engine = engine(listOf(heard, skipped, rejected) + fresh, dj, lookup = mapOf("heard" to heard))

        val result = engine.replenish(settings, favs, RadioHistorySnapshot(listeningContext = context), RadioSessionState(sessionId = 1))

        val titles = result.appendedRecommendations.map { it.track.title }
        assertTrue(titles.none { it in setOf("heard", "skipped", "rejected") })
        assertTrue(titles.isNotEmpty())
    }

    @Test
    fun outOfPoolPickMustMatchRequestedSong() = runBlocking {
        val pool = (1..3).map { track("p$it", "Pool $it") }
        val dj = FakeDj { _, _ ->
            RadioDjResult(
                "x",
                listOf(
                    RadioDjPick(title = "Real Song", artist = "Real Artist"),
                    RadioDjPick(title = "Made Up", artist = "Nobody"),
                ),
            )
        }
        val lookup = mapOf(
            "Real Song" to track("Real Song", "Real Artist"),
            "Made Up" to track("Completely Different", "Someone Else"),
        )
        val engine = engine(pool, dj, lookup = lookup)

        val result = engine.replenish(settings, favs, RadioHistorySnapshot(), RadioSessionState(sessionId = 1))

        val titles = result.appendedRecommendations.map { it.track.title }
        assertEquals("Real Song", titles.first())
        assertFalse("Completely Different" in titles)
    }

    @Test
    fun composeKeepsAtMostTwoPerArtistAndAvoidsAdjacency() {
        val ranker = RadioCandidateRanker()
        val ordered = listOf("a1" to "A", "a2" to "A", "a3" to "A", "b1" to "B", "c1" to "C")
            .map { (title, artist) -> RadioCandidate(track(title, artist), setOf(RadioSources.SIMILAR)) }

        val batch = ranker.compose(ordered, existingQueue = emptyList(), maxCount = 5).map { it.track.title }

        assertEquals(listOf("a1", "b1", "a2", "c1"), batch)
    }

    private fun engine(
        pool: List<Track>,
        dj: RadioDj?,
        lookup: Map<String, Track> = emptyMap(),
    ) = RadioReplenishmentEngine(
        retriever = RadioCandidateRetriever(
            artistTracksProvider = { pool },
            hotSongsProvider = { emptyList() },
        ),
        trackLookup = object : RadioTrackLookup {
            override suspend fun findBestMatchTrack(title: String, artist: String): Track? = lookup[title]
            override suspend fun resolvePlayableTracks(tracks: List<Track>): List<Track> = tracks
        },
        dj = dj,
    )

    private class FakeDj(private val block: (String, String) -> RadioDjResult) : RadioDj {
        var calls = 0
        override suspend fun pick(settings: AiServiceConfig, systemPrompt: String, userPrompt: String): RadioDjResult {
            calls += 1
            return block(systemPrompt, userPrompt)
        }
    }

    private fun track(title: String, artist: String) = Track(
        id = "netease:$title",
        sourceId = title,
        title = title,
        artist = artist,
        durationMs = 200_000L,
    )
}
