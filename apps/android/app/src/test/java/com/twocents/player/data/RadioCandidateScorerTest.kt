package com.twocents.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioCandidateScorerTest {
    private val scorer = RadioCandidateScorer()

    @Test
    fun modelRankingCanPromoteAnUnfamiliarArtist() {
        val result = scorer.score(listOf(
            candidate("new", "New Artist").copy(sourceRank = 0, retrievalSources = setOf("deepseek-ranked")),
            candidate("familiar", "Liked Artist").copy(sourceRank = 5, retrievalSources = setOf("deepseek-ranked")),
        ), request(positiveArtistKeys = setOf("liked artist")))
        assertEquals("new", result.first().recommendation.track.id)
    }

    @Test
    fun oneOrdinarySkipDoesNotPenalizeOtherSongsByArtist() {
        val candidates = listOf(candidate("new", "Artist"))
        val baseline = scorer.score(candidates, request()).single().score
        val contextual = scorer.score(candidates, request().copy(sessionFeedback = listOf(
            RadioFeedbackEvent("old", "artist", RadioFeedbackType.MILD_NEGATIVE, 1L)
        ))).single().score
        assertEquals(baseline, contextual)
    }

    @Test
    fun score_rewardsMultiSeedAndPositiveArtistAndPenalizesNegativeArtist() {
        val request = request(
            positiveArtistKeys = setOf("liked artist"),
            negativeArtistKeys = setOf("tired artist"),
        )
        val result = scorer.score(
            candidates = listOf(
                candidate("multi", "Liked Artist", setOf("seed-1", "seed-2")),
                candidate("single", "Neutral Artist", setOf("seed-1")),
                candidate("negative", "Tired Artist", setOf("seed-1")),
            ),
            request = request,
        )

        assertEquals(listOf("multi", "single", "negative"), result.map { it.recommendation.track.id })
        assertTrue(result[0].score > result[1].score)
        assertTrue(result[1].score > result[2].score)
    }

    @Test
    fun score_filtersNegativeAndAvoidedTracksAndUsesStableTieOrder() {
        val request = request(
            negativeTrackIds = setOf("negative"),
            avoidTrackIds = setOf("queued"),
        )
        val result = scorer.score(
            candidates = listOf(
                candidate("z-track", "Artist Z"),
                candidate("negative", "Artist N"),
                candidate("queued", "Artist Q"),
                candidate("a-track", "Artist A"),
            ),
            request = request,
        )

        assertEquals(listOf("a-track", "z-track"), result.map { it.recommendation.track.id })
    }

    @Test
    fun score_filtersRecentlyExposedSongAcrossDifferentSourceIds() {
        val request = request().copy(avoidTrackKeys = setOf("samesong::sameartist"))
        val result = scorer.score(
            candidates = listOf(
                candidate("kuwo-version", "Same Artist").let { candidate ->
                    candidate.copy(
                        recommendation = candidate.recommendation.copy(
                            track = candidate.recommendation.track.copy(title = "Same Song"),
                        ),
                    )
                },
                candidate("fresh", "Fresh Artist"),
            ),
            request = request,
        )

        assertEquals(listOf("fresh"), result.map { it.recommendation.track.id })
    }

    @Test
    fun score_usesLongTermTasteProfileToBoostLikedArtist() {
        val request = request().copy(
            tasteProfile = TasteProfile(
                artists = listOf(
                    TasteArtistStat(
                        key = "long term favorite",
                        name = "Long Term Favorite",
                        positiveScore = 30,
                        playCount = 12,
                    ),
                    TasteArtistStat(key = "long term avoid", name = "Long Term Avoid", negativeScore = 30),
                ),
            ),
        )
        val result = scorer.score(
            candidates = listOf(
                candidate("neutral", "Neutral Artist", setOf("seed-1")),
                candidate("liked", "Long Term Favorite", setOf("seed-1")),
                candidate("avoided", "Long Term Avoid", setOf("seed-1")),
            ),
            request = request,
        )

        assertEquals(
            listOf("liked", "neutral", "avoided"),
            result.map { it.recommendation.track.id },
        )
    }

    private fun request(
        positiveArtistKeys: Set<String> = emptySet(),
        negativeArtistKeys: Set<String> = emptySet(),
        negativeTrackIds: Set<String> = emptySet(),
        avoidTrackIds: Set<String> = emptySet(),
    ): RadioRecommendationRequest {
        return RadioRecommendationRequest(
            boundaryState = RadioBoundaryState.BALANCED,
            waveTargets = RadioWaveTargets(4, 2, 1),
            rawCandidateLimit = 12,
            favoriteSeeds = listOf(
                track("seed-1", "Seed Artist 1"),
                track("seed-2", "Seed Artist 2"),
                track("seed-3", "Seed Artist 3"),
            ),
            positiveTrackIds = emptySet(),
            negativeTrackIds = negativeTrackIds,
            avoidTrackIds = avoidTrackIds,
            avoidArtistKeys = setOf("recent artist"),
            positiveArtistKeys = positiveArtistKeys,
            negativeArtistKeys = negativeArtistKeys,
        )
    }

    private fun candidate(
        id: String,
        artist: String,
        matchedSeedIds: Set<String> = emptySet(),
    ): RadioResolvedCandidate {
        return RadioResolvedCandidate(
            recommendation = AiRecommendedTrack(track(id, artist), "reason"),
            bucket = RadioCandidateBucket.SAFE,
            matchedSeedIds = matchedSeedIds,
            retrievalSources = setOf("netease-simi"),
        )
    }

    private fun track(id: String, artist: String): Track {
        return Track(
            id = id,
            sourceId = id,
            title = id,
            artist = artist,
        )
    }
}
