package com.twocents.player.data

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.runBlocking

class AiRecommendationRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var repository: AiRecommendationRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        repository = AiRecommendationRepository(
            client = OkHttpClient(),
            searchTool = noOpSearchTool(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun candidatePoolFillsShortageAndCapsAt150() {
        val limits = mutableListOf<Int>()
        val repository = AiRecommendationRepository(client = OkHttpClient(), searchTool = noOpSearchTool(),
            hotSongsProvider = { limit ->
                limits += limit
                (1..limit).map { i -> Track(id = "netease:$i", source = TrackSource.NETEASE,
                    sourceId = "$i", title = "Song $i", artist = "Artist $i", album = "", durationMs = 180000) }
            })
        server.enqueue(chatResponse("""{"recommendations":[]}"""))
        runBlocking { repository.requestRadioCandidates(settings(), requestWithSeeds()) }
        val body = org.json.JSONObject(server.takeRequest().body.readUtf8())
        val prompt = body.getJSONArray("messages").getJSONObject(1).getString("content")
        assertEquals(listOf(40, 200), limits)
        assertEquals(150, Regex("Track ID:").findAll(prompt).count())
    }

    @Test
    fun auditContainsExactMessagesWithoutCredentials() {
        val entries = mutableListOf<org.json.JSONObject>()
        val repository = AiRecommendationRepository(client = OkHttpClient(), searchTool = noOpSearchTool(),
            requestAudit = { entries += org.json.JSONObject(it.toString()) })
        server.enqueue(chatResponse("""{"recommendations":[]}"""))
        runBlocking { repository.requestRadioCandidates(settings(), requestWithSeeds()) }
        val sent = org.json.JSONObject(server.takeRequest().body.readUtf8())
        val logged = entries.first { it.getString("phase") == "request" }
        assertTrue(sent.similar(logged.getJSONObject("body")))
        assertEquals(logged.getString("requestId"), entries.last().getString("requestId"))
        assertEquals("response", entries.last().getString("phase"))
        assertFalse(entries.toString().contains(settings().accessKey))
    }

    @Test
    fun singleCallResolvesAdjacentSongWithoutSecondModelRequest() {
        server.enqueue(chatResponse("""{"recommendations":[{"title":"Adjacent Song","artist":"New Artist","bucket":"adjacent"}]}"""))
        val hot = Track(id = "netease:1", source = TrackSource.NETEASE, sourceId = "1",
            title = "Hot Song", artist = "Hot Artist", album = "Album", durationMs = 180000L)
        val adjacent = hot.copy(id = "netease:2", sourceId = "2", title = "Adjacent Song", artist = "New Artist")
        val repository = AiRecommendationRepository(client = OkHttpClient(), enableAdjacentDiscovery = true,
            hotSongsProvider = { listOf(hot) }, searchTool = AiSearchTool { query, _ ->
                MusicSearchPage(tracks = if (query == "Adjacent Song New Artist") listOf(adjacent) else emptyList(),
                    nextNeteaseOffset = 0, nextKuwoOffset = 0, canLoadMoreNetease = false, canLoadMoreKuwo = false)
            })
        val result = runBlocking { repository.requestRadioCandidates(settings(), requestWithSeeds()) }
        assertEquals(1, server.requestCount)
        assertEquals("netease:2", result.single().resolvedTrack?.id)
        assertTrue("deepseek-ranked" in result.single().retrievalSources)
        assertTrue(server.takeRequest().body.readUtf8().contains("最多 4 首"))
    }

    @Test
    fun requestRadioCandidates_postsWaveTargetsAndParsesBuckets() {
        server.enqueue(
            chatResponse(
                "{\"recommendations\":[" +
                    "{\"title\":\"Song A\",\"artist\":\"Artist A\",\"reason\":\"r1\",\"bucket\":\"adjacent\"}," +
                    "{\"title\":\"Song B\",\"artist\":\"Artist B\",\"reason\":\"r2\",\"bucket\":\"safe\"}]}",
            ),
        )

        val result = runBlocking {
            repository.requestRadioCandidates(settings(), requestWithSeeds())
        }
        val postedBody = server.takeRequest().body.readUtf8()

        assertTrue(postedBody.contains("safe=4 adjacent=2 surprise=1"))
        assertTrue(postedBody.contains("Avoid track ids"))
        assertEquals(
            listOf(RadioCandidateBucket.ADJACENT, RadioCandidateBucket.SAFE),
            result.map { it.bucket },
        )
    }

    @Test
    fun requestRadioCandidates_includesReadableTasteProfileInPrompt() {
        server.enqueue(
            chatResponse("{\"recommendations\":[{\"title\":\"Song A\",\"artist\":\"Artist A\",\"reason\":\"r1\"}]}"),
        )

        val request = requestWithSeeds().copy(
            tasteProfile = TasteProfile(
                artists = listOf(
                    TasteArtistStat(key = "zhoujielun", name = "周杰伦", positiveScore = 12, playCount = 8),
                    TasteArtistStat(key = "noiseartist", name = "噪音歌手", negativeScore = 4),
                ),
                tracks = listOf(
                    TasteTrackRef(key = "qingtian::zhoujielun", title = "晴天", artist = "周杰伦", positive = true),
                ),
            ),
        )

        runBlocking { repository.requestRadioCandidates(settings(), request) }
        val postedBody = server.takeRequest().body.readUtf8()

        assertTrue(postedBody.contains("长期口味画像"))
        assertTrue(postedBody.contains("周杰伦"))
        assertTrue(postedBody.contains("晴天 - 周杰伦"))
        assertTrue(postedBody.contains("噪音歌手"))
        assertTrue(postedBody.contains("不太接受的歌手"))
    }

    @Test
    fun requestRadioCandidates_buildsLocalQueryFromTasteThenSelectsInOneCall() {
        server.enqueue(
            chatResponse(
                "{\"recommendations\":[" +
                    "{\"candidateId\":\"cand_1\",\"reason\":\"命中偏好\",\"bucket\":\"safe\"}," +
                    "{\"candidateId\":\"cand_2\",\"reason\":\"相邻扩展\",\"bucket\":\"adjacent\"}]}",
            ),
        )

        val searchedQueries = java.util.Collections.synchronizedList(mutableListOf<String>())
        val injectedSearchTool = AiSearchTool { query, _ ->
            searchedQueries += query
            MusicSearchPage(
                tracks = listOf(
                    Track(
                        id = "netease:1",
                        source = TrackSource.NETEASE,
                        sourceId = "1",
                        title = "晴天",
                        artist = "周杰伦",
                        album = "叶惠美",
                        durationMs = 269_000L,
                    ),
                    Track(
                        id = "kuwo:2",
                        source = TrackSource.KUWO,
                        sourceId = "2",
                        title = "七里香",
                        artist = "周杰伦",
                        album = "七里香",
                        durationMs = 301_000L,
                    ),
                ),
                nextNeteaseOffset = 1,
                nextKuwoOffset = 1,
                canLoadMoreNetease = false,
                canLoadMoreKuwo = false,
            )
        }
        val repository = AiRecommendationRepository(
            client = OkHttpClient(),
            searchTool = injectedSearchTool,
        )
        val request = requestWithSeeds().copy(
            tasteProfile = TasteProfile(
                artists = listOf(
                    TasteArtistStat(key = "周杰伦", name = "周杰伦", positiveScore = 20, playCount = 9),
                ),
            ),
        )

        val result = runBlocking {
            repository.requestRadioCandidates(settings(), request)
        }
        val selectionBody = server.takeRequest().body.readUtf8()

        // 本地搜索词直接来自口味画像（无第一次 LLM 调用）
        assertEquals(setOf("Seed Artist", "周杰伦"), searchedQueries.toSet())
        // 整个流程只发 1 次 LLM 请求
        assertEquals(1, server.requestCount)
        assertEquals(listOf("晴天", "七里香"), result.map { it.title })
        assertTrue(selectionBody.contains("cand_1"))
        assertTrue(selectionBody.contains("Track ID: netease:1"))
        assertTrue(selectionBody.contains("长期口味画像"))
    }

    @Test
    fun requestRadioCandidates_selectsFromNeteaseHotPoolUsingTaste() {
        server.enqueue(
            chatResponse(
                "{\"recommendations\":[{\"candidateId\":\"hot_1\",\"reason\":\"同风格\",\"bucket\":\"safe\"}]}",
            ),
        )

        val hotTracks = listOf(
            Track(
                id = "netease:hot1",
                source = TrackSource.NETEASE,
                sourceId = "hot1",
                title = "晴天",
                artist = "周杰伦",
                album = "叶惠美",
                durationMs = 269_000L,
            ),
            Track(
                id = "netease:hot2",
                source = TrackSource.NETEASE,
                sourceId = "hot2",
                title = "七里香",
                artist = "周杰伦",
                album = "七里香",
                durationMs = 301_000L,
            ),
        )
        val repository = AiRecommendationRepository(
            client = OkHttpClient(),
            searchTool = noOpSearchTool(),
            hotSongsProvider = { hotTracks },
        )
        val request = requestWithSeeds().copy(
            tasteProfile = TasteProfile(
                artists = listOf(
                    TasteArtistStat(key = "周杰伦", name = "周杰伦", positiveScore = 20, playCount = 9),
                ),
            ),
        )

        val result = runBlocking {
            repository.requestRadioCandidates(settings(), request)
        }
        val selectionBody = server.takeRequest().body.readUtf8()

        assertEquals(listOf("晴天"), result.map { it.title })
        assertTrue(selectionBody.contains("netease-hot"))
        assertTrue(selectionBody.contains("hot_1"))
        assertTrue(selectionBody.contains("晴天"))
        assertTrue(selectionBody.contains("周杰伦"))
    }

    @Test
    fun requestRadioCandidates_fallsBackToDirectRecommendationsWhenAllLocalCandidatesBlocked() {
        server.enqueue(
            chatResponse("{\"recommendations\":[{\"title\":\"Song A\",\"artist\":\"Artist A\",\"reason\":\"fallback\"}]}"),
        )

        val blockedTrack = Track(
            id = "netease:blocked",
            source = TrackSource.NETEASE,
            sourceId = "blocked",
            title = "Blocked Song",
            artist = "Blocked Artist",
        )
        val repository = AiRecommendationRepository(
            client = OkHttpClient(),
            searchTool = AiSearchTool { _, _ ->
                MusicSearchPage(
                    tracks = listOf(blockedTrack),
                    nextNeteaseOffset = 1,
                    nextKuwoOffset = 0,
                    canLoadMoreNetease = false,
                    canLoadMoreKuwo = false,
                )
            },
        )
        val request = requestWithSeeds().copy(
            avoidTrackIds = setOf(blockedTrack.id),
        )

        val result = runBlocking {
            repository.requestRadioCandidates(settings(), request)
        }

        assertEquals(listOf("Song A"), result.map { it.title })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun parseToolSelection_parsesCandidateIdsAndBuckets() {
        val parsed = repository.parseRadioToolSelectionForTest(
            """
            {
              "recommendations": [
                {"candidateId":"cand_1","reason":"理由1","bucket":"safe"},
                {"candidateId":"cand_2","reason":"理由2","bucket":"adjacent"}
              ]
            }
            """.trimIndent(),
        )

        assertEquals(listOf("cand_1", "cand_2"), parsed.map { it.candidateId })
        assertEquals(listOf("理由1", "理由2"), parsed.map { it.reason })
        assertEquals(
            listOf(RadioCandidateBucket.SAFE, RadioCandidateBucket.ADJACENT),
            parsed.map { it.bucket },
        )
    }

    @Test
    fun searchTool_returnsCompactCandidatesAndTrackMap() = runBlocking {
        val tool = AiSearchTool { _, _ ->
            MusicSearchPage(
                tracks = listOf(
                    Track(
                        id = "netease:1",
                        source = TrackSource.NETEASE,
                        sourceId = "1",
                        title = "晴天",
                        artist = "周杰伦",
                        album = "叶惠美",
                        durationMs = 269_000L,
                    ),
                    Track(
                        id = "kuwo:2",
                        source = TrackSource.KUWO,
                        sourceId = "2",
                        title = "七里香",
                        artist = "周杰伦",
                        album = "七里香",
                        durationMs = 301_000L,
                    ),
                ),
                nextNeteaseOffset = 1,
                nextKuwoOffset = 1,
                canLoadMoreNetease = false,
                canLoadMoreKuwo = false,
            )
        }

        val result = tool.search(query = "周杰伦", limit = 2)

        assertEquals(listOf("cand_1", "cand_2"), result.candidates.map { it.candidateId })
        assertEquals(listOf("晴天", "七里香"), result.candidates.map { it.title })
        assertEquals("netease:1", result.trackByCandidateId.getValue("cand_1").id)
        assertEquals("kuwo", result.candidates[1].source)
    }

    @Test
    fun requestRadioCandidates_disablesThinkingForDeepSeekModel() {
        server.enqueue(
            chatResponse("{\"recommendations\":[{\"title\":\"Song A\",\"artist\":\"Artist A\",\"reason\":\"r\"}]}"),
        )

        val settings = AiServiceConfig(
            endpoint = server.url("/v1").toString(),
            model = "deepseek-v4-flash",
            accessKey = "test-key",
        )
        runBlocking { repository.requestRadioCandidates(settings, requestWithSeeds()) }
        val body = server.takeRequest().body.readUtf8()

        assertTrue(body.contains("\"thinking\":{\"type\":\"disabled\"}"))
    }

    @Test
    fun requestRadioCandidates_keepsThinkingForNonDeepSeekModel() {
        server.enqueue(
            chatResponse("{\"recommendations\":[{\"title\":\"Song A\",\"artist\":\"Artist A\",\"reason\":\"r\"}]}"),
        )

        runBlocking { repository.requestRadioCandidates(settings(), requestWithSeeds()) }
        val body = server.takeRequest().body.readUtf8()

        assertTrue(!body.contains("\"thinking\""))
    }

    private fun settings(): AiServiceConfig {
        return AiServiceConfig(
            endpoint = server.url("/v1").toString(),
            model = "gpt-test",
            accessKey = "test-key",
        )
    }

    private fun requestWithSeeds(): RadioRecommendationRequest {
        return RadioRecommendationRequest(
            boundaryState = RadioBoundaryState.BALANCED,
            waveTargets = RadioWaveTargets(safeCount = 4, adjacentCount = 2, surpriseCount = 1),
            rawCandidateLimit = 12,
            favoriteSeeds = listOf(Track(id = "seed-1", title = "Seed Song", artist = "Seed Artist")),
            positiveTrackIds = setOf("pos-1"),
            negativeTrackIds = setOf("neg-1"),
            avoidTrackIds = setOf("avoid-1"),
            avoidArtistKeys = setOf("artist-key-1"),
        )
    }

    private fun chatResponse(content: String): MockResponse {
        val escaped = content.replace("\\", "\\\\").replace("\"", "\\\"")
        return MockResponse()
            .setResponseCode(200)
            .setBody("{\"choices\":[{\"message\":{\"content\":\"$escaped\"}}]}")
    }

    private fun noOpSearchTool(): AiSearchTool {
        return AiSearchTool { _, _ ->
            MusicSearchPage(
                tracks = emptyList(),
                nextNeteaseOffset = 0,
                nextKuwoOffset = 0,
                canLoadMoreNetease = false,
                canLoadMoreKuwo = false,
            )
        }
    }
}
