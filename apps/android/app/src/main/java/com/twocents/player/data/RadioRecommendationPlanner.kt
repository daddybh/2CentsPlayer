package com.twocents.player.data

data class RadioRecommendationRequest(
    val boundaryState: RadioBoundaryState,
    val waveTargets: RadioWaveTargets,
    val rawCandidateLimit: Int,
    val favoriteSeeds: List<Track>,
    val positiveTrackIds: Set<String>,
    val negativeTrackIds: Set<String>,
    val avoidTrackIds: Set<String>,
    val avoidArtistKeys: Set<String>,
    val positiveArtistKeys: Set<String> = emptySet(),
    val negativeArtistKeys: Set<String> = emptySet(),
    val avoidTrackKeys: Set<String> = emptySet(),
    val tasteProfile: TasteProfile = TasteProfile(),
    val sessionFeedback: List<RadioFeedbackEvent> = emptyList(),
    val artistEvidence: String = "",
    val nowMs: Long = System.currentTimeMillis(),
    /** v3：此刻的收听上下文（跨普通播放与电台）。 */
    val context: RadioListeningContext = RadioListeningContext(nowMs = nowMs),
    /** v3：相似检索种子——优先最近完整听完的歌，其次收藏。 */
    val similarSeeds: List<Track> = favoriteSeeds,
    /** v3：本次电台被连续早跳的歌手。 */
    val rejectedArtistKeys: Set<String> = emptySet(),
    val consecutiveEarlySkips: Int = 0,
    val sessionPlayedCount: Int = 0,
    val favoriteKeys: Set<String> = emptySet(),
    val favoriteSample: List<Track> = emptyList(),
)

class RadioRecommendationPlanner(
    private val seedSelector: RadioSeedSelector = RadioSeedSelector(),
) {
    fun buildRequest(
        favorites: List<Track>,
        history: RadioHistorySnapshot,
        session: RadioSessionState,
    ): RadioRecommendationRequest {
        val context = history.listeningContext
        val sessionEvents = history.events.filter { it.timestampMs >= session.startedAtMs }
        val recentFeedbackScore = sessionEvents.takeLast(5).fold(0) { score, event ->
            score + when (event.type) {
                RadioFeedbackType.STRONG_NEGATIVE -> -2
                RadioFeedbackType.MILD_NEGATIVE -> -1
                RadioFeedbackType.POSITIVE -> 1
                RadioFeedbackType.STRONG_POSITIVE,
                RadioFeedbackType.REPLAY_POSITIVE,
                -> 2
            }
        }
        val boundaryState = when {
            session.consecutiveEarlySkips >= 2 ||
                recentFeedbackScore <= -4 ||
                sessionEvents.takeLast(3).count { it.type == RadioFeedbackType.STRONG_NEGATIVE } >= 2 -> RadioBoundaryState.RECOVERING
            context.steer?.prefersNovelty == true ||
                sessionEvents.lastOrNull()?.type in setOf(
                    RadioFeedbackType.STRONG_POSITIVE,
                    RadioFeedbackType.REPLAY_POSITIVE,
                ) -> RadioBoundaryState.EXPANDING
            else -> RadioBoundaryState.BALANCED
        }

        val waveTargets = when (boundaryState) {
            RadioBoundaryState.RECOVERING -> RadioWaveTargets(5, 1, 0)
            RadioBoundaryState.EXPANDING -> RadioWaveTargets(3, 3, 1)
            RadioBoundaryState.BALANCED -> RadioWaveTargets(4, 2, 1)
        }

        val favoriteSeeds = seedSelector.select(favorites, history, session)
        val queued = session.queuedRecommendations
        return RadioRecommendationRequest(
            nowMs = history.evaluatedAtMs,
            boundaryState = boundaryState,
            waveTargets = waveTargets,
            rawCandidateLimit = 16,
            favoriteSeeds = favoriteSeeds,
            positiveTrackIds = history.positiveTrackIds + session.favoritedTrackIds,
            negativeTrackIds = history.negativeTrackIds,
            avoidTrackIds = queued.map { it.track.id }.toSet() + session.unavailableTrackIds +
                session.skippedTrackIds + session.playedTrackIds + session.discardedTrackIds,
            avoidArtistKeys = history.recentArtistKeys.take(3).toSet(),
            positiveArtistKeys = history.positiveArtistKeys,
            negativeArtistKeys = history.negativeArtistKeys,
            avoidTrackKeys = queued.map { it.track.radioStableTrackKey() }.toSet(),
            tasteProfile = history.tasteProfile,
            sessionFeedback = sessionEvents.takeLast(12),
            context = context,
            similarSeeds = buildSimilarSeeds(context, favorites, favoriteSeeds, session),
            rejectedArtistKeys = session.rejectedArtistKeys + context.coldArtistKeys,
            consecutiveEarlySkips = session.consecutiveEarlySkips,
            sessionPlayedCount = session.playedTrackIds.size,
            favoriteKeys = favorites.mapTo(hashSetOf()) { it.radioBaseTrackKey() },
            favoriteSample = sampleFavorites(favorites, favoriteSeeds),
        )
    }

    /**
     * 相似检索种子：最近听完且属于网易曲库的歌最能代表「此刻」，其次是收藏种子。
     * 被本次连续早跳的歌手不作为种子。
     */
    private fun buildSimilarSeeds(
        context: RadioListeningContext,
        favorites: List<Track>,
        favoriteSeeds: List<Track>,
        session: RadioSessionState,
    ): List<Track> {
        val favoritesByKey = favorites.associateBy { it.radioBaseTrackKey() }
        val rejected = session.rejectedArtistKeys + context.coldArtistKeys
        val recent = context.recentCompletions.asSequence()
            .filter { it.artistKey !in rejected }
            .mapNotNull { completion ->
                favoritesByKey[completion.key]
                    ?: context.trackIdsByKey[completion.key]?.let { id ->
                        val source = if (id.startsWith("kuwo:")) TrackSource.KUWO else TrackSource.NETEASE
                        Track(id = id, source = source, sourceId = id.substringAfter(':'), title = completion.title, artist = completion.artist)
                    }
            }
            .filter { it.source == TrackSource.NETEASE }
            .distinctBy { radioPrimaryArtistKey(it.artist) }
            .take(2)
            .toList()
        return (recent + favoriteSeeds.filter { radioPrimaryArtistKey(it.artist) !in rejected })
            .distinctBy { it.id }
            .take(3)
    }

    /** 给模型的收藏样本：最近收藏 + 本轮种子，帮助理解长期口味。 */
    private fun sampleFavorites(favorites: List<Track>, seeds: List<Track>): List<Track> =
        (seeds + favorites.take(12)).distinctBy { it.id }.take(14)
}
