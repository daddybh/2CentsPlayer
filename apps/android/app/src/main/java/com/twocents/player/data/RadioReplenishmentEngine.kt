package com.twocents.player.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

data class RadioReplenishmentResult(
    val appendedRecommendations: List<AiRecommendedTrack>,
    val suggestionCount: Int,
    val updatedSession: RadioSessionState,
    val exposedSeedIds: List<String> = emptyList(),
)

/**
 * 电台 v3 补歌流程（每轮最多 1 次模型调用）：
 *
 * 1. 规划：此刻上下文（跨来源最近收听、早跳、搜索、明确诉求）+ 本次电台反应；
 * 2. 召回：围绕此刻多路并行召回真实曲库歌曲；
 * 3. 本地约束与预排序：去掉近期听过/跳过/放不了/被排斥歌手，压缩到 ~40 首；
 * 4. DJ 模型：一次调用理解诉求并排出播放顺序（可补 ≤3 首池外歌，需搜索确认）；
 * 5. 组批：同批同歌手 ≤2 且不相邻；模型失败/超时/未配置时直接用本地排序。
 *
 * 首播（preferFastStart）不等模型：本地排序立即给出前 2 首，随后由预取触发模型补歌。
 */
class RadioReplenishmentEngine(
    private val retriever: RadioCandidateRetriever,
    private val trackLookup: RadioTrackLookup,
    private val dj: RadioDj? = null,
    private val planner: RadioRecommendationPlanner = RadioRecommendationPlanner(),
    private val ranker: RadioCandidateRanker = RadioCandidateRanker(),
    private val logger: RadioDiagnosticLogger = NoOpRadioDiagnosticLogger,
) {
    suspend fun replenish(
        settings: AiServiceConfig,
        favorites: List<Track>,
        history: RadioHistorySnapshot,
        session: RadioSessionState,
        minimumRequiredAppend: Int = MIN_SAFE_APPEND,
        preferFastStart: Boolean = false,
        requestTransform: (RadioRecommendationRequest) -> RadioRecommendationRequest = { it },
    ): RadioReplenishmentResult {
        val start = System.currentTimeMillis()
        val request = requestTransform(planner.buildRequest(favorites, history, session))
        val context = request.context
        logger.debug(
            "═══ replenish v3 START ═══ steer=${context.steer?.label ?: "-"}, boundary=${request.boundaryState}, " +
                "earlySkips=${request.consecutiveEarlySkips}, hotArtists=${context.hotArtistKeys}, " +
                "rejected=${request.rejectedArtistKeys}, blocked=${context.blockedKeys.size}",
        )

        val pool = retriever.retrieve(settings, request)
        val ranked = ranker.rank(pool, request)
        val retrieveMs = System.currentTimeMillis() - start
        logger.debug("  [召回] 原始 ${pool.size} 首 → 约束后 ${ranked.size} 首 (${retrieveMs}ms)")

        val fastStart = preferFastStart || minimumRequiredAppend <= 1
        val batchSize = if (fastStart) START_BATCH else maxOf(BATCH_SIZE, minimumRequiredAppend)
        val existingQueue = session.queuedRecommendations
        val useModel = !fastStart && dj != null && settings.isComplete
        var intent = ""
        var suggestionCount = ranked.size
        val ordered: List<Pair<RadioCandidate, String>> = if (useModel) {
            val modelStart = System.currentTimeMillis()
            val outcome = runCatching { pickWithModel(settings, request, ranked, batchSize) }
                .onFailure { if (it is CancellationException) throw it }
            val modelMs = System.currentTimeMillis() - modelStart
            outcome.getOrNull()?.let { (result, picks) ->
                intent = result.intent
                suggestionCount = result.picks.size
                logger.debug("  [DJ] intent=「${result.intent}」 picks=${result.picks.size} 有效=${picks.size} (${modelMs}ms)")
                val pickedKeys = picks.mapTo(hashSetOf()) { it.first.key }
                picks + ranked.filterNot { it.key in pickedKeys }.map { it to localReason(it, request) }
            } ?: run {
                logger.debug("  [DJ] 失败，使用本地排序: ${outcome.exceptionOrNull()?.message} (${modelMs}ms)")
                ranked.map { it to localReason(it, request) }
            }
        } else {
            ranked.map { it to localReason(it, request) }
        }

        val reasonsByKey = ordered.associate { it.first.key to it.second }
        val selected = ranker.compose(ordered.map { it.first }, existingQueue, batchSize)
        val appended = selected.map { candidate ->
            AiRecommendedTrack(track = candidate.track, reason = reasonsByKey[candidate.key].orEmpty())
        }
        selected.forEach { candidate ->
            logger.debug(
                "  [入队] ${candidate.track.title} - ${candidate.track.artist} | score=${"%.1f".format(candidate.score)}, " +
                    "sources=${candidate.sources.joinToString("/")}, ${candidate.familiarity}",
            )
        }

        val steer = context.steer
        val intentLabel = intent.ifBlank { session.intentLabel }
        val statusLabel = when {
            intent.isNotBlank() -> intent
            steer != null -> "按「${steer.label}」挑选"
            request.boundaryState == RadioBoundaryState.RECOVERING -> "换个方向试试"
            session.intentLabel.isNotBlank() -> session.intentLabel
            else -> request.boundaryState.statusLabel()
        }
        val seedIds = request.favoriteSeeds.map(Track::id)
        val updatedSession = session.copy(
            queuedRecommendations = existingQueue + appended,
            boundaryState = request.boundaryState,
            statusLabel = statusLabel,
            intentLabel = intentLabel,
            usedSeedIds = session.usedSeedIds + seedIds,
            recentSeedIds = (session.recentSeedIds.filterNot { it in seedIds } + seedIds).takeLast(MAX_RECENT_SEEDS),
            consecutiveLowYieldCount = if (appended.isEmpty()) session.consecutiveLowYieldCount + 1 else 0,
        )
        logger.debug("═══ replenish v3 END ═══ appended=${appended.size}, 总耗时 ${System.currentTimeMillis() - start}ms")
        return RadioReplenishmentResult(
            appendedRecommendations = appended,
            suggestionCount = suggestionCount,
            updatedSession = updatedSession,
            exposedSeedIds = seedIds,
        )
    }

    private suspend fun pickWithModel(
        settings: AiServiceConfig,
        request: RadioRecommendationRequest,
        ranked: List<RadioCandidate>,
        batchSize: Int,
    ): Pair<RadioDjResult, List<Pair<RadioCandidate, String>>> {
        val model = dj ?: error("no dj")
        val shortlist = ranker.shortlist(ranked)
        val maxOutOfPool = RadioDjPrompt.maxOutOfPool(request)
        val system = RadioDjPrompt.system(batchSize + PICK_HEADROOM, maxOutOfPool)
        val user = RadioDjPrompt.user(request, shortlist)
        logger.debug("  [DJ] 候选 ${shortlist.size} 首, prompt ${system.length + user.length} 字")
        val result = withContext(Dispatchers.IO) { model.pick(settings, system, user) }

        val outOfPool = result.picks.filter { it.isOutOfPool }.take(maxOutOfPool)
        val resolved = coroutineScope {
            outOfPool.map { pick ->
                async(Dispatchers.IO) { pick to runCatching { resolveOutOfPool(pick) }.getOrNull() }
            }.awaitAll()
        }.toMap()
        val picks = result.picks.mapNotNull { pick ->
            if (pick.isOutOfPool) {
                val track = resolved[pick] ?: return@mapNotNull null
                val candidate = RadioCandidate(track, setOf(RadioSources.MODEL), familiarity = "模型补充")
                ranker.filter(listOf(candidate), request).firstOrNull()?.let { it to pick.reason }
            } else {
                val index = RadioDjPrompt.candidateIndex(pick.candidateId) ?: return@mapNotNull null
                shortlist.getOrNull(index)?.let { it to pick.reason.ifBlank { localReason(it, request) } }
            }
        }.distinctBy { it.first.key }
        return result to picks
    }

    private suspend fun resolveOutOfPool(pick: RadioDjPick): Track? {
        val track = trackLookup.findBestMatchTrack(pick.title, pick.artist) ?: return null
        val wantedTitle = pick.title.normalizedForMatch()
        val gotTitle = track.title.normalizedForMatch()
        val titleMatches = wantedTitle.isNotBlank() && (gotTitle == wantedTitle || gotTitle.startsWith(wantedTitle))
        val wantedArtist = radioPrimaryArtistKey(pick.artist).normalizedForMatch()
        val artistMatches = wantedArtist.isBlank() || track.artist.normalizedForMatch().contains(wantedArtist)
        return track.takeIf { titleMatches && artistMatches }
    }

    private fun localReason(candidate: RadioCandidate, request: RadioRecommendationRequest): String {
        val steer = request.context.steer
        return when {
            RadioSources.STEER in candidate.sources && steer != null -> "符合「${steer.label}」"
            RadioSources.SIMILAR in candidate.sources && candidate.seedTitle.isNotBlank() -> "和《${candidate.seedTitle.take(12)}》气质相近"
            RadioSources.SESSION_ARTIST in candidate.sources -> "你最近一直在听的歌手"
            RadioSources.SEARCH in candidate.sources -> "接着你最近的搜索"
            candidate.familiarity == "新歌手" -> "相邻风格的新声音"
            RadioSources.LIKED_ARTIST in candidate.sources -> "你常听的歌手"
            else -> "为你挑的下一首"
        }
    }

    private fun String.normalizedForMatch(): String =
        lowercase().substringBefore('(').substringBefore('（').filter(Char::isLetterOrDigit)

    private fun RadioBoundaryState.statusLabel(): String = when (this) {
        RadioBoundaryState.BALANCED -> "探索中"
        RadioBoundaryState.EXPANDING -> "正在扩圈"
        RadioBoundaryState.RECOVERING -> "回到熟悉区"
    }

    companion object {
        const val MIN_SAFE_APPEND: Int = 4
        const val BATCH_SIZE: Int = 5
        const val START_BATCH: Int = 2
        private const val PICK_HEADROOM = 3
        private const val MAX_RECENT_SEEDS = 9
    }
}
