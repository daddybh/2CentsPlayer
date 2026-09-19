package com.twocents.player.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NeteaseSimiRepositoryTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun requestRadioCandidates_collectsDeterministicQuotaFromEachSeedAndMergesEvidence() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.songId()) {
                    "seed-1" -> simiResponse(song("shared", "Shared"), song("a", "A"))
                    "seed-2" -> simiResponse(song("shared", "Shared"), song("b", "B"))
                    "seed-3" -> simiResponse(song("c", "C"), song("d", "D"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val repository = NeteaseSimiRepository(endpoint = server.url("/simi").toString())
        val request = requestWithSeeds("seed-1", "seed-2", "seed-3")

        val result = runBlocking {
            repository.requestRadioCandidates(AiServiceConfig(), request)
        }

        assertEquals(listOf("netease:shared", "netease:c", "netease:a", "netease:b", "netease:d"), result.map { it.resolvedTrack?.id })
        assertEquals(setOf("netease:seed-1", "netease:seed-2"), result.first().matchedSeedIds)
        assertEquals(setOf("netease-simi"), result.first().retrievalSources)
        assertEquals("因为你喜欢「seed-1」", result.first().reason)
        assertEquals(
            setOf("seed-1", "seed-2", "seed-3"),
            (0 until 3).map { server.takeRequest().songId() }.toSet(),
        )
    }

    @Test
    fun requestRadioCandidates_logsFilteringYield() {
        server.enqueue(
            simiResponse(
                song("queued", "Queued"),
                song("negative", "Negative"),
                song("recent", "Recent"),
            ),
        )
        val logger = RecordingLogger()
        val repository = NeteaseSimiRepository(
            endpoint = server.url("/simi").toString(),
            logger = logger,
        )
        val request = requestWithSeeds("seed-1").copy(
            avoidTrackIds = setOf("netease:queued"),
            negativeTrackIds = setOf("netease:negative"),
            avoidArtistKeys = setOf("artist recent"),
        )

        val result = runBlocking {
            repository.requestRadioCandidates(AiServiceConfig(), request)
        }

        assertEquals(listOf("netease:recent"), result.map { it.resolvedTrack?.id })
        assertTrue(
            logger.messages.any {
                "raw=3" in it &&
                    "duplicate_in_queue=1" in it &&
                    "negative_feedback=1" in it &&
                    "recent_artist_penalized=1" in it &&
                    "accepted=1" in it
            },
        )
    }

    @Test
    fun requestRadioCandidates_fetchesPastBlockedTopResultBeforeApplyingQuota() {
        server.enqueue(
            simiResponse(
                song("negative", "Negative"),
                song("cross-source", "Cross Source"),
                song("allowed", "Allowed"),
            ),
        )
        val repository = NeteaseSimiRepository(endpoint = server.url("/simi").toString())
        val request = requestWithSeeds("seed-1").copy(
            rawCandidateLimit = 1,
            negativeTrackIds = setOf("netease:negative"),
            avoidTrackKeys = setOf("crosssource::artistcrosssource"),
        )

        val result = runBlocking {
            repository.requestRadioCandidates(AiServiceConfig(), request)
        }
        val requestBody = server.takeRequest().body.readUtf8()

        assertEquals(listOf("netease:allowed"), result.map { it.resolvedTrack?.id })
        assertTrue("limit=20" in requestBody)
    }

    @Test
    fun requestRadioCandidates_reusesCachedCandidatePoolForSameSeed() {
        server.enqueue(simiResponse(song("one", "One"), song("two", "Two")))
        val repository = NeteaseSimiRepository(endpoint = server.url("/simi").toString())
        val request = requestWithSeeds("seed-1")

        val first = runBlocking {
            repository.requestRadioCandidates(AiServiceConfig(), request)
        }
        val second = runBlocking {
            repository.requestRadioCandidates(AiServiceConfig(), request)
        }

        assertEquals(first, second)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun requestRadioCandidates_shortCachesEmptyResponseToAvoidImmediateRetry() {
        server.enqueue(MockResponse().setResponseCode(503))
        val repository = NeteaseSimiRepository(endpoint = server.url("/simi").toString())
        val request = requestWithSeeds("seed-1")

        val first = runBlocking {
            repository.requestRadioCandidates(AiServiceConfig(), request)
        }
        val second = runBlocking {
            repository.requestRadioCandidates(AiServiceConfig(), request)
        }

        assertTrue(first.isEmpty())
        assertTrue(second.isEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun requestRadioCandidates_fetchesSeedPoolsConcurrently() {
        val allRequestsArrived = CountDownLatch(3)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                allRequestsArrived.countDown()
                if (!allRequestsArrived.await(2, TimeUnit.SECONDS)) {
                    return MockResponse().setResponseCode(503)
                }
                val id = request.songId()
                return simiResponse(song("result-$id", "Result $id"))
            }
        }
        val repository = NeteaseSimiRepository(endpoint = server.url("/simi").toString())

        val result = runBlocking {
            repository.requestRadioCandidates(
                AiServiceConfig(),
                requestWithSeeds("seed-1", "seed-2", "seed-3"),
            )
        }

        assertEquals(3, result.size)
        assertEquals(3, server.requestCount)
    }

    private fun requestWithSeeds(vararg ids: String): RadioRecommendationRequest {
        return RadioRecommendationRequest(
            boundaryState = RadioBoundaryState.BALANCED,
            waveTargets = RadioWaveTargets(4, 2, 0),
            rawCandidateLimit = 6,
            favoriteSeeds = ids.map { id ->
                Track(
                    id = "netease:$id",
                    source = TrackSource.NETEASE,
                    sourceId = id,
                    title = id,
                    artist = "Artist $id",
                )
            },
            positiveTrackIds = emptySet(),
            negativeTrackIds = emptySet(),
            avoidTrackIds = emptySet(),
            avoidArtistKeys = emptySet(),
        )
    }

    private fun simiResponse(vararg songs: String): MockResponse {
        return MockResponse()
            .setResponseCode(200)
            .setBody("""{"code":200,"songs":[${songs.joinToString(",")}]}""")
    }

    private fun song(id: String, title: String): String {
        return """{"id":"$id","name":"$title","artists":[{"name":"Artist $title"}],"album":{"name":"Album","picUrl":""},"duration":180000}"""
    }

    private fun RecordedRequest.songId(): String {
        return body.clone().readUtf8().substringAfter("songid=").substringBefore('&')
    }

    private class RecordingLogger : RadioDiagnosticLogger {
        val messages = mutableListOf<String>()

        override fun debug(message: String) {
            messages += message
        }
    }
}
