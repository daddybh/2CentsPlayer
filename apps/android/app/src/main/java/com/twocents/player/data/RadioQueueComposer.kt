package com.twocents.player.data

data class RadioResolvedCandidate(
    val recommendation: AiRecommendedTrack,
    val bucket: RadioCandidateBucket,
    val matchedSeedIds: Set<String> = emptySet(),
    val retrievalSources: Set<String> = emptySet(),
    val score: Int = 0,
    val stableKey: String = "",
    val sourceRank: Int = Int.MAX_VALUE,
    val intentScore: Int = 0,
)

class RadioQueueComposer {
    fun compose(
        existingQueue: List<AiRecommendedTrack>,
        candidates: List<RadioResolvedCandidate>,
        boundaryState: RadioBoundaryState,
    ): List<RadioResolvedCandidate> {
        val maximumCount = when (boundaryState) {
            RadioBoundaryState.BALANCED,
            RadioBoundaryState.EXPANDING,
            -> 6
            RadioBoundaryState.RECOVERING -> 4
        }
        val existingTrackIds = existingQueue.map { it.track.id }.toSet()
        val existingStableKeys = existingQueue.map { stableTrackKey(it.track) }.toSet()
        val recentArtists = existingQueue.takeLast(2)
            .map { artistKey(it.track.artist) }
            .filter(String::isNotBlank)
            .toMutableList()
        val remaining = candidates.asSequence()
            .filterNot { it.recommendation.track.id in existingTrackIds }
            .filterNot { stableTrackKey(it.recommendation.track) in existingStableKeys }
            .distinctBy { it.stableKey.ifBlank { stableTrackKey(it.recommendation.track) } }
            .sortedWith(
                compareByDescending<RadioResolvedCandidate>(RadioResolvedCandidate::score)
                    .thenBy(RadioResolvedCandidate::sourceRank)
                    .thenBy { it.stableKey.ifBlank { stableTrackKey(it.recommendation.track) } },
            )
            .toMutableList()
        val selected = mutableListOf<RadioResolvedCandidate>()
        while (remaining.isNotEmpty() && selected.size < maximumCount) {
            fun adjusted(candidate: RadioResolvedCandidate): Int {
                val artist = artistKey(candidate.recommendation.track.artist)
                val repetitions = recentArtists.takeLast(4).count { it == artist && artist.isNotBlank() }
                val diversityPenalty = repetitions * (24 - candidate.intentScore.coerceIn(0, 18))
                val transitionPenalty = if (selected.size < 3 && candidate.bucket == RadioCandidateBucket.SURPRISE) 12 else 0
                val covered = candidate.matchedSeedIds.count { seed -> selected.any { seed in it.matchedSeedIds } }
                return candidate.score - diversityPenalty - transitionPenalty - covered * 8
            }
            val candidate = remaining.maxBy { adjusted(it) }
            remaining.remove(candidate)
            selected += candidate
            artistKey(candidate.recommendation.track.artist).takeIf { it.isNotBlank() }?.let(recentArtists::add)
        }

        return selected
    }

    private fun artistKey(artist: String): String {
        return artist
            .split(',', '、', '/', '&')
            .firstOrNull()
            .orEmpty()
            .trim()
            .lowercase()
    }

    private fun stableTrackKey(track: Track): String {
        val title = track.title.lowercase().filter(Char::isLetterOrDigit)
        return "$title::${artistKey(track.artist)}"
    }

    private companion object {
        const val MAX_SEED_COVERAGE_SCORE_GAP = 25
    }
}
