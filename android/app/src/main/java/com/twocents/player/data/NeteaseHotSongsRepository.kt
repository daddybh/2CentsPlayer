package com.twocents.player.data

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 汇总网易云各热门榜单（热歌/飙升/新歌/曲风榜等）的歌曲，作为 DeepSeek 相似度推荐的候选池。
 *
 * 之前 DeepSeek 只拿得到 3 首种子歌，无法表达多峰兴趣；现在把「用户口味画像 + 网易热门歌曲池」
 * 一起交给模型做相似度挑选。结果带 30 分钟缓存，榜单并发拉取，避免每次补歌都重新等待。
 */
class NeteaseHotSongsRepository(
    private val chartsRepository: MusicChartsRepository = MusicChartsRepository(),
    private val maxCharts: Int = MAX_HOT_CHARTS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private var cachedTracks: List<Track> = emptyList()
    private var cachedAtMs: Long = 0L

    @Synchronized
    fun fetchHotTracks(limit: Int = DEFAULT_POOL_LIMIT): List<Track> {
        val safeLimit = limit.coerceIn(1, MAX_POOL_LIMIT)
        val nowMs = clock()
        if (cachedTracks.isNotEmpty() && nowMs - cachedAtMs in 0L..CACHE_TTL_MS) {
            return cachedTracks.take(safeLimit)
        }

        val fetched = runCatching { fetchFreshTracks() }.getOrDefault(emptyList())
        if (fetched.isNotEmpty()) {
            cachedTracks = fetched
            cachedAtMs = nowMs
        }
        return fetched.take(safeLimit)
    }

    private fun fetchFreshTracks(): List<Track> {
        val charts = chartsRepository.fetchCharts()
        val hotCharts = charts.filter { chart -> isHotChart(chart.name) }
        val selectedCharts = (hotCharts.ifEmpty { charts }).take(maxCharts)
        if (selectedCharts.isEmpty()) return emptyList()

        val executor = Executors.newFixedThreadPool(
            selectedCharts.size.coerceAtMost(MAX_PARALLEL_FETCHES),
        )
        try {
            val futures = selectedCharts.map { chart ->
                executor.submit<List<Track>> {
                    runCatching {
                        chartsRepository.fetchChartTracks(chart.id, CHART_TRACK_LIMIT)
                    }.getOrDefault(emptyList())
                }
            }
            val merged = LinkedHashMap<String, Track>()
            futures.forEach { future ->
                val tracks = runCatching { future.get(FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    .getOrDefault(emptyList())
                tracks.forEach { track ->
                    val key = track.radioStableTrackKey().ifBlank { track.id }
                    if (key.isNotBlank()) {
                        merged.putIfAbsent(key, track)
                    }
                }
            }
            return merged.values.toList()
        } finally {
            executor.shutdown()
        }
    }

    private fun isHotChart(name: String): Boolean {
        return HOT_CHART_KEYWORDS.any { keyword -> name.contains(keyword) }
    }

    companion object {
        const val DEFAULT_POOL_LIMIT = 60
        const val MAX_POOL_LIMIT = 200

        private const val MAX_HOT_CHARTS = 10
        private const val MAX_PARALLEL_FETCHES = 4
        private const val CHART_TRACK_LIMIT = 50
        private const val FETCH_TIMEOUT_SECONDS = 12L
        private const val CACHE_TTL_MS = 30L * 60L * 1000L
        private val HOT_CHART_KEYWORDS = listOf(
            "热歌", "飙升", "新歌", "原创", "热销", "流行", "华语", "欧美",
            "港台", "日韩", "说唱", "电音", "民谣", "摇滚", "古风", "ACG",
        )
    }
}
