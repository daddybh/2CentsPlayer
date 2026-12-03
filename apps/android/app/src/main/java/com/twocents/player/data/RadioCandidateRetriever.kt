package com.twocents.player.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v3 检索：围绕「此刻」并行召回，而不是只围绕长期常听歌手。
 *
 * 召回路（全部并行、各自超时，任何一路失败不影响其他路）：
 * - 诉求搜索：用户明确说想听什么（预设或自定义）；
 * - 相似：最近完整听完的歌 / 收藏种子的网易相似歌曲；
 * - 正在听的歌手：最近 3 小时多次听完的歌手的热门歌曲；
 * - 最近搜索：6 小时内的搜索词；
 * - 常听歌手：长期画像轮换 2 位；
 * - 热榜：少量兜底。
 */
class RadioCandidateRetriever(
    private val searchTool: AiSearchTool? = null,
    private val similarSource: RadioCandidateSource? = null,
    private val artistTracksProvider: suspend (String) -> List<Track> = { emptyList() },
    private val hotSongsProvider: suspend (Int) -> List<Track> = { emptyList() },
    private val logger: RadioDiagnosticLogger = NoOpRadioDiagnosticLogger,
    private val sourceTimeoutMs: Long = SOURCE_TIMEOUT_MS,
) {
    suspend fun retrieve(settings: AiServiceConfig, request: RadioRecommendationRequest): List<RadioCandidate> = coroutineScope {
        val context = request.context
        val steerQuery = context.steer?.searchQuery.orEmpty()
        val rejected = request.rejectedArtistKeys
        val hotArtistNames = context.hotArtistKeys
            .filter { it !in rejected }
            .mapNotNull { key -> context.recentCompletions.firstOrNull { it.artistKey == key }?.artist?.primaryArtistName() }
            .take(2)
        val searchQueries = context.recentSearches.filter { !it.equals(steerQuery, true) }.take(1)
        val likedArtists = likedArtistNames(request, exclude = hotArtistNames.map { it.lowercase() }.toSet() + rejected)

        val jobs = buildList {
            if (steerQuery.isNotBlank()) add(source(RadioSources.STEER) { search(steerQuery, 24) })
            if (similarSource != null && request.similarSeeds.isNotEmpty()) add(source(RadioSources.SIMILAR) { similar(settings, request) })
            hotArtistNames.forEach { name -> add(source(RadioSources.SESSION_ARTIST) { artistTracks(name, 12) }) }
            searchQueries.forEach { query ->
                add(source(RadioSources.SEARCH) { search(query, 12) + artistTracks(query, 10) })
            }
            likedArtists.forEach { name -> add(source(RadioSources.LIKED_ARTIST) { artistTracks(name, 10) }) }
            add(source(RadioSources.HOT) { hot(if (steerQuery.isBlank()) 24 else 8) })
        }.map { job -> async(Dispatchers.IO) { job() } }

        val results = jobs.awaitAll()
        results.forEach { (name, items, ms) -> logger.debug("  [召回] $name: ${items.size} 首 (${ms}ms)") }
        results.flatMap { it.second }
    }

    /** 包装一路召回：超时/异常降级为空，并把结果统一标记为该路来源。 */
    private fun source(
        name: String,
        block: suspend () -> List<RadioCandidate>,
    ): suspend () -> Triple<String, List<RadioCandidate>, Long> = {
        val start = System.currentTimeMillis()
        val items = withTimeoutOrNull(sourceTimeoutMs) { runCatching { block() }.getOrDefault(emptyList()) }.orEmpty()
            .map { it.copy(sources = setOf(name)) }
        Triple(name, items, System.currentTimeMillis() - start)
    }

    private suspend fun search(query: String, limit: Int): List<RadioCandidate> {
        val tool = searchTool ?: return emptyList()
        val result = tool.search(query, limit)
        return result.candidates.mapIndexedNotNull { index, candidate ->
            result.trackByCandidateId[candidate.candidateId]?.let { track ->
                RadioCandidate(track, emptySet(), retrievalRank = index)
            }
        }
    }

    private suspend fun artistTracks(name: String, limit: Int): List<RadioCandidate> =
        artistTracksProvider(name).take(limit).mapIndexed { index, track ->
            RadioCandidate(track, emptySet(), retrievalRank = index)
        }

    private suspend fun hot(limit: Int): List<RadioCandidate> =
        hotSongsProvider(limit).take(limit).mapIndexed { index, track ->
            RadioCandidate(track, emptySet(), retrievalRank = index)
        }

    private suspend fun similar(settings: AiServiceConfig, request: RadioRecommendationRequest): List<RadioCandidate> {
        val source = similarSource ?: return emptyList()
        val seedsById = request.similarSeeds.associateBy { it.id }
        val suggestions = source.requestRadioCandidates(
            settings,
            request.copy(favoriteSeeds = request.similarSeeds, rawCandidateLimit = 36),
        )
        return suggestions.mapIndexedNotNull { index, suggestion ->
            val track = suggestion.resolvedTrack ?: return@mapIndexedNotNull null
            val seedTitle = suggestion.matchedSeedIds.firstNotNullOfOrNull { seedsById[it]?.title }.orEmpty()
            RadioCandidate(track, emptySet(), seedTitle = seedTitle, retrievalRank = index)
        }
    }

    private fun likedArtistNames(request: RadioRecommendationRequest, exclude: Set<String>): List<String> {
        val pool = request.tasteProfile.artists.asSequence()
            .filter { it.name.isNotBlank() && it.positiveScore > it.negativeScore }
            .sortedWith(compareByDescending<TasteArtistStat> { it.positiveScore - it.negativeScore }.thenByDescending { it.lastUpdatedMs })
            .map { it.name.primaryArtistName() }
            .filter { it.isNotBlank() && it.lowercase() !in exclude }
            .distinct()
            .take(12)
            .toList()
            .ifEmpty {
                request.favoriteSample.map { it.artist.primaryArtistName() }
                    .filter { it.isNotBlank() && it.lowercase() !in exclude }
                    .distinct()
            }
        if (pool.isEmpty()) return emptyList()
        // 每 15 分钟轮换一次，避免长期总是同两位歌手。
        val offset = ((request.nowMs / ROTATION_MS) % pool.size).toInt()
        return (pool.drop(offset) + pool.take(offset)).take(2)
    }

    private fun String.primaryArtistName(): String = split(',', '、', '/', '&', '，').firstOrNull().orEmpty().trim()

    companion object {
        const val SOURCE_TIMEOUT_MS = 6_000L
        private const val ROTATION_MS = 15L * 60L * 1000L
    }
}
