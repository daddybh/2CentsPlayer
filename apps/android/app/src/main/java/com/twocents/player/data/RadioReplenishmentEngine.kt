package com.twocents.player.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class RadioReplenishmentResult(
    val appendedRecommendations: List<AiRecommendedTrack>,
    val suggestionCount: Int,
    val updatedSession: RadioSessionState,
    val exposedSeedIds: List<String> = emptyList(),
)

class RadioReplenishmentEngine(
    private val candidateSource: RadioCandidateSource,
    private val trackLookup: RadioTrackLookup,
    private val fastCandidateSource: RadioCandidateSource? = null,
    private val planner: RadioRecommendationPlanner = RadioRecommendationPlanner(),
    private val composer: RadioQueueComposer = RadioQueueComposer(),
    private val scorer: RadioCandidateScorer = RadioCandidateScorer(),
    private val logger: RadioDiagnosticLogger = NoOpRadioDiagnosticLogger,
    /**
     * true  = DeepSeek(AI) 优先：第 0 轮先调 AI，产出不足再回退快速源；
     * false = 原策略：快速源优先，AI 兜底。
     */
    private val aiFirst: Boolean = false,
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
        val replenishStart = System.currentTimeMillis()
        logger.debug("═══ replenish START ═══ minAppend=$minimumRequiredAppend, hasFastSource=${fastCandidateSource != null}, hasAi=${settings.isComplete}")
        var attempts = 0
        var aiRequestCount = 0
        var workingSession = session
        var suggestionCount = 0
        var appended = emptyList<RadioResolvedCandidate>()
        val exposedSeedIds = mutableListOf<String>()
        val maximumAppend = maxOf(MAX_APPEND_PER_REPLENISH, minimumRequiredAppend)

        while (attempts < MAX_ATTEMPTS && appended.size < minimumRequiredAppend) {
            currentCoroutineContext().ensureActive()
            val attemptStart = System.currentTimeMillis()
            logger.debug("--- attempt #$attempts START ---")
            val planningSession = workingSession.copy(
                queuedRecommendations = workingSession.queuedRecommendations + appended.map { it.recommendation },
            )
            val plannedRequest = planner.buildRequest(favorites, history, planningSession)
            val request = if (attempts > 0) {
                plannedRequest.copy(
                    boundaryState = RadioBoundaryState.RECOVERING,
                    waveTargets = RadioWaveTargets(5, 1, 0),
                )
            } else {
                requestTransform(plannedRequest)
            }
            val selectedSeedIds = request.favoriteSeeds.map(Track::id)
            selectedSeedIds.forEach { seedId ->
                exposedSeedIds.remove(seedId)
                exposedSeedIds += seedId
            }
            workingSession = workingSession.copy(
                boundaryState = request.boundaryState,
                statusLabel = request.boundaryState.statusLabel(),
                usedSeedIds = workingSession.usedSeedIds + selectedSeedIds,
                recentSeedIds = updateRecentSeedIds(
                    existing = workingSession.recentSeedIds
                        .ifEmpty { workingSession.usedSeedIds.toList() },
                    exposed = selectedSeedIds,
                ),
            )
            logger.debug(
                "  [种子] " + request.favoriteSeeds.joinToString(" | ") { seed ->
                    "${seed.title} - ${seed.artist} (${seed.id})"
                }.ifBlank { "无可用种子" },
            )

            val fastAttemptLimit = if (settings.isComplete) {
                1
            } else {
                MAX_ATTEMPTS
            }
            // aiFirst 时：第 0 轮让给 AI，第 1 轮起改用快速源（AI 无产出时的兜底）。
            val useFastSource = fastCandidateSource != null && when {
                preferFastStart -> attempts == 0 || !settings.isComplete || aiRequestCount >= MAX_AI_REQUESTS_PER_REPLENISH
                aiFirst && settings.isComplete -> attempts > 0
                else -> attempts < fastAttemptLimit
            }

            val candidateStart = System.currentTimeMillis()
            val suggestions = if (useFastSource) {
                logger.debug("  [候选] 尝试快速源...")
                val fastStart = System.currentTimeMillis()
                val fastResult = try {
                    fastCandidateSource!!.requestRadioCandidates(settings, request)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    logger.debug("  [候选] 快速源失败: ${error.message}")
                    emptyList()
                }
                val fastMs = System.currentTimeMillis() - fastStart
                logger.debug("  [候选] 快速源返回 ${fastResult.size} 条 (${fastMs}ms)")
                fastResult
            } else if (!settings.isComplete || aiRequestCount >= MAX_AI_REQUESTS_PER_REPLENISH) {
                emptyList()
            } else {
                logger.debug("  [候选] 使用 AI 源 (attempt=$attempts)...")
                val aiStart = System.currentTimeMillis()
                aiRequestCount += 1
                val result = try {
                    candidateSource.requestRadioCandidates(settings, request)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    logger.debug("  [候选] AI 源失败: ${error.message}")
                    emptyList()
                }
                val aiMs = System.currentTimeMillis() - aiStart
                logger.debug("  [候选] AI 源返回 ${result.size} 条 (${aiMs}ms)")
                result
            }
            val candidateMs = System.currentTimeMillis() - candidateStart
            logger.debug("  [候选] 总耗时 ${candidateMs}ms, 共 ${suggestions.size} 条建议")
            suggestionCount += suggestions.size

            val existingQueue = workingSession.queuedRecommendations + appended.map { it.recommendation }
            val resolveStart = System.currentTimeMillis()
            val newlyAppended = if (minimumRequiredAppend <= 1) {
                logger.debug("  [解析] 快速启动模式 (min=1)")
                resolveFastStartCandidates(
                    suggestions = suggestions,
                    request = request,
                    existingQueue = existingQueue,
                    boundaryState = workingSession.boundaryState,
                )
            } else {
                logger.debug("  [解析] 批量匹配模式 (${suggestions.size} 条)")
                val matchStart = System.currentTimeMillis()
                val matchedCandidates = coroutineScope {
                    suggestions.mapIndexed { sourceRank, suggestion ->
                        async(Dispatchers.IO) {
                            val matchedTrack = suggestion.resolvedTrack ?: trackLookup.findBestMatchTrack(
                                title = suggestion.title,
                                artist = suggestion.artist,
                            ) ?: return@async null

                            RadioResolvedCandidate(
                                recommendation = AiRecommendedTrack(
                                    track = matchedTrack,
                                    reason = suggestion.reason,
                                ),
                                bucket = suggestion.bucket,
                                matchedSeedIds = suggestion.matchedSeedIds,
                                retrievalSources = suggestion.retrievalSources,
                                sourceRank = sourceRank,
                            )
                        }
                    }.awaitAll().filterNotNull()
                }
                val matchMs = System.currentTimeMillis() - matchStart
                logger.debug("  [解析] 匹配到 ${matchedCandidates.size} 首 (${matchMs}ms), 跳过播放地址解析（延迟到播放时）")

                composer.compose(
                    existingQueue = existingQueue,
                    candidates = scorer.score(matchedCandidates, request),
                    boundaryState = workingSession.boundaryState,
                )
            }
            val resolveMs = System.currentTimeMillis() - resolveStart
            val attemptMs = System.currentTimeMillis() - attemptStart
            logger.debug("--- attempt #$attempts END --- 新增 ${newlyAppended.size} 首, 解析 ${resolveMs}ms, 本轮总计 ${attemptMs}ms")
            val accepted = newlyAppended.take(
                (maximumAppend - appended.size).coerceAtLeast(0),
            )
            accepted.forEach { candidate ->
                val seedLabels = request.favoriteSeeds
                    .filter { it.id in candidate.matchedSeedIds }
                    .joinToString("/") { it.title }
                    .ifBlank { "-" }
                logger.debug(
                    "  [入队] ${candidate.recommendation.track.title} - " +
                        "${candidate.recommendation.track.artist} | " +
                        "score=${candidate.score}, bucket=${candidate.bucket}, " +
                        "seeds=$seedLabels, " +
                        "sources=${candidate.retrievalSources.joinToString("/").ifBlank { "-" }}",
                )
            }
            appended = appended + accepted

            if (appended.size >= minimumRequiredAppend) {
                break
            }

            val nextAttempt = attempts + 1
            val canRetryFastSource = fastCandidateSource != null && if (aiFirst && settings.isComplete) {
                nextAttempt < MAX_ATTEMPTS
            } else {
                nextAttempt < fastAttemptLimit
            }
            val canTryAiSource = settings.isComplete &&
                aiRequestCount < MAX_AI_REQUESTS_PER_REPLENISH &&
                nextAttempt < MAX_ATTEMPTS
            workingSession = workingSession.copy(
                boundaryState = RadioBoundaryState.RECOVERING,
                statusLabel = RadioBoundaryState.RECOVERING.statusLabel(),
                consecutiveLowYieldCount = workingSession.consecutiveLowYieldCount + 1,
            )
            if (!canRetryFastSource && !canTryAiSource) {
                break
            }
            attempts += 1
        }

        val totalMs = System.currentTimeMillis() - replenishStart
        logger.debug("═══ replenish END ═══ appended=${appended.size}, suggestions=$suggestionCount, attempts=${attempts+1}, aiRequests=$aiRequestCount, 总耗时 ${totalMs}ms")

        val nextQueue = workingSession.queuedRecommendations + appended.map { it.recommendation }

        return RadioReplenishmentResult(
            appendedRecommendations = appended.map { it.recommendation },
            suggestionCount = suggestionCount,
            updatedSession = workingSession.copy(
                queuedRecommendations = nextQueue,
                statusLabel = if (
                    appended.isEmpty() &&
                    workingSession.statusLabel == RadioBoundaryState.RECOVERING.statusLabel()
                ) {
                    RadioBoundaryState.RECOVERING.statusLabel()
                } else {
                    workingSession.statusLabel
                },
            ),
            exposedSeedIds = exposedSeedIds,
        )
    }

    private fun updateRecentSeedIds(
        existing: List<String>,
        exposed: List<String>,
    ): List<String> {
        if (exposed.isEmpty()) return existing.takeLast(MAX_RECENT_SEEDS)
        val exposedSet = exposed.toSet()
        return (existing.filterNot { it in exposedSet } + exposed)
            .takeLast(MAX_RECENT_SEEDS)
    }

    private fun RadioBoundaryState.statusLabel(): String {
        return when (this) {
            RadioBoundaryState.BALANCED -> "探索中"
            RadioBoundaryState.EXPANDING -> "正在扩圈"
            RadioBoundaryState.RECOVERING -> "回到熟悉区"
        }
    }

    private suspend fun resolveFastStartCandidates(
        suggestions: List<AiSuggestedTrack>,
        request: RadioRecommendationRequest,
        existingQueue: List<AiRecommendedTrack>,
        boundaryState: RadioBoundaryState,
    ): List<RadioResolvedCandidate> {
        val matchedCandidates = coroutineScope {
            suggestions.mapIndexed { sourceRank, suggestion ->
                async(Dispatchers.IO) {
                    val matchedTrack = suggestion.resolvedTrack ?: trackLookup.findBestMatchTrack(
                        title = suggestion.title,
                        artist = suggestion.artist,
                    ) ?: return@async null

                    RadioResolvedCandidate(
                        recommendation = AiRecommendedTrack(
                            track = matchedTrack,
                            reason = suggestion.reason,
                        ),
                        bucket = suggestion.bucket,
                        matchedSeedIds = suggestion.matchedSeedIds,
                        retrievalSources = suggestion.retrievalSources,
                        sourceRank = sourceRank,
                    )
                }
            }.awaitAll().filterNotNull()
        }
        val rankedCandidates = scorer.score(matchedCandidates, request)
        val selected = composer.compose(
            existingQueue = existingQueue,
            candidates = rankedCandidates,
            boundaryState = boundaryState,
        )
        val firstSelected = selected.firstOrNull() ?: return emptyList()

        val selectedTrack = firstSelected.recommendation.track
        logger.debug(
            "  [快速启动] 比较 ${rankedCandidates.size} 首后选择: " +
                "${selectedTrack.title} - ${selectedTrack.artist}, score=${firstSelected.score}, " +
                "sourceRank=${firstSelected.sourceRank}, hasUrl=${selectedTrack.audioUrl.isNotBlank()}, " +
                "保留候选=${selected.size}",
        )
        return selected
    }

    companion object {
        const val MAX_ATTEMPTS: Int = 3
        const val MAX_AI_REQUESTS_PER_REPLENISH: Int = 1
        const val MIN_SAFE_APPEND: Int = 4
        private const val MAX_APPEND_PER_REPLENISH: Int = 6
        private const val MAX_RECENT_SEEDS: Int = 9
    }
}
