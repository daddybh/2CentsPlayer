package com.twocents.player.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class AiRecommendationRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build(),
    private val searchTool: AiSearchTool = AiSearchTool { query, limit ->
        MusicLibraryRepository().searchTracks(
            keyword = query,
            limitPerSource = limit,
        )
    },
    /**
     * 网易热门歌曲池：与用户口味画像一起提供给 DeepSeek 做相似度挑选。
     * 默认空实现，生产环境由 NeteaseHotSongsRepository 注入。
     */
    private val requestAudit: (JSONObject) -> Unit = {},
    private val enableAdjacentDiscovery: Boolean = false,
    private val artistTracksProvider: suspend (String) -> List<Track> = { emptyList() },
    private val hotSongsProvider: suspend (Int) -> List<Track> = { emptyList() },
    /** 电台挑歌对延迟敏感：超时后由本地排序兜底，不让用户干等。 */
    private val radioClient: OkHttpClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .build(),
) : RadioCandidateSource, RadioDj {
    override suspend fun pick(
        settings: AiServiceConfig,
        systemPrompt: String,
        userPrompt: String,
    ): RadioDjResult {
        if (!settings.isComplete) throw IOException("AI 配置不完整")
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPrompt))
        val root = requestChatCompletionResponse(
            settings = settings,
            messages = messages,
            httpClient = radioClient,
            extra = { body ->
                body.put("temperature", 0.7).put("max_tokens", 900)
                if (settings.isDeepSeek) body.put("response_format", JSONObject().put("type", "json_object"))
            },
        )
        val content = extractAssistantContent(root).ifBlank { throw IOException("AI 接口没有返回推荐内容。") }
        return runCatching { RadioDjPrompt.parse(content) }.getOrElse { throw IOException(it.message) }
    }

    fun requestRecommendations(
        settings: AiServiceConfig,
        favorites: List<Track>,
        skippedTracks: List<Track> = emptyList(),
        avoidTracks: List<Track> = emptyList(),
        limit: Int = 10,
    ): List<AiSuggestedTrack> {
        if (!settings.isComplete) {
            throw IOException("AI 配置不完整，请先填写接口地址、模型和 Access Key。")
        }

        val requestBody = JSONObject()
            .put("model", settings.model.trim())
            .put("stream", false)
            .put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put("content", buildSystemPrompt(limit)),
                    )
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "content",
                                buildUserPrompt(
                                    favorites = favorites,
                                    skippedTracks = skippedTracks,
                                    avoidTracks = avoidTracks,
                                    limit = limit,
                                ),
                            ),
                    ),
            )

        val request = Request.Builder()
            .url(settings.chatCompletionsUrl())
            .addHeader("Authorization", "Bearer ${settings.accessKey.trim()}")
            .post(
                requestBody
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                    .toRequestBody(JSON_MEDIA_TYPE.toMediaType()),
            )
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException(extractErrorMessage(body, response.code))
            }
            if (body.isBlank()) {
                throw IOException("AI 接口返回了空响应。")
            }

            val root = runCatching { JSONObject(body) }.getOrElse {
                throw IOException("AI 接口返回的内容不是合法 JSON。")
            }

            val content = extractAssistantContent(root)
            if (content.isBlank()) {
                throw IOException("AI 接口没有返回推荐内容。")
            }

            return parseRecommendations(content).take(limit)
        }
    }

    override suspend fun requestRadioCandidates(
        settings: AiServiceConfig,
        request: RadioRecommendationRequest,
    ): List<AiSuggestedTrack> {
        if (!settings.isComplete) {
            throw IOException("AI 配置不完整，请先填写接口地址、模型和 Access Key。")
        }

        return coroutineScope {
            // 并发拉取：网易热门池 + 基于口味画像的本地搜索候选。
            val hotPoolDeferred = async(Dispatchers.IO) { loadHotCandidatePool() }
            val searchPoolDeferred = async(Dispatchers.IO) { loadLocalSearchPool(request) }

            val searchPool = searchPoolDeferred.await()
            val hotPool = hotPoolDeferred.await()
            val blockedTrackIds = request.negativeTrackIds + request.avoidTrackIds
            val eligibleSearch = searchPool.eligibleCandidates(blockedTrackIds, request.avoidTrackKeys)
            val eligibleHot = hotPool.eligibleCandidates(blockedTrackIds, request.avoidTrackKeys)
            val combinedTrackByCandidateId = (searchPool.trackByCandidateId + hotPool.trackByCandidateId).toMutableMap()
            val initial = eligibleSearch + eligibleHot
            fun diversify(pool: List<SearchToolCandidate>): List<SearchToolCandidate> {
                val unique = pool.distinctBy { radioStableTrackKey(it.title, it.artist) }
                val groups = unique.groupBy { it.artist.split(',', '/', '&').first().trim().lowercase() }
                    .values.map { it.take(8) }
                return (0 until 8).flatMap { index -> groups.mapNotNull { it.getOrNull(index) } }.take(150)
            }
            var combinedCandidates = diversify(initial)
            if (combinedCandidates.size < 100) {
                val extraTracks = runCatching { hotSongsProvider(200) }.getOrDefault(emptyList())
                val extra = extraTracks.mapIndexed { index, track ->
                    val id = "fill_$index"
                    combinedTrackByCandidateId[id] = track
                    SearchToolCandidate(id, track.id, track.title, track.artist, track.album, "netease-hot", track.durationMs)
                }
                val eligible = CandidatePool(extra, combinedTrackByCandidateId)
                    .eligibleCandidates(blockedTrackIds, request.avoidTrackKeys)
                combinedCandidates = diversify(initial + eligible)
            }
            val eligibleCandidateIds = combinedCandidates.mapTo(hashSetOf()) { it.candidateId }

            if (combinedCandidates.isEmpty()) {
                return@coroutineScope requestDirectRecommendations(settings, request)
            }

            val selectionContent = requestChatCompletion(
                settings = settings,
                messages = JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put("content", buildRadioSelectionSystemPrompt(request)),
                    )
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", buildRadioSelectionUserPrompt(request, combinedCandidates)),
                    ),
            )

            val payload = extractJsonObject(selectionContent)?.let(::JSONObject)
                ?: throw IOException("AI 返回的推荐内容不是合法 JSON")
            val items = payload.optJSONArray("recommendations") ?: throw IOException("AI 返回缺少 recommendations")
            var discoveryCount = 0
            val slots = Semaphore(4)
            (0 until minOf(items.length(), request.rawCandidateLimit)).mapNotNull { index ->
                val item = items.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("candidateId")
                if (id.isBlank() && (!enableAdjacentDiscovery || ++discoveryCount > 4)) return@mapNotNull null
                item
            }.map { item -> async(Dispatchers.IO) { slots.withPermit {
                val id = item.optString("candidateId")
                val single = JSONObject().put("recommendations", JSONArray().put(item)).toString()
                val suggestion = if (id.isNotBlank()) {
                    if (id !in eligibleCandidateIds) return@withPermit null
                    val selected = parseToolSelectedTracks(single).firstOrNull() ?: return@withPermit null
                    val track = combinedTrackByCandidateId[id] ?: return@withPermit null
                    AiSuggestedTrack(track.title, track.artist, selected.reason, selected.bucket, track)
                } else {
                    val proposed = parseRecommendations(single).firstOrNull() ?: return@withPermit null
                    val result = runCatching { searchTool.search("${proposed.title} ${proposed.artist}", 3) }.getOrNull()
                        ?: return@withPermit null
                    val track = result.trackByCandidateId.values.firstOrNull {
                        it.title.equals(proposed.title, true) && it.artist.contains(proposed.artist, true)
                    } ?: return@withPermit null
                    if (track.id in blockedTrackIds || track.radioStableTrackKey() in request.avoidTrackKeys) return@withPermit null
                    proposed.copy(resolvedTrack = track)
                }
                suggestion.copy(retrievalSources = setOf("deepseek-ranked"))
            } } }.awaitAll().filterNotNull().distinctBy { radioStableTrackKey(it.title, it.artist) }

        }
    }

    /** 单次调用兜底：本地候选池为空时，直接让模型按口味给出歌名/歌手，再由引擎解析成真实歌曲。 */
    private fun requestDirectRecommendations(
        settings: AiServiceConfig,
        request: RadioRecommendationRequest,
    ): List<AiSuggestedTrack> {
        val content = requestChatCompletion(
            settings = settings,
            messages = JSONArray()
                .put(
                    JSONObject()
                        .put("role", "system")
                        .put("content", buildRadioSystemPrompt(request)),
                )
                .put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", buildRadioUserPrompt(request)),
                ),
        )
        return parseRecommendations(content).take(request.rawCandidateLimit)
    }

    private suspend fun loadLocalSearchPool(request: RadioRecommendationRequest): CandidatePool {
        val queries = buildLocalSearchQueries(request)
        if (queries.isEmpty()) return CandidatePool(emptyList(), emptyMap())

        val candidates = mutableListOf<SearchToolCandidate>()
        val trackByCandidateId = mutableMapOf<String, Track>()
        val seenTrackKeys = mutableSetOf<String>()
        var candidateIndex = 0

        val fetched = coroutineScope {
            val slots = Semaphore(4)
            queries.map { query -> async(Dispatchers.IO) { slots.withPermit {
                val result = runCatching { searchTool.search(query, LOCAL_SEARCH_LIMIT) }
                    .getOrElse { SearchToolResult(emptyList(), emptyMap()) }
                val tracks = runCatching { artistTracksProvider(query) }.getOrDefault(emptyList()).take(16)
                result to tracks
            } } }.awaitAll()
        }
        fetched.forEach { (result, artistTracks) ->
            artistTracks.forEach { track ->
                val key = track.radioStableTrackKey().ifBlank { track.id }
                if (seenTrackKeys.add(key)) {
                    val id = "cand_${++candidateIndex}"
                    candidates += SearchToolCandidate(id, track.id, track.title, track.artist, track.album, "artist-hot", track.durationMs)
                    trackByCandidateId[id] = track
                }
            }
            result.candidates.forEach candidateLoop@ { candidate ->
                val track = result.trackByCandidateId[candidate.candidateId] ?: return@candidateLoop
                val key = track.radioStableTrackKey().ifBlank { track.id }
                if (!seenTrackKeys.add(key)) return@candidateLoop
                candidateIndex += 1
                val candidateId = "cand_$candidateIndex"
                candidates += candidate.copy(candidateId = candidateId)
                trackByCandidateId[candidateId] = track
            }
        }
        return CandidatePool(candidates, trackByCandidateId)
    }

    /**
     * 用口味画像里偏爱的歌手拼本地搜索词（最多 2 个），不足时用收藏种子歌手补足。
     * 取代原先“再花一次 LLM 调用决定搜索词”的做法。
     */
    private fun buildLocalSearchQueries(request: RadioRecommendationRequest): List<String> {
        val likedArtists = request.tasteProfile.artists.asSequence()
            .filter { it.name.isNotBlank() && it.positiveScore > it.negativeScore }
            .sortedWith(
                compareByDescending<TasteArtistStat> { it.positiveScore - it.negativeScore }
                    .thenByDescending { it.lastUpdatedMs },
            )
            .map { it.name }
        val seedArtists = request.favoriteSeeds.asSequence()
            .map { seed -> seed.artist.split(',', '、', '/', '&').firstOrNull().orEmpty().trim() }
            .filter { it.isNotBlank() }
        val recentArtists = request.sessionFeedback.asReversed().filter { it.type in setOf(
            RadioFeedbackType.POSITIVE, RadioFeedbackType.STRONG_POSITIVE, RadioFeedbackType.REPLAY_POSITIVE) }
            .map { it.artist }.filter { it.isNotBlank() }
        val pool = likedArtists.take(12).toList()
        val offset = request.avoidTrackIds.size % pool.size.coerceAtLeast(1)
        val rotated = pool.drop(offset) + pool.take(offset)
        return (request.tasteProfile.recentSearchQueries + recentArtists.take(1) + seedArtists.toList().take(2) + rotated)
            .distinct().take(MAX_LOCAL_SEARCH_QUERIES)
    }

    private suspend fun loadHotCandidatePool(): CandidatePool {
        val tracks = runCatching { hotSongsProvider(HOT_POOL_LIMIT) }.getOrDefault(emptyList())
        if (tracks.isEmpty()) return CandidatePool(emptyList(), emptyMap())

        val candidates = tracks.take(HOT_POOL_LIMIT).mapIndexed { index, track ->
            SearchToolCandidate(
                candidateId = "hot_${index + 1}",
                trackId = track.id,
                title = track.title,
                artist = track.artist,
                album = track.album,
                source = "netease-hot",
                durationMs = track.durationMs,
            )
        }
        val trackByCandidateId = candidates.zip(tracks).associate { (candidate, track) ->
            candidate.candidateId to track
        }
        return CandidatePool(candidates, trackByCandidateId)
    }

    private fun CandidatePool.eligibleCandidates(
        blockedTrackIds: Set<String>,
        avoidTrackKeys: Set<String>,
    ): List<SearchToolCandidate> {
        return candidates.filter { candidate ->
            val track = trackByCandidateId[candidate.candidateId] ?: return@filter false
            track.id !in blockedTrackIds && track.radioStableTrackKey() !in avoidTrackKeys
        }
    }

    private data class CandidatePool(
        val candidates: List<SearchToolCandidate>,
        val trackByCandidateId: Map<String, Track>,
    )

    private fun buildSystemPrompt(limit: Int): String = """
        你是一个音乐推荐助手。
        请根据用户的收藏歌曲，推荐 $limit 首风格贴近但不要完全重复的歌曲。
        必须只返回 JSON 对象，不要 Markdown，不要解释，不要代码块。
        JSON 格式必须为：
        {"recommendations":[{"title":"歌曲名","artist":"歌手名","reason":"一句中文推荐理由"}]}
        规则：
        1. 不要推荐用户收藏里已经出现过的同名歌曲。
        2. 尽量返回正式发行版本常用的歌曲名与主要歌手名。
        3. reason 必须是简短中文，一句即可。
        4. 不要推荐用户已经明确跳过过的歌曲。
        5. 不要和“已在队列中的歌曲”重复。
    """.trimIndent()

    private fun buildUserPrompt(
        favorites: List<Track>,
        skippedTracks: List<Track>,
        avoidTracks: List<Track>,
        limit: Int,
    ): String {
        val favoriteLines = favorites.toPromptLines(MAX_PROMPT_FAVORITES)
        val skippedLines = skippedTracks.toPromptLines(MAX_PROMPT_SKIPPED_TRACKS)
        val avoidLines = avoidTracks.toPromptLines(MAX_PROMPT_AVOID_TRACKS)

        return """
            请根据下面这些收藏歌曲推荐 $limit 首新歌。
            收藏列表：
            $favoriteLines
            
            用户明确跳过过这些歌，视为负反馈，请避开：
            ${skippedLines.ifBlank { "无" }}
            
            这些歌已经在当前 AI 队列里，不要重复推荐：
            ${avoidLines.ifBlank { "无" }}
        """.trimIndent()
    }

    private fun buildRadioSystemPrompt(request: RadioRecommendationRequest): String = """
        你是一个探索电台候选生成助手。优先提出与种子相邻风格的不同歌手歌曲，不要只复述热门榜或同一歌手。
        熟悉歌曲和新歌都可推荐。结合喜爱、当前兴趣和疲劳分判断是否适合重听；近期播放不等于禁止。只严格遵守明确不喜欢、当前队列和不可播放歌曲约束。
        多样性是软目标。当前主动兴趣明确时可以连续同歌手，否则适度轮换；不得为了凑歌手数量牺牲相关性。
        请返回 ${request.rawCandidateLimit} 首候选歌曲。桶位比例参考 safe=${request.waveTargets.safeCount} adjacent=${request.waveTargets.adjacentCount} surprise=${request.waveTargets.surpriseCount}。
        必须只返回 JSON 对象，不要 Markdown，不要解释，不要代码块。
        JSON 格式必须为：
        {"recommendations":[{"title":"歌曲名","artist":"歌手名","reason":"一句中文推荐理由","bucket":"safe|adjacent|surprise"}]}
        规则：
        1. 如果用户消息包含【长期口味画像】，仅在本次反馈不足时参考长期偏好。
        2. 优先级：明确不喜欢及排除名单 > 本次有效收听反馈 > 长期偏好 > 探索多样性。
        3. 避开用户指定的歌曲 ID 和歌曲标准化键；近期歌手只降权，不禁止。
        4. reason 必须是简短中文，一句即可。
    """.trimIndent()

    private fun buildRadioUserPrompt(request: RadioRecommendationRequest): String {
        val favoriteSeedLines = request.favoriteSeeds.toPromptLines(MAX_PROMPT_FAVORITES)
        val tasteProfileLines = request.tasteProfile.toPromptLines() + "\n" + request.tasteProfile.memoryPrompt

        return """
            Favorite seeds:
            ${favoriteSeedLines.ifBlank { "none" }}

            ${tasteProfileLines.ifBlank { "【长期口味画像】（暂无，样本不足）" }}

            【本次收听反馈，优先于长期偏好】
            ${request.sessionFeedback.joinToString("\n") { "${it.type}: ${it.title} - ${it.artist}" }.ifBlank { "暂无，请以种子为准" }}
            MILD_NEGATIVE 只是普通切歌，不代表不喜欢歌手。

            Positive track ids:
            ${request.positiveTrackIds.joinToString(", ").ifBlank { "none" }}

            Negative track ids:
            ${request.negativeTrackIds.joinToString(", ").ifBlank { "none" }}

            Avoid track ids:
            ${request.avoidTrackIds.joinToString(", ").ifBlank { "none" }}

            Avoid normalized track keys:
            ${request.avoidTrackKeys.joinToString(", ").ifBlank { "none" }}

            Recent artist keys (仅轮换降权，不是禁止):
            ${request.avoidArtistKeys.joinToString(", ").ifBlank { "none" }}
        """.trimIndent()
    }

    private fun buildRadioSelectionSystemPrompt(request: RadioRecommendationRequest): String = """
        你是一个探索电台候选选择助手。
        熟悉歌曲和新歌都可推荐。结合喜爱、当前兴趣和疲劳分判断是否适合重听；近期播放不等于禁止。只严格遵守明确不喜欢、当前队列和不可播放歌曲约束。
        多样性是软目标。当前主动兴趣明确时可以连续同歌手，否则适度轮换；不得为了凑歌手数量牺牲相关性。
        优先从真实候选集中选择。${if (enableAdjacentDiscovery) "允许额外推荐最多 4 首候选池外的真实相邻歌曲，必须提供准确歌名和歌手，应用会搜索验证；不确定则不要推荐。" else "只能从候选集选择。"}不能编造歌曲。
        请按相关性从高到低返回最多 ${request.rawCandidateLimit} 首备选（候选不足则全部返回，不要凑数）。桶位比例参考 safe=${request.waveTargets.safeCount} adjacent=${request.waveTargets.adjacentCount} surprise=${request.waveTargets.surpriseCount}。
        候选集包含网易热门榜单歌曲（来源标注 netease-hot）与搜索候选，请从中挑选适合用户本次收听的歌曲。
        优先级：明确不喜欢及排除名单 > 本次有效收听反馈 > 长期偏好 > 探索多样性。
        只返回 JSON：
        {"recommendations":[{"candidateId":"cand_1","reason":"一句中文理由","bucket":"safe|adjacent|surprise"}]}
        ${if (enableAdjacentDiscovery) "池外歌曲用 title 和 artist 替代 candidateId，保留 reason 和 bucket。池内外歌曲混合按适合本次收听程度排序，总数不超过上述上限。" else ""}
        不要 Markdown，不要解释，不要代码块。
    """.trimIndent()

    private fun buildRadioSelectionUserPrompt(
        request: RadioRecommendationRequest,
        candidates: List<SearchToolCandidate>,
    ): String {
        val candidateLines = candidates.joinToString(separator = "\n") { candidate ->
            buildString {
                append(candidate.candidateId)
                append(". ")
                append(candidate.title)
                append(" - ")
                append(candidate.artist.take(120))
                append(" | " + request.tasteProfile.preferenceFor(Track(id = candidate.trackId, title = candidate.title, artist = candidate.artist), request.nowMs).prompt())
                append(" | Track ID: ")
                append(candidate.trackId)
                if (candidate.album.isNotBlank()) {
                    append(" | 专辑: ")
                    append(candidate.album.take(80))
                }
                append(" | 来源: ")
                append(candidate.source)
            }
        }
        val tasteProfileLines = request.tasteProfile.toPromptLines() + "\n" + request.tasteProfile.memoryPrompt
        return """
            当前时间 Unix 毫秒：${System.currentTimeMillis()}。
            请根据收藏种子和偏好判断候选适合程度，而不是仅按搜索结果顺序选择。

            ${tasteProfileLines.ifBlank { "【长期口味画像】（暂无，样本不足）" }}

            Favorite seeds:
            ${request.favoriteSeeds.toPromptLines(MAX_PROMPT_FAVORITES).ifBlank { "none" }}

            【近30天歌手反馈证据（普通跳过仅统计近7天）；不是永久黑名单】
            ${request.artistEvidence.ifBlank { "暂无" }}
            长期喜欢与近期跳过可同时成立。按最近事件和不同歌曲数量判断今天是否听腻；不得把历史负向一概当作今天拒绝。
            当前检索参考的最近搜索（48小时内，兴趣不等于喜欢）：${request.tasteProfile.recentSearchQueries.joinToString("、").ifBlank { "无" }}

            【本次收听反馈，优先于长期偏好】
            ${request.sessionFeedback.joinToString("\n") { "${it.type}: ${it.title} - ${it.artist}" }.ifBlank { "暂无，请以种子为准" }}
            普通切歌仅是歌曲级弱负向，不要由一次切歌推断不喜欢歌手。
            结果按适合本次收听的程度从高到低排序，陌生歌手不应仅因陌生而降级。

            Current exploration state: ${request.boundaryState}
            safe 表示贴近种子，adjacent 表示相邻风格，surprise 表示有依据的新方向。

            下面是本地搜索与网易热榜返回的真实候选，请优先从中挑选；池外补充遵守 system 的数量限制：
            $candidateLines
            
            已由程序过滤 ${request.avoidTrackIds.size} 个明确约束/队列歌曲ID和 ${request.avoidTrackKeys.size} 个跨音源歌曲键；池外歌曲也会经过同样的完整过滤。
            硬约束示例（不包括普通历史收听）：
            ${request.avoidTrackIds.take(20).joinToString(", ").ifBlank { "none" }}

            Avoid normalized track keys:
            ${request.avoidTrackKeys.take(20).joinToString(", ").ifBlank { "none" }}
            
            Recent artist keys (仅轮换降权，不是禁止):
            ${request.avoidArtistKeys.joinToString(", ").ifBlank { "none" }}
        """.trimIndent()
    }

    private fun List<Track>.toPromptLines(limit: Int): String {
        return take(limit)
            .mapIndexed { index, track ->
                buildString {
                    append(index + 1)
                    append(". ")
                    append(track.title.ifBlank { "未知歌曲" })
                    append(" - ")
                    append(track.artist.ifBlank { "未知歌手" })
                    if (track.album.isNotBlank()) {
                        append(" | 专辑: ")
                        append(track.album)
                    }
                }
            }
            .joinToString(separator = "\n")
    }

    private fun extractAssistantContent(root: JSONObject): String {
        val choices = root.optJSONArray("choices")
        if (choices == null || choices.length() == 0) {
            throw IOException("AI 接口返回缺少 choices 字段。")
        }

        val message = choices.optJSONObject(0)?.optJSONObject("message")
        val contentValue = message?.opt("content")

        return when (contentValue) {
            is String -> contentValue.trim()
            is JSONArray -> buildString {
                for (index in 0 until contentValue.length()) {
                    val item = contentValue.opt(index)
                    when (item) {
                        is String -> {
                            if (item.isNotBlank()) append(item)
                        }

                        is JSONObject -> {
                            val text = when (val textValue = item.opt("text")) {
                                is String -> textValue
                                is JSONObject -> textValue.optString("value")
                                else -> item.optString("content")
                            }
                            if (text.isNotBlank()) append(text)
                        }
                    }
                }
            }.trim()

            else -> ""
        }
    }

    private fun parseRecommendations(rawContent: String): List<AiSuggestedTrack> {
        val normalizedContent = rawContent
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val payload = sequenceOf(
            normalizedContent,
            extractJsonObject(normalizedContent),
        ).mapNotNull { candidate ->
            candidate?.takeIf { it.isNotBlank() }?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
        }.firstOrNull() ?: throw IOException("AI 返回的推荐内容不是可解析的 JSON。")

        val items = payload.optJSONArray("recommendations")
            ?: payload.optJSONArray("tracks")
            ?: payload.optJSONArray("songs")
            ?: throw IOException("AI 返回缺少 recommendations 字段。")

        val seenKeys = mutableSetOf<String>()
        return buildList(items.length()) {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val title = item.optString("title").trim()
                val artist = item.optString("artist").trim()
                val reason = item.optString("reason").trim()
                val bucket = when (item.optString("bucket").trim().lowercase()) {
                    "adjacent" -> RadioCandidateBucket.ADJACENT
                    "surprise" -> RadioCandidateBucket.SURPRISE
                    else -> RadioCandidateBucket.SAFE
                }
                if (title.isBlank() || artist.isBlank()) continue

                val dedupeKey = "${title.lowercase()}::${artist.lowercase()}"
                if (!seenKeys.add(dedupeKey)) continue

                add(
                    AiSuggestedTrack(
                        title = title,
                        artist = artist,
                        reason = reason,
                        bucket = bucket,
                    ),
                )
            }
        }
    }

    internal fun parseRadioToolSelectionForTest(rawContent: String): List<ToolSelectedTrack> {
        return parseToolSelectedTracks(rawContent)
    }

    private fun parseToolSelectedTracks(rawContent: String): List<ToolSelectedTrack> {
        val normalizedContent = rawContent
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val payload = sequenceOf(
            normalizedContent,
            extractJsonObject(normalizedContent),
        ).mapNotNull { candidate ->
            candidate?.takeIf { it.isNotBlank() }?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
        }.firstOrNull() ?: throw IOException("AI 返回的工具选择内容不是可解析的 JSON。")

        val items = payload.optJSONArray("recommendations")
            ?: throw IOException("AI 返回缺少 recommendations 字段。")

        return buildList(items.length()) {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val candidateId = item.optString("candidateId").trim()
                val reason = item.optString("reason").trim()
                val bucket = when (item.optString("bucket").trim().lowercase()) {
                    "adjacent" -> RadioCandidateBucket.ADJACENT
                    "surprise" -> RadioCandidateBucket.SURPRISE
                    else -> RadioCandidateBucket.SAFE
                }
                if (candidateId.isBlank()) continue
                add(
                    ToolSelectedTrack(
                        candidateId = candidateId,
                        reason = reason,
                        bucket = bucket,
                    ),
                )
            }
        }
    }

    private fun extractJsonObject(content: String): String? {
        val startIndex = content.indexOf('{')
        val endIndex = content.lastIndexOf('}')
        if (startIndex == -1 || endIndex <= startIndex) return null
        return content.substring(startIndex, endIndex + 1)
    }

    private fun requestChatCompletion(
        settings: AiServiceConfig,
        messages: JSONArray,
    ): String {
        val root = requestChatCompletionResponse(
            settings = settings,
            messages = messages,
        )
        return extractAssistantContent(root).ifBlank {
            throw IOException("AI 接口没有返回推荐内容。")
        }
    }

    private fun requestChatCompletionResponse(
        settings: AiServiceConfig,
        messages: JSONArray,
        httpClient: OkHttpClient = client,
        extra: (JSONObject) -> Unit = {},
    ): JSONObject {
        val requestBody = JSONObject()
            .put("model", settings.model.trim())
            .put("stream", false)
            .put("messages", messages)
        extra(requestBody)
        if (settings.isDeepSeek) {
            // 关闭思考模式：DeepSeek 思考模型在候选挑选上会生成大量 reasoning（实测 7300 字、
            // 21s）；关闭后降到 ~2s，输出 JSON 质量不变。
            requestBody.put("thinking", JSONObject().put("type", "disabled"))
        }

        val auditId = java.util.UUID.randomUUID().toString()
        fun audit(entry: JSONObject) {
            runCatching { requestAudit(entry.put("requestId", auditId).put("timestampMs", System.currentTimeMillis())) }
        }
        audit(JSONObject().put("phase", "request").put("body", requestBody))
        val networkRequest = Request.Builder()
            .url(settings.chatCompletionsUrl())
            .addHeader("Authorization", "Bearer ${settings.accessKey.trim()}")
            .post(
                requestBody
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                    .toRequestBody(JSON_MEDIA_TYPE.toMediaType()),
            )
            .build()

        try {
        httpClient.newCall(networkRequest).execute().use { response ->
            val body = response.body?.string().orEmpty()
            audit(JSONObject().put("phase", "response").put("httpStatus", response.code)
                .put("body", body.replace(settings.accessKey, "[REDACTED]")))
            if (!response.isSuccessful) {
                throw IOException(extractErrorMessage(body, response.code))
            }
            if (body.isBlank()) {
                throw IOException("AI 接口返回了空响应。")
            }

            val root = runCatching { JSONObject(body) }.getOrElse {
                throw IOException("AI 接口返回的内容不是合法 JSON。")
            }
            return root
        }
        } catch (error: Exception) {
            audit(JSONObject().put("phase", "error").put("errorType", error.javaClass.simpleName))
            throw error
        }
    }

    private fun extractErrorMessage(
        rawBody: String,
        code: Int,
    ): String {
        if (rawBody.isBlank()) {
            return "AI 接口请求失败: HTTP $code"
        }

        val root = runCatching { JSONObject(rawBody) }.getOrNull()
        val message = root
            ?.optJSONObject("error")
            ?.optString("message")
            .orEmpty()
            .trim()

        return if (message.isNotBlank()) {
            "AI 接口请求失败: $message"
        } else {
            "AI 接口请求失败: HTTP $code"
        }
    }

    private companion object {
        const val JSON_MEDIA_TYPE = "application/json"
        const val HOT_POOL_LIMIT = 40
        const val LOCAL_SEARCH_LIMIT = 16
        const val MAX_LOCAL_SEARCH_QUERIES = 8
        const val MAX_PROMPT_FAVORITES = 30
        const val MAX_PROMPT_SKIPPED_TRACKS = 20
        const val MAX_PROMPT_AVOID_TRACKS = 40
    }
}
