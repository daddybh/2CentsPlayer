package com.twocents.player.data

import org.junit.Assert.assertEquals
import org.junit.Test

class RadioQueueComposerTest {
    @Test
    fun compose_ordersByScoreSpacesArtistsAndKeepsSurpriseOutOfFirstThree() {
        val composer = RadioQueueComposer()
        val candidates = listOf(
            candidate(id = "surprise", artist = "Surprise Artist", bucket = RadioCandidateBucket.SURPRISE, score = 100),
            candidate(id = "shared-1", artist = "Shared Artist,Feat A", bucket = RadioCandidateBucket.SAFE, score = 90),
            candidate(id = "shared-2", artist = "shared artist / feat b", bucket = RadioCandidateBucket.SAFE, score = 85),
            candidate(id = "safe-2", artist = "Safe Artist 2", bucket = RadioCandidateBucket.SAFE, score = 80),
            candidate(id = "safe-3", artist = "Safe Artist 3", bucket = RadioCandidateBucket.SAFE, score = 70),
        )

        val result = composer.compose(
            existingQueue = emptyList(),
            candidates = candidates,
            boundaryState = RadioBoundaryState.BALANCED,
        )

        assertEquals(
            listOf("shared-1", "safe-2", "safe-3", "surprise", "shared-2"),
            result.map { it.recommendation.track.id },
        )
    }

    @Test
    fun compose_fillsFromAllSafeCandidatesAndRelaxesArtistSpacingWhenPoolIsSparse() {
        val composer = RadioQueueComposer()
        val candidates = (1..6).map { index ->
            candidate(
                id = "safe-$index",
                artist = if (index <= 3) "Shared Artist" else "Artist $index",
                bucket = RadioCandidateBucket.SAFE,
                score = 100 - index,
            )
        }

        val result = composer.compose(
            existingQueue = emptyList(),
            candidates = candidates,
            boundaryState = RadioBoundaryState.BALANCED,
        )

        assertEquals(6, result.size)
        assertEquals(candidates.map { it.recommendation.track.id }.toSet(), result.map { it.recommendation.track.id }.toSet())
    }

    @Test
    fun compose_coversDifferentSeedClustersBeforeRepeatingTheAnchorSeed() {
        val composer = RadioQueueComposer()
        val candidates = listOf(
            candidate("seed-1-a", "Artist A", RadioCandidateBucket.SAFE, score = 100, matchedSeedIds = setOf("seed-1")),
            candidate("seed-1-b", "Artist B", RadioCandidateBucket.SAFE, score = 95, matchedSeedIds = setOf("seed-1")),
            candidate("seed-1-c", "Artist C", RadioCandidateBucket.SAFE, score = 90, matchedSeedIds = setOf("seed-1")),
            candidate("seed-2-a", "Artist D", RadioCandidateBucket.SAFE, score = 80, matchedSeedIds = setOf("seed-2")),
            candidate("seed-2-b", "Artist F", RadioCandidateBucket.SAFE, score = 75, matchedSeedIds = setOf("seed-2")),
            candidate("seed-3-a", "Artist E", RadioCandidateBucket.SAFE, score = 70, matchedSeedIds = setOf("seed-3")),
            candidate("seed-3-b", "Artist G", RadioCandidateBucket.SAFE, score = 65, matchedSeedIds = setOf("seed-3")),
        )

        val result = composer.compose(
            existingQueue = emptyList(),
            candidates = candidates,
            boundaryState = RadioBoundaryState.BALANCED,
        )

        assertEquals(
            listOf("seed-1-a", "seed-2-a", "seed-3-a", "seed-1-b", "seed-2-b", "seed-3-b"),
            result.map { it.recommendation.track.id },
        )
    }

    @Test
    fun compose_doesNotForceSeedCoverageWhenCandidateQualityGapIsTooLarge() {
        val composer = RadioQueueComposer()
        val candidates = listOf(
            candidate("strong-1", "Artist 1", RadioCandidateBucket.SAFE, score = 100, matchedSeedIds = setOf("seed-1")),
            candidate("strong-2", "Artist 2", RadioCandidateBucket.SAFE, score = 95, matchedSeedIds = setOf("seed-1")),
            candidate("strong-3", "Artist 3", RadioCandidateBucket.SAFE, score = 90, matchedSeedIds = setOf("seed-1")),
            candidate("weak", "Artist 4", RadioCandidateBucket.SAFE, score = 20, matchedSeedIds = setOf("seed-2")),
        )

        val result = composer.compose(
            existingQueue = emptyList(),
            candidates = candidates,
            boundaryState = RadioBoundaryState.BALANCED,
        )

        assertEquals(listOf("strong-1", "strong-2", "strong-3"), result.take(3).map { it.recommendation.track.id })
    }

    private fun candidate(
        id: String,
        artist: String,
        bucket: RadioCandidateBucket,
        audioUrl: String = "https://audio.example/$id.mp3",
        score: Int = 0,
        matchedSeedIds: Set<String> = emptySet(),
    ): RadioResolvedCandidate {
        return RadioResolvedCandidate(
            recommendation = recommendation(
                id = id,
                artist = artist,
                audioUrl = audioUrl,
            ),
            bucket = bucket,
            score = score,
            stableKey = id,
            matchedSeedIds = matchedSeedIds,
        )
    }

    private fun recommendation(
        id: String,
        artist: String,
        audioUrl: String = "https://audio.example/$id.mp3",
    ): AiRecommendedTrack {
        return AiRecommendedTrack(
            track = Track(
                id = id,
                title = "Track $id",
                artist = artist,
                audioUrl = audioUrl,
            ),
            reason = "seed",
        )
    }
}
