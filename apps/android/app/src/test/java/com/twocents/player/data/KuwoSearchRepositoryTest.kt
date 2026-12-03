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
import org.junit.Before
import org.junit.Test

class KuwoSearchRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var repository: KuwoSearchRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        repository = KuwoSearchRepository(
            client = OkHttpClient.Builder()
                .addInterceptor(HostRewriteInterceptor(server.url("/")))
                .build(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun liveLosslessKuwoStream() {
        org.junit.Assume.assumeTrue(System.getenv("RUN_LIVE_MUSIC_TESTS") == "1")
        val track = Track(id = "kuwo:23542423", source = TrackSource.KUWO, sourceId = "23542423",
            title = "蓝莲花", artist = "许巍", durationMs = 270524)
        val resolved = KuwoSearchRepository().resolvePlayableTracks(listOf(track)).single()
        val request = okhttp3.Request.Builder().url(resolved.audioUrl).header("Range", "bytes=0-3").build()
        OkHttpClient().newCall(request).execute().use { response ->
            assertEquals(206, response.code)
            assertEquals("fLaC", response.body!!.string())
        }
    }

    @Test
    fun highQualityFallsBackTo320ThenStandard() {
        val prefix = "user=0&corp=kuwo&source=kwplayer_ar_5.1.0.0_B_jiakong_vh.apk&p2p=1&type=convert_url2&sig=0&"
        val queries = listOf("format=flac&br=2000kflac", "format=mp3&br=320kmp3", "format=mp3").map {
            KuwoCrypto.encryptQuery(prefix + it + "&rid=228908")
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                if (request.requestUrl?.queryParameter("q") == queries.last()) {
                    "url=http://example.com/full.mp3\r\n"
                } else {
                    "url=http://example.com/clip.aac\r\nrid=489372288\r\n"
                },
            )
        }
        val track = Track(id = "kuwo:228908", source = TrackSource.KUWO, sourceId = "228908", title = "Song", artist = "Artist")
        assertEquals("http://example.com/full.mp3", repository.resolvePlayableTracks(listOf(track)).single().audioUrl)
        assertEquals(queries, List(3) { server.takeRequest().requestUrl?.queryParameter("q") })
    }

    @Test
    fun resolvePlayableTracks_preservesOfficialHttpStreamUrl() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    "/mobi.s" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            format=mp3
                            bitrate=320
                            url=http://kuwo.example/audio.mp3
                            rid=228908
                            """.trimIndent(),
                        )

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolvedTrack = repository.resolvePlayableTracks(
            listOf(
                Track(
                    id = "kuwo:228908",
                    source = TrackSource.KUWO,
                    sourceId = "228908",
                    title = "晴天",
                    artist = "周杰伦",
                ),
            ),
        ).single()

        assertEquals("http://kuwo.example/audio.mp3", resolvedTrack.audioUrl)
        assertEquals(1, server.requestCount)
        val query = "user=0&corp=kuwo&source=kwplayer_ar_5.1.0.0_B_jiakong_vh.apk&p2p=1&type=convert_url2&sig=0&format=flac&br=2000kflac&rid=228908"
        assertEquals(KuwoCrypto.encryptQuery(query), server.takeRequest().requestUrl?.queryParameter("q"))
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
