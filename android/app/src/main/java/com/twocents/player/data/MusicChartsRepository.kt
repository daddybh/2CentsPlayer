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

class MusicChartsRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .build(),
) {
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
