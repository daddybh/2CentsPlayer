package com.twocents.player.data

/** v3 检索候选：真实曲库歌曲 + 检索来源（相似、当前兴趣歌手、诉求搜索…）。 */
data class RadioCandidate(
    val track: Track,
    val sources: Set<String>,
    val seedTitle: String = "",
    val retrievalRank: Int = 0,
    val score: Double = 0.0,
    val familiarity: String = "",
) {
    val key: String get() = track.radioStableTrackKey()
    val baseKey: String get() = track.radioBaseTrackKey()
    val artistKey: String get() = radioPrimaryArtistKey(track.artist)
}

object RadioSources {
    const val STEER = "steer"
    const val SIMILAR = "similar"
    const val SESSION_ARTIST = "session-artist"
    const val SEARCH = "search"
    const val LIKED_ARTIST = "liked-artist"
    const val HOT = "hot"
    const val MODEL = "model"

    fun label(source: String): String = when (source) {
        STEER -> "诉求搜索"
        SIMILAR -> "相似"
        SESSION_ARTIST -> "正在听的歌手"
        SEARCH -> "最近搜索"
        LIKED_ARTIST -> "常听歌手"
        HOT -> "热榜"
        MODEL -> "模型补充"
        else -> source
    }
}

/**
 * 本地硬约束 + 启发式排序。模型不可用时它就是最终排序；模型可用时它负责把 100+ 首压缩到
 * 最值得让模型看的 ~40 首，并对模型结果做最终约束。
 */
class RadioCandidateRanker {
    fun filter(candidates: List<RadioCandidate>, request: RadioRecommendationRequest): List<RadioCandidate> {
        val context = request.context
        val blockedKeys = context.blockedKeys + request.avoidTrackKeys
        val blockedIds = request.negativeTrackIds + request.avoidTrackIds
        val rejectedArtists = request.rejectedArtistKeys
        val steerQuery = context.steer?.searchQuery.orEmpty()
        return candidates.asSequence()
            .filter { it.track.title.isNotBlank() && it.track.artist.isNotBlank() }
            .filterNot { it.track.id in blockedIds }
            .filterNot { it.baseKey in blockedKeys || it.key in blockedKeys }
            .filterNot { it.artistKey in rejectedArtists }
            .filterNot { it.track.durationMs in 1 until MIN_DURATION_MS }
            .filterNot { isLikelyNoise(it.track.title) }
            // 内容农场常把搜索词原样写进歌名（如「轻音乐 放松（古筝静心纯音乐）」）。
            .filterNot { steerQuery.isNotBlank() && it.track.title.contains(steerQuery, ignoreCase = true) }
            .toList()
    }

    fun rank(candidates: List<RadioCandidate>, request: RadioRecommendationRequest): List<RadioCandidate> {
        val context = request.context
        val steer = context.steer
        val hotArtists = context.hotArtistKeys
        val knownArtists = request.tasteProfile.artists.associateBy { it.key }
        val favoriteArtists = request.favoriteSample.mapTo(hashSetOf()) { radioPrimaryArtistKey(it.artist) }
        val prefersNovelty = steer?.prefersNovelty == true || request.boundaryState == RadioBoundaryState.EXPANDING
        val merged = filter(candidates, request)
            .groupBy { it.baseKey }
            .map { (_, duplicates) ->
                val first = duplicates.minBy { it.retrievalRank }
                first.copy(
                    sources = duplicates.flatMapTo(linkedSetOf()) { it.sources },
                    seedTitle = duplicates.firstNotNullOfOrNull { it.seedTitle.ifBlank { null } }.orEmpty(),
                )
            }
        return merged.map { candidate ->
            val sourcePrior = candidate.sources.maxOfOrNull { sourcePrior(it, steer != null) } ?: 0.0
            val multiSource = (candidate.sources.size - 1).coerceAtLeast(0) * 8.0
            val preference = request.tasteProfile.preferenceFor(candidate.track, request.nowMs)
            val artistStat = knownArtists[candidate.artistKey]
            val artistNet = artistStat?.let { (it.positiveScore - it.negativeScore).coerceIn(-10, 10) * 1.5 } ?: 0.0
            val hotArtistBonus = when (val index = hotArtists.indexOf(candidate.artistKey)) {
                -1 -> 0.0
                else -> 14.0 - index * 3
            }
            val negativeArtist = if (candidate.artistKey in request.negativeArtistKeys) 25.0 else 0.0
            val isKnownArtist = artistStat != null || candidate.artistKey in favoriteArtists
            val novelty = if (prefersNovelty && !isKnownArtist) 12.0 else 0.0
            val familiarArtistPenalty = if (prefersNovelty && isKnownArtist) 6.0 else 0.0
            val recentPlays = context.playCountsByKey[candidate.baseKey] ?: 0
            val overplayed = recentPlays * 6.0
            val rankPenalty = candidate.retrievalRank.coerceAtMost(30) * 0.4
            val score = sourcePrior + multiSource + artistNet + hotArtistBonus + novelty +
                preference.affinity * 0.4 + preference.intent * 0.5 - preference.fatigue * 0.5 -
                negativeArtist - familiarArtistPenalty - overplayed - rankPenalty
            candidate.copy(
                score = score,
                familiarity = when {
                    candidate.baseKey in request.favoriteKeys -> "收藏"
                    recentPlays > 0 || preference.affinity > 0 -> "听过"
                    isKnownArtist -> "熟悉歌手"
                    else -> "新歌手"
                },
            )
        }.sortedWith(compareByDescending<RadioCandidate> { it.score }.thenBy { it.retrievalRank }.thenBy { it.key })
    }

    /** 给模型看的候选：按分数取前 N，同歌手最多 [perArtist] 首，保证模型有真正可选的多样性。 */
    fun shortlist(ranked: List<RadioCandidate>, limit: Int = PROMPT_POOL_SIZE, perArtist: Int = 4): List<RadioCandidate> {
        val counts = mutableMapOf<String, Int>()
        val result = mutableListOf<RadioCandidate>()
        for (candidate in ranked) {
            val count = counts[candidate.artistKey] ?: 0
            if (count >= perArtist) continue
            counts[candidate.artistKey] = count + 1
            result += candidate
            if (result.size >= limit) break
        }
        return result
    }

    /**
     * 按给定顺序组成一批：同一批同歌手最多 2 首，且不与上一首（含已在队列的最后一首）相邻。
     * 约束无法满足时按原顺序补足，绝不为多样性丢掉整批。
     */
    fun compose(
        ordered: List<RadioCandidate>,
        existingQueue: List<AiRecommendedTrack>,
        maxCount: Int,
        perArtist: Int = 2,
    ): List<RadioCandidate> {
        val existingKeys = existingQueue.mapTo(hashSetOf()) { it.track.radioStableTrackKey() }
        val existingIds = existingQueue.mapTo(hashSetOf()) { it.track.id }
        val pool = ordered.asSequence()
            .filterNot { it.track.id in existingIds || it.key in existingKeys }
            .distinctBy { it.key }
            .toMutableList()
        val selected = mutableListOf<RadioCandidate>()
        var lastArtist = existingQueue.lastOrNull()?.track?.artist?.let(::radioPrimaryArtistKey)
        val counts = mutableMapOf<String, Int>()
        while (selected.size < maxCount && pool.isNotEmpty()) {
            val next = pool.firstOrNull { (counts[it.artistKey] ?: 0) < perArtist && it.artistKey != lastArtist }
                ?: pool.firstOrNull { (counts[it.artistKey] ?: 0) < perArtist }
                ?: break
            pool.remove(next)
            selected += next
            counts[next.artistKey] = (counts[next.artistKey] ?: 0) + 1
            lastArtist = next.artistKey
        }
        return selected
    }

    private fun sourcePrior(source: String, hasSteer: Boolean): Double = when (source) {
        RadioSources.STEER -> 40.0
        RadioSources.SIMILAR -> if (hasSteer) 22.0 else 32.0
        RadioSources.SESSION_ARTIST -> if (hasSteer) 18.0 else 28.0
        RadioSources.SEARCH -> 20.0
        RadioSources.LIKED_ARTIST -> if (hasSteer) 10.0 else 18.0
        RadioSources.MODEL -> 30.0
        RadioSources.HOT -> 4.0
        else -> 0.0
    }

    private fun isLikelyNoise(title: String): Boolean {
        val lower = title.lowercase()
        return NOISE_MARKERS.any { lower.contains(it) }
    }

    companion object {
        const val PROMPT_POOL_SIZE = 40
        const val MIN_DURATION_MS = 60_000L
        private val NOISE_MARKERS = listOf("dj版", "dj 版", "铃声", "伴奏", "(片段", "（片段", "试听", "0.8x", "1.2x", "降调", "升调", "demo", "助眠", "白噪音", "胎教", "冥想音乐", "抖音")
    }
}
