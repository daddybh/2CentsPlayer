package com.twocents.player.data

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MusicChartsRepositoryTest {
    @org.junit.Test
    fun popularArtistsPreserveProviderRankAndFilterInvalidDuplicates() {
        val root = org.json.JSONObject("""{"artists":[{"id":9,"name":" First ","musicSize":1},{"id":2,"name":"Second","musicSize":999},{"id":0,"name":"Invalid"},{"id":9,"name":"Duplicate"},{"id":7,"name":"Third","picUrl":"http://example.com/7.jpg"}]}""")
        val artists = MusicChartsRepository.parsePopularArtists(root)
        org.junit.Assert.assertEquals(listOf(9L, 2L, 7L), artists.map { it.id })
        org.junit.Assert.assertEquals(listOf(1, 2, 5), artists.map { it.rank })
        org.junit.Assert.assertEquals("First", artists.first().name)
        org.junit.Assert.assertEquals("https://example.com/7.jpg", artists.last().coverUrl)
    }

    @org.junit.Test(expected = java.io.IOException::class)
    fun malformedArtistResponseFails() {
        MusicChartsRepository.parsePopularArtists(org.json.JSONObject("{}"))
    }

    private lateinit var server: MockWebServer
    private lateinit var repository: MusicChartsRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        repository = MusicChartsRepository(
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
    fun fetchCharts_parsesOnlineCatalogAndPreviewTracks() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "code": 200,
                      "list": [
                        {
                          "id": 19723756,
                          "name": "飙升榜",
                          "coverImgUrl": "http://image.example/chart.jpg",
                          "description": "每日热度上升最快的歌曲",
                          "updateFrequency": "刚刚更新",
                          "trackCount": 100,
                          "ToplistType": "S",
                          "tracks": [
                            {"first": "Song A", "second": "Artist A"},
                            {"first": "Song B", "second": "Artist B"}
                          ]
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val chart = repository.fetchCharts().single()

        assertEquals(19723756L, chart.id)
        assertEquals("飙升榜", chart.name)
        assertEquals("https://image.example/chart.jpg", chart.coverUrl)
        assertEquals(MusicChartCategory.OFFICIAL, chart.category)
        assertEquals(100, chart.trackCount)
        assertEquals("Song A", chart.previewTracks.first().title)
        assertEquals("Artist A", chart.previewTracks.first().artist)
        assertEquals("/api/toplist/detail", server.takeRequest().requestUrl?.encodedPath)
    }

    @Test
    fun fetchChartTracks_returnsCanonicalNeteaseTracksAndHonorsLimit() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "code": 200,
                      "playlist": {
                        "tracks": [
                          {
                            "id": 123,
                            "name": "Test Song",
                            "dt": 187000,
                            "ar": [{"name": "Singer One"}, {"name": "Singer Two"}],
                            "al": {"name": "Test Album", "picUrl": "http://image.example/cover.jpg"}
                          }
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )

        val track = repository.fetchChartTracks(chartId = 456L, limit = 30).single()

        assertEquals("netease:123", track.id)
        assertEquals(TrackSource.NETEASE, track.source)
        assertEquals("123", track.sourceId)
        assertEquals("Singer One, Singer Two", track.artist)
        assertEquals("Test Album", track.album)
        assertEquals(187000L, track.durationMs)
        assertEquals("https://image.example/cover.jpg", track.coverUrl)

        val request = server.takeRequest()
        assertEquals("/api/v6/playlist/detail", request.requestUrl?.encodedPath)
        assertEquals("456", request.requestUrl?.queryParameter("id"))
        assertEquals("30", request.requestUrl?.queryParameter("n"))
    }

    @Test
    fun classifyChart_separatesStyleRegionGlobalAndSceneLists() {
        assertEquals(
            MusicChartCategory.STYLE,
            MusicChartsRepository.classifyChart("云音乐说唱榜"),
        )
        assertEquals(
            MusicChartCategory.REGION,
            MusicChartsRepository.classifyChart("网易云欧美热歌榜"),
        )
        assertEquals(
            MusicChartCategory.GLOBAL,
            MusicChartsRepository.classifyChart("Billboard Hot 100"),
        )
        assertEquals(
            MusicChartCategory.SCENE,
            MusicChartsRepository.classifyChart("KTV唛榜"),
        )
        assertEquals(
            MusicChartCategory.OFFICIAL,
            MusicChartsRepository.classifyChart("热歌榜", toplistType = "H"),
        )
    }

    @Test
    fun fetchCharts_throwsHelpfulErrorForHttpFailure() {
        server.enqueue(MockResponse().setResponseCode(503))

        val error = runCatching { repository.fetchCharts() }.exceptionOrNull()

        assertTrue(error?.message.orEmpty().contains("HTTP 503"))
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
            return chain.proceed(request.newBuilder().url(rewrittenUrl).build())
        }
    }
}
