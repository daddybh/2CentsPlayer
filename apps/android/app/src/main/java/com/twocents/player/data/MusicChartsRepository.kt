package com.twocents.player.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

enum class MusicChartCategory(
    val label: String,
) {
    ALL("全部"),
    OFFICIAL("官方"),
    STYLE("曲风"),
    REGION("地区"),
    GLOBAL("全球"),
    SCENE("特色"),
}

data class MusicChartPreviewTrack(
    val title: String,
    val artist: String,
)

data class MusicChart(
    val id: Long,
    val name: String,
    val coverUrl: String,
    val description: String,
    val updateFrequency: String,
    val trackCount: Int,
    val category: MusicChartCategory,
    val previewTracks: List<MusicChartPreviewTrack>,
)

data class MusicArtist(val id: Long, val name: String, val coverUrl: String, val rank: Int)

class MusicChartsRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .build(),
) {
    fun fetchPopularArtists(): List<MusicArtist> = parsePopularArtists(
        executeJson("https://music.163.com/api/artist/top?limit=100&offset=0"),
    )

    fun searchArtists(keyword: String): List<MusicArtist> {
        if (keyword.isBlank()) return emptyList()
        val request = Request.Builder()
            .url("https://music.163.com/api/cloudsearch/pc")
            .header("Referer", "https://music.163.com/")
            .post(okhttp3.FormBody.Builder().add("s", keyword.trim()).add("type", "100")
                .add("limit", "5").add("offset", "0").build())
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("歌手搜索失败: HTTP ${response.code}")
            val result = JSONObject(response.body?.string().orEmpty()).optJSONObject("result")
            if (result?.optJSONArray("artists") == null) emptyList()
            else parsePopularArtists(result).map { it.copy(rank = 0) }
        }
    }

    fun fetchArtistTracks(artistId: Long): List<Track> {
        require(artistId > 0L) { "歌手 ID 无效" }
        val root = executeJson("https://music.163.com/api/artist/$artistId")
        val songs = root.optJSONArray("hotSongs") ?: throw IOException("歌手歌曲返回不完整")
        return buildList {
            for (index in 0 until songs.length()) {
                val song = songs.optJSONObject(index) ?: continue
                val id = song.optLong("id")
                val title = song.optString("name").trim()
                if (id <= 0 || title.isBlank()) continue
                val artistJson = song.optJSONArray("ar") ?: song.optJSONArray("artists")
                val names = buildList {
                    if (artistJson != null) for (i in 0 until artistJson.length()) {
                        artistJson.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
                val album = song.optJSONObject("al") ?: song.optJSONObject("album")
                add(Track(
                    id = "netease:$id", source = TrackSource.NETEASE, sourceId = id.toString(),
                    title = title, artist = names.joinToString(", ").ifBlank { "未知艺术家" },
                    album = album?.optString("name").orEmpty(),
                    coverUrl = album?.optString("picUrl").orEmpty().toSecureUrl(),
                    durationMs = song.optLong("dt", song.optLong("duration")).coerceAtLeast(0L),
                ).withCanonicalIdentity())
            }
        }
    }

    fun fetchCharts(): List<MusicChart> {
        val root = executeJson("https://music.163.com/api/toplist/detail")
        val charts = root.optJSONArray("list") ?: return emptyList()

        return buildList(charts.length()) {
            for (index in 0 until charts.length()) {
                val chart = charts.optJSONObject(index) ?: continue
                val id = chart.optLong("id")
                val name = chart.optString("name").trim()
                if (id <= 0L || name.isBlank()) continue

                val toplistType = chart.optString("ToplistType").takeUnless { it == "null" }.orEmpty()
                val previewJson = chart.optJSONArray("tracks")
                val previewTracks = buildList {
                    if (previewJson != null) {
                        for (previewIndex in 0 until previewJson.length()) {
                            val preview = previewJson.optJSONObject(previewIndex) ?: continue
                            val title = preview.optString("first").trim()
                            if (title.isBlank()) continue
                            add(
                                MusicChartPreviewTrack(
                                    title = title,
                                    artist = preview.optString("second").trim().ifBlank { "未知艺术家" },
                                ),
                            )
                        }
                    }
                }

                add(
                    MusicChart(
                        id = id,
                        name = name,
                        coverUrl = chart.optString("coverImgUrl").toSecureUrl(),
                        description = chart.optString("description").takeUnless { it == "null" }.orEmpty().trim(),
                        updateFrequency = chart.optString("updateFrequency").trim().ifBlank { "定期更新" },
                        trackCount = chart.optInt("trackCount").coerceAtLeast(0),
                        category = classifyChart(name = name, toplistType = toplistType),
                        previewTracks = previewTracks,
                    ),
                )
            }
        }
    }

    fun fetchChartTracks(
        chartId: Long,
        limit: Int = DEFAULT_TRACK_LIMIT,
    ): List<Track> {
        require(chartId > 0L) { "榜单 ID 无效" }
        val safeLimit = limit.coerceIn(1, MAX_TRACK_LIMIT)
        val root = executeJson(
            "https://music.163.com/api/v6/playlist/detail?id=$chartId&n=$safeLimit",
        )
        val playlist = root.optJSONObject("playlist")
            ?: throw IOException("榜单详情返回不完整")
        val tracks = playlist.optJSONArray("tracks") ?: return emptyList()

        return buildList(tracks.length()) {
            for (index in 0 until tracks.length()) {
                val song = tracks.optJSONObject(index) ?: continue
                val sourceId = song.opt("id")?.toString().orEmpty()
                val title = song.optString("name").trim()
                if (sourceId.isBlank() || title.isBlank()) continue

                val artistsJson = song.optJSONArray("ar")
                val artists = buildList {
                    if (artistsJson != null) {
                        for (artistIndex in 0 until artistsJson.length()) {
                            val artist = artistsJson.optJSONObject(artistIndex)?.optString("name").orEmpty().trim()
                            if (artist.isNotBlank()) add(artist)
                        }
                    }
                }
                val album = song.optJSONObject("al")

                add(
                    Track(
                        id = "${TrackSource.NETEASE.storageKey}:$sourceId",
                        source = TrackSource.NETEASE,
                        sourceId = sourceId,
                        title = title,
                        artist = artists.joinToString(", ").ifBlank { "未知艺术家" },
                        album = album?.optString("name").orEmpty().trim(),
                        durationMs = song.optLong("dt").coerceAtLeast(0L),
                        coverUrl = album?.optString("picUrl").orEmpty().toSecureUrl(),
                    ).withCanonicalIdentity(),
                )
            }
        }
    }

    private fun executeJson(url: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", NETEASE_WEB_USER_AGENT)
            .addHeader("Referer", "https://music.163.com/")
            .addHeader("Origin", "https://music.163.com")
            .get()
            .build()

        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("在线榜单请求失败: HTTP ${response.code}")
            }
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) throw IOException("在线榜单返回了空响应")

            val root = runCatching { JSONObject(body) }
                .getOrElse { throw IOException("在线榜单数据格式异常", it) }
            if (root.optInt("code") != 200) {
                throw IOException("在线榜单返回异常状态: ${root.optInt("code")}")
            }
            root
        }
    }

    companion object {
        // Preserve the provider's popularity ranking; musicSize is not popularity.
        internal fun parsePopularArtists(root: JSONObject): List<MusicArtist> {
            val artists = root.optJSONArray("artists") ?: throw IOException("歌手列表返回不完整")
            val seen = mutableSetOf<Long>()
            return buildList {
                for (index in 0 until artists.length()) {
                    val item = artists.optJSONObject(index) ?: continue
                    val id = item.optLong("id")
                    val name = item.optString("name").trim()
                    if (id <= 0 || name.isBlank() || !seen.add(id)) continue
                    val cover = item.optString("img1v1Url").takeUnless { it.isBlank() || it == "null" }
                        ?: item.optString("picUrl").takeUnless { it == "null" }.orEmpty()
                    add(MusicArtist(id, name, cover.toSecureUrl(), index + 1))
                }
            }
        }

        const val DEFAULT_TRACK_LIMIT = 50
        const val MAX_TRACK_LIMIT = 100

        private const val NETEASE_WEB_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        fun classifyChart(
            name: String,
            toplistType: String = "",
        ): MusicChartCategory {
            if (toplistType.isNotBlank()) return MusicChartCategory.OFFICIAL

            val normalizedName = name.lowercase()
            val globalKeywords = listOf(
                "billboard", "beatport", "itunes", "oricon", "uk榜", "英国榜", "美国榜",
                "法国榜", "德国榜", "俄罗斯榜", "日本榜", "全球榜",
            )
            val regionKeywords = listOf(
                "欧美", "日语", "韩语", "俄语", "越南", "泰语", "粤语", "华语", "港台",
            )
            val styleKeywords = listOf(
                "说唱", "摇滚", "民谣", "电音", "电子", "古典", "acg", "国风", "游戏",
                "二次元", "爵士", "蓝调", "乡村", "r&b", "嘻哈",
            )

            return when {
                globalKeywords.any(normalizedName::contains) -> MusicChartCategory.GLOBAL
                regionKeywords.any(normalizedName::contains) -> MusicChartCategory.REGION
                styleKeywords.any(normalizedName::contains) -> MusicChartCategory.STYLE
                else -> MusicChartCategory.SCENE
            }
        }
    }
}

private fun String.toSecureUrl(): String = replace("http://", "https://")
