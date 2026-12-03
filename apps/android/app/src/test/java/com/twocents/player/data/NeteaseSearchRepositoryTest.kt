package com.twocents.player.data

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NeteaseSearchRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var repository: NeteaseSearchRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        repository = NeteaseSearchRepository(
            client = OkHttpClient.Builder()
                .addInterceptor(HostRewriteInterceptor(server.url("/")))
                .build(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun requestedLevel(request: RecordedRequest): String {
        val hex = java.net.URLDecoder.decode(request.body.clone().readUtf8().substringAfter("params="), "UTF-8")
        val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec("e82ckenh8dichen8".toByteArray(), "AES"))
        val payload = String(cipher.doFinal(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())).split("-36cd479b6b5-")[1]
        return org.json.JSONObject(payload).getString("level")
    }

    @Test
    fun qualityFallsBackFromLosslessTo320ThenStandard() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                if (requestedLevel(request) == "standard")
                    """{"data":[{"id":123,"url":"https://example.com/full.mp3","time":180000}]}"""
                else """{"data":[{"id":123,"url":null}]}""",
            )
        }
        assertEquals("https://example.com/full.mp3", repository.resolvePlayableTracks(listOf(track(id = "123"))).single().audioUrl)
        assertEquals(listOf("lossless", "exhigh", "standard"), List(3) { requestedLevel(server.takeRequest()) })
    }

    @Test
    fun invalidPlaybackUrlsFallThroughToNextProvider() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                "/eapi/song/enhance/player/url/v1" -> MockResponse().setBody(
                    """{"data":[{"id":3457425585,"url":"null","code":404,"time":0}]}""",
                )
                "/163music_play" -> MockResponse().setBody("""{"song_file_url":"unavailable"}""")
                "/api/netease/music_v1.php" -> MockResponse().setBody(
                    """{"data":{"url":"https://fallback.example/full.mp3","duration":"03:32"}}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }

        val resolved = repository.resolvePlayableTracks(listOf(track(id = "3457425585"))).single()
        assertEquals("https://fallback.example/full.mp3", resolved.audioUrl)
    }

    @Test
    fun resolvePlayableTracks_prefersOfficialEapiPlaybackUrlBeforeThirdPartyFallback() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    "/eapi/song/enhance/player/url/v1" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            {
                              "data": [
                                {
                                  "id": 123,
                                  "url": "http://official.example/audio.mp3",
                                  "time": 187000
                                }
                              ]
                            }
                            """.trimIndent(),
                        )

                    "/163music_play" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"song_file_url":"http://fallback.example/audio.mp3","lyric":"[00:01.00]line"}""")

                    "/api/netease/music_v1.php" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"data":{"url":"http://fallback-cgg.example/audio.mp3","duration":"03:07"}}""")

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolvedTrack = repository.resolvePlayableTracks(listOf(track(id = "123"))).single()

        assertEquals("https://official.example/audio.mp3", resolvedTrack.audioUrl)
        assertEquals(187000L, resolvedTrack.durationMs)

        val officialRequest = server.takeRequest()
        assertEquals("lossless", requestedLevel(officialRequest))
        assertEquals(1, server.requestCount)
        assertEquals("POST", officialRequest.method)
        assertEquals("/eapi/song/enhance/player/url/v1", officialRequest.requestUrl?.encodedPath)
        assertTrue(officialRequest.body.readUtf8().contains("params="))
    }

    @Test
    fun resolvePlayableTracks_usesThirdPartyFallbackWhenOfficialTrackIsPreviewOnly() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    "/eapi/song/enhance/player/url/v1" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            {
                              "data": [
                                {
                                  "id": 123,
                                  "url": "http://official.example/preview.mp3",
                                  "time": 30000,
                                  "freeTrialInfo": {
                                    "start": 0,
                                    "end": 30000
                                  }
                                }
                              ]
                            }
                            """.trimIndent(),
                        )

                    "/163music_play" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"song_file_url":"http://fallback.example/full.mp3","lyric":"[03:12.50]line"}""")

                    "/api/netease/music_v1.php" -> MockResponse()
                        .setResponseCode(500)

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolvedTrack = repository.resolvePlayableTracks(listOf(track(id = "123"))).single()

        assertEquals("https://fallback.example/full.mp3", resolvedTrack.audioUrl)
        assertEquals(192500L, resolvedTrack.durationMs)

        val officialRequest = server.takeRequest()
        repeat(2) { assertEquals("/eapi/song/enhance/player/url/v1", server.takeRequest().requestUrl?.encodedPath) }
        val fallbackRequest = server.takeRequest()
        assertEquals("/eapi/song/enhance/player/url/v1", officialRequest.requestUrl?.encodedPath)
        assertEquals("/163music_play", fallbackRequest.requestUrl?.encodedPath)
    }

    @Test
    fun resolvePlayableTracks_rejectsSuspiciouslyShortThirdPartyFallback() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    "/eapi/song/enhance/player/url/v1" -> MockResponse().setResponseCode(500)
                    "/163music_play" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"song_file_url":"http://fallback.example/recovered.mp3","lyric":"[00:42.00]line"}""")

                    "/api/netease/music_v1.php" -> MockResponse()
                        .setResponseCode(500)

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolvedTrack = repository.resolvePlayableTracks(listOf(track(id = "123"))).single()

        assertTrue(resolvedTrack.audioUrl.isBlank())
        assertEquals(180000L, resolvedTrack.durationMs)

        val officialRequest = server.takeRequest()
        val fallbackRequest = server.takeRequest()
        assertEquals("/eapi/song/enhance/player/url/v1", officialRequest.requestUrl?.encodedPath)
        assertEquals("/163music_play", fallbackRequest.requestUrl?.encodedPath)
    }

    @Test
    fun resolvePlayableTracks_triesNextFallbackAfterSuspiciouslyShortResult() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    "/eapi/song/enhance/player/url/v1" -> MockResponse().setResponseCode(500)
                    "/163music_play" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"song_file_url":"http://fallback.example/clip.mp3","lyric":"[00:42.00]line"}""")

                    "/api/netease/music_v1.php" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"data":{"url":"http://fallback-cgg.example/full.mp3","duration":"03:00"}}""")

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolvedTrack = repository.resolvePlayableTracks(listOf(track(id = "123"))).single()

        assertEquals("https://fallback-cgg.example/full.mp3", resolvedTrack.audioUrl)
        assertEquals(180000L, resolvedTrack.durationMs)
    }

    @Test
    fun resolvePlayableTracks_doesNotUseOfficialPreviewWhenFullFallbackFails() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    "/eapi/song/enhance/player/url/v1" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            {
                              "data": [
                                {
                                  "id": 123,
                                  "url": "http://official.example/preview.mp3",
                                  "time": 30000,
                                  "freeTrialInfo": {"start": 0, "end": 30000}
                                }
                              ]
                            }
                            """.trimIndent(),
                        )

                    "/163music_play",
                    "/api/netease/music_v1.php",
                    -> MockResponse().setResponseCode(500)

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolvedTrack = repository.resolvePlayableTracks(listOf(track(id = "123"))).single()

        assertTrue(resolvedTrack.audioUrl.isBlank())
        assertEquals(180000L, resolvedTrack.durationMs)
    }

    private fun track(id: String): Track {
        return Track(
            id = id,
            title = "Test Song",
            artist = "Test Artist",
            durationMs = 180_000L,
        )
    }

    private class HostRewriteInterceptor(
        private val baseUrl: HttpUrl,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val rewrittenUrl = request.url.newBuilder()
                .scheme(baseUrl.scheme)
                .host(baseUrl.host)
                .port(baseUrl.port)
                .build()
            return chain.proceed(
                request.newBuilder()
                    .url(rewrittenUrl)
                    .build(),
            )
        }
    }
}
