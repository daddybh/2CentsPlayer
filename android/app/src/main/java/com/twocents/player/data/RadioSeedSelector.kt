package com.twocents.player.data

class RadioSeedSelector(
    private val maximumSeeds: Int = 3,
) {
    fun select(
        favorites: List<Track>,
        history: RadioHistorySnapshot,
        session: RadioSessionState,
    ): List<Track> {
        if (favorites.isEmpty() || maximumSeeds <= 0) return emptyList()

        val latestFeedbackByTrack = history.events
            .associateBy(RadioFeedbackEvent::trackId)
        val recentSeedIds = session.recentSeedIds
            .ifEmpty { session.usedSeedIds.toList() }
        val recentSeedRanks = recentSeedIds
            .mapIndexed { index, trackId -> trackId to index }
            .toMap()

        val rankedSeeds = favorites.asSequence()
            .filterNot { it.id in history.negativeTrackIds || it.id in session.skippedTrackIds }
            .mapIndexed { index, track ->
                val feedbackScore = when (latestFeedbackByTrack[track.id]?.type) {
                    RadioFeedbackType.STRONG_POSITIVE -> 45
                    RadioFeedbackType.REPLAY_POSITIVE -> 40
                    RadioFeedbackType.POSITIVE -> 30
                    RadioFeedbackType.MILD_NEGATIVE,
                    RadioFeedbackType.STRONG_NEGATIVE,
                    null,
                    -> 0
                }
                val sessionScore = if (track.id in session.favoritedTrackIds) 35 else 0
                val trackArtistKey = artistKey(track.artist)
                val hasNegativeArtist = trackArtistKey in history.negativeArtistKeys
                val negativeArtistScore = if (hasNegativeArtist) {
                    -25
                } else {
                    0
                }
                // 长期累计口味：不随 30 天短期反馈窗口过期，让种子选择“越用越懂”。
                val tasteScore = history.tasteProfile.artists
                    .firstOrNull { it.key == trackArtistKey }
                    ?.let { artist -> ((artist.positiveScore - artist.negativeScore).coerceIn(-8, 8)) * 4 }
                    ?: 0
                val orderScore = MAX_FAVORITE_ORDER_SCORE *
                    (favorites.size - 1 - index) / (favorites.size - 1).coerceAtLeast(1)
                ScoredSeed(
                    track = track,
                    score = orderScore +
                        feedbackScore +
                        sessionScore +
                        negativeArtistScore +
                        tasteScore,
                    adjustedScore = orderScore +
                        feedbackScore +
                        sessionScore +
                        negativeArtistScore +
                        tasteScore -
                        recentSeedRanks[track.id]
                            ?.let { rank -> RECENT_SEED_BASE_PENALTY + rank * RECENT_SEED_RECENCY_STEP }
                            .orZero(),
                    originalIndex = index,
                    hasNegativeArtist = hasNegativeArtist,
                )
            }
            .sortedWith(
                compareByDescending<ScoredSeed> { it.adjustedScore }
                    .thenByDescending(ScoredSeed::score)
                    .thenBy(ScoredSeed::originalIndex)
                    .thenBy { it.track.id },
            )
            .distinctBy { artistKey(it.track.artist).ifBlank { it.track.id } }
            .toList()
        val selected = rankedSeeds.take(maximumSeeds)
        if (selected.any { it.track.hasNeteaseIdentity() }) {
            return selected.map(ScoredSeed::track)
        }

        val neteaseSeed = rankedSeeds.firstOrNull { seed ->
            !seed.hasNegativeArtist && seed.track.hasNeteaseIdentity()
        } ?: return selected.map(ScoredSeed::track)
        return (selected.dropLast(1) + neteaseSeed).map(ScoredSeed::track)
    }

    private fun artistKey(artist: String): String {
        return artist
            .split(',', '、', '/', '&')
            .firstOrNull()
            .orEmpty()
            .trim()
            .lowercase()
    }

    private fun Track.hasNeteaseIdentity(): Boolean {
        return source == TrackSource.NETEASE && (
            sourceId.isNotBlank() || id.startsWith("${TrackSource.NETEASE.storageKey}:")
        )
    }

    private data class ScoredSeed(
        val track: Track,
        val score: Int,
        val adjustedScore: Int,
        val originalIndex: Int,
        val hasNegativeArtist: Boolean,
    )

    private fun Int?.orZero(): Int = this ?: 0

    private companion object {
        const val MAX_FAVORITE_ORDER_SCORE = 20
        const val RECENT_SEED_BASE_PENALTY = 35
        const val RECENT_SEED_RECENCY_STEP = 5
    }
}
