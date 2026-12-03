package com.twocents.player.data

/**
 * 电台 v3 的「此刻」理解：把普通播放与电台播放、搜索、跳过合成一份有界的近期上下文。
 *
 * 设计要点（来自真机日志复盘）：
 * - 刚听过的歌（任意来源，12 小时内）不再由电台重放；用户刚搜索并听完的歌被电台再推一遍，是早跳的主要来源。
 * - 早跳（<30 秒）在 14 天内不再推荐，中段跳过 3 天，30 天内跳过两次以上 30 天；后段跳过视为听完。
 * - 最近 3 小时完整听完的歌手是「当前兴趣」，最近 3 小时连续早跳且无听完的歌手是「当前排斥」。
 */
data class RadioListeningContext(
    val nowMs: Long = System.currentTimeMillis(),
    val steer: RadioSteer? = null,
    val recentCompletions: List<RadioContextTrack> = emptyList(),
    val recentEarlySkips: List<RadioContextTrack> = emptyList(),
    val recentSearches: List<String> = emptyList(),
    val searchTimes: Map<String, Long> = emptyMap(),
    val hotArtistKeys: List<String> = emptyList(),
    val coldArtistKeys: Set<String> = emptySet(),
    val heardRecentlyKeys: Set<String> = emptySet(),
    val suppressedKeys: Set<String> = emptySet(),
    val unplayableKeys: Set<String> = emptySet(),
    val playCountsByKey: Map<String, Int> = emptyMap(),
    /** 近期播放过的歌曲键 → 曲库 ID，用于把普通播放的听完歌曲当作相似检索种子。 */
    val trackIdsByKey: Map<String, String> = emptyMap(),
) {
    /** 不能再进入本轮候选的歌曲键（跨音源、跨版本，见 [radioBaseTrackKey]）。 */
    val blockedKeys: Set<String>
        get() = heardRecentlyKeys + suppressedKeys + unplayableKeys
}

data class RadioContextTrack(
    val title: String,
    val artist: String,
    val timestampMs: Long,
    val origin: String = "unknown",
) {
    val key: String get() = radioBaseTrackKey(title, artist)
    val artistKey: String get() = radioPrimaryArtistKey(artist)
}

/** 用户明确表达的收听诉求：预设（放松、粤语…）或一句自定义描述。 */
data class RadioSteer(
    val label: String,
    val prompt: String,
    val searchQuery: String = "",
    val prefersNovelty: Boolean = false,
    val setAtMs: Long = System.currentTimeMillis(),
) {
    fun isActiveAt(nowMs: Long): Boolean = label.isNotBlank() && nowMs - setAtMs in 0..STEER_TTL_MS

    companion object {
        const val STEER_TTL_MS = 6L * 60L * 60L * 1000L

        val PRESETS: List<RadioSteer> = listOf(
            RadioSteer("放松", "轻松舒缓、低能量、适合放松休息", "轻音乐 放松", setAtMs = 0L),
            RadioSteer("专注", "无人声或人声很少、平稳不抢注意力、适合工作学习", "纯音乐 专注", setAtMs = 0L),
            RadioSteer("提神", "节奏明快、能量高、让人精神起来", "节奏感 燃", setAtMs = 0L),
            RadioSteer("粤语", "以粤语歌曲为主", "粤语经典", setAtMs = 0L),
            RadioSteer("怀旧", "90 年代到 00 年代的经典老歌", "经典老歌", setAtMs = 0L),
            RadioSteer("新鲜感", "多推荐我没听过的歌手和歌曲，熟悉歌手少一点，但风格要在我能接受的范围", "", prefersNovelty = true, setAtMs = 0L),
        )

        fun custom(text: String, nowMs: Long): RadioSteer {
            val trimmed = text.trim().take(MAX_CUSTOM_LENGTH)
            return RadioSteer(label = trimmed, prompt = trimmed, searchQuery = trimmed.take(24), setAtMs = nowMs)
        }

        fun preset(label: String, nowMs: Long): RadioSteer? = PRESETS.firstOrNull { it.label == label }?.copy(setAtMs = nowMs)

        private const val MAX_CUSTOM_LENGTH = 60
    }
}

fun radioPrimaryArtistKey(artist: String): String = artist
    .split(',', '、', '/', '&', '，')
    .firstOrNull()
    .orEmpty()
    .trim()
    .lowercase()

private val BRACKETED = Regex("""[(（\[【][^)）\]】]*[)）\]】]""")

/**
 * 版本无关的歌曲键：去掉括号内的版本说明（Live、DEMO 版、综艺片尾曲…）。
 * 用于「听过/跳过/放不了」的拦截，避免同一首歌换个版本又被推回来。
 */
fun radioBaseTrackKey(title: String, artist: String): String {
    val base = title.replace(BRACKETED, " ").substringBefore(" - ").lowercase().filter(Char::isLetterOrDigit)
    if (base.isBlank()) return radioStableTrackKey(title, artist)
    return "$base::${radioPrimaryArtistKey(artist).filter(Char::isLetterOrDigit)}"
}

fun Track.radioBaseTrackKey(): String = radioBaseTrackKey(title, artist)

private val POSITIVE_KINDS = setOf("POSITIVE", "STRONG_POSITIVE", "REPLAY_POSITIVE")

object RadioListeningContextBuilder {
    const val HOUR_MS = 60L * 60L * 1000L
    const val DAY_MS = 24L * HOUR_MS
    const val CONTEXT_WINDOW_MS = 3L * HOUR_MS
    const val SEARCH_WINDOW_MS = 6L * HOUR_MS
    const val HEARD_RECENTLY_MS = 12L * HOUR_MS
    const val EARLY_SKIP_SUPPRESS_MS = 14L * DAY_MS
    const val MID_SKIP_SUPPRESS_MS = 3L * DAY_MS
    const val REPEATED_SKIP_SUPPRESS_MS = 30L * DAY_MS
    const val EARLY_SKIP_MS = 30_000L

    fun build(
        nowMs: Long,
        memory: PreferenceMemory?,
        events: List<RadioFeedbackEvent>,
        exposures: List<RadioExposureEvent>,
        unplayableKeys: Set<String> = emptySet(),
        steer: RadioSteer? = null,
    ): RadioListeningContext {
        val evidence = memory?.let { it.today + it.summaries }.orEmpty()
            .filter { it.lastMs <= nowMs && it.subject.isNotBlank() }
        val signals = buildList {
            evidence.forEach { e ->
                if (e.kind == "search") return@forEach
                add(Signal(e.kind, e.subject, e.artist, e.lastMs, stageOf(e.observedPlayedMs ?: e.positionMs, e.durationMs), e.origin, e.count))
            }
            // 电台事件有更长的保留期，补上内存摘要可能丢掉的跳过。
            events.forEach { e ->
                if (e.title.isBlank()) return@forEach
                add(Signal(e.type.name, e.title, e.artist, e.timestampMs, stageOf(e.observedPlayedMs ?: e.positionMs, e.durationMs), e.origin, 1))
            }
        }.distinctBy { listOf(it.kind, it.key, it.timestampMs / 1000) }

        val undoAtByKey = evidence.filter { it.kind == "undoNegative" }
            .groupBy { radioBaseTrackKey(it.subject, it.artist) }
            .mapValues { (_, items) -> items.maxOf { it.lastMs } }

        val skipsByKey = signals.filter { it.kind == "MILD_NEGATIVE" || it.kind == "STRONG_NEGATIVE" }
            .filter { it.timestampMs > (undoAtByKey[it.key] ?: Long.MIN_VALUE) }
            .groupBy { it.key }
        val suppressed = skipsByKey.filter { (_, skips) ->
            skips.any { skip ->
                val age = nowMs - skip.timestampMs
                when {
                    skip.kind == "STRONG_NEGATIVE" -> age <= REPEATED_SKIP_SUPPRESS_MS
                    skip.stage == "early" -> age <= EARLY_SKIP_SUPPRESS_MS
                    skip.stage == "late" -> false
                    else -> age <= MID_SKIP_SUPPRESS_MS
                }
            } || skips.count { it.stage != "late" && nowMs - it.timestampMs <= REPEATED_SKIP_SUPPRESS_MS } >= 2
        }.keys

        val heardRecently = buildSet {
            exposures.filter { nowMs - it.timestampMs in 0..HEARD_RECENTLY_MS }.forEach { exposure ->
                exposureKey(exposure).takeIf(String::isNotBlank)?.let(::add)
            }
            signals.filter { nowMs - it.timestampMs in 0..HEARD_RECENTLY_MS && it.kind in POSITIVE_KINDS + "play" }
                .forEach { add(it.key) }
        }

        val windowStart = nowMs - CONTEXT_WINDOW_MS
        val windowSignals = signals.filter { it.timestampMs in windowStart..nowMs }
        val completions = windowSignals.filter { it.kind in POSITIVE_KINDS || it.kind == "MILD_NEGATIVE" && it.stage == "late" }
            .sortedByDescending { it.timestampMs }
            .distinctBy { it.key }
        val earlySkips = windowSignals.filter { (it.kind == "MILD_NEGATIVE" && it.stage == "early") || it.kind == "STRONG_NEGATIVE" }
            .sortedByDescending { it.timestampMs }
            .distinctBy { it.key }
            .filter { skip -> completions.none { it.key == skip.key && it.timestampMs > skip.timestampMs } }

        val completionCountByArtist = completions.groupingBy { it.artistKey }.eachCount()
        val strongArtists = windowSignals.filter { it.kind == "REPLAY_POSITIVE" || it.kind == "STRONG_POSITIVE" }
            .map { it.artistKey }.toSet()
        val hotArtists = completionCountByArtist
            .filter { (artist, count) -> artist.isNotBlank() && (count >= 2 || artist in strongArtists) }
            .entries.sortedByDescending { it.value }
            .map { it.key }
        val coldArtists = earlySkips.groupBy { it.artistKey }
            .filter { (artist, skips) -> artist.isNotBlank() && skips.size >= 2 && (completionCountByArtist[artist] ?: 0) == 0 }
            .keys

        val searchEvidence = evidence.filter { it.kind == "search" && nowMs - it.lastMs in 0..SEARCH_WINDOW_MS }
            .sortedByDescending { it.lastMs }
        val searches = searchEvidence.map { it.subject.trim() }
            .filter(String::isNotBlank)
            .distinct()
            .take(3)
        val searchTimes = searches.associateWith { query -> searchEvidence.first { it.subject.trim() == query }.lastMs }

        val playCounts = exposures.filter { nowMs - it.timestampMs in 0..(3 * DAY_MS) }
            .groupingBy { exposureKey(it) }
            .eachCount()
        val trackIds = exposures.sortedBy { it.timestampMs }
            .associate { exposureKey(it) to it.trackId }

        return RadioListeningContext(
            nowMs = nowMs,
            steer = steer?.takeIf { it.isActiveAt(nowMs) },
            recentCompletions = completions.take(10).map { it.toContextTrack() },
            recentEarlySkips = earlySkips.take(8).map { it.toContextTrack() },
            recentSearches = searches,
            searchTimes = searchTimes,
            hotArtistKeys = hotArtists.take(4),
            coldArtistKeys = coldArtists,
            heardRecentlyKeys = heardRecently - "",
            suppressedKeys = suppressed - "",
            unplayableKeys = unplayableKeys,
            playCountsByKey = playCounts,
            trackIdsByKey = trackIds,
        )
    }

    private fun exposureKey(exposure: RadioExposureEvent): String =
        if (exposure.title.isNotBlank()) radioBaseTrackKey(exposure.title, exposure.artist) else exposure.stableTrackKey

    fun stageOf(heardMs: Long?, durationMs: Long?): String {
        val heard = heardMs ?: return "unknown"
        val duration = durationMs ?: 0L
        return when {
            duration > 0 && heard.toDouble() / duration >= 0.7 -> "late"
            heard < EARLY_SKIP_MS -> "early"
            else -> "middle"
        }
    }

    private data class Signal(
        val kind: String,
        val title: String,
        val artist: String,
        val timestampMs: Long,
        val stage: String,
        val origin: String,
        val count: Int,
    ) {
        val key: String = radioBaseTrackKey(title, artist)
        val artistKey: String = radioPrimaryArtistKey(artist)
        fun toContextTrack() = RadioContextTrack(title, artist, timestampMs, origin)
    }
}
