package com.twocents.player.data

enum class RadioFeedbackType {
    STRONG_POSITIVE,
    POSITIVE,
    MILD_NEGATIVE,
    STRONG_NEGATIVE,
    REPLAY_POSITIVE,
}

enum class RadioBoundaryState {
    BALANCED,
    EXPANDING,
    RECOVERING,
}

enum class RadioCandidateBucket {
    SAFE,
    ADJACENT,
    SURPRISE,
}

data class RadioFeedbackEvent(
    val trackId: String,
    val artistKey: String,
    val type: RadioFeedbackType,
    val timestampMs: Long,
    val title: String = "",
    val artist: String = "",
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    val observedPlayedMs: Long? = null,
    val origin: String = "unknown",
)

data class RadioExposureEvent(
    val trackId: String,
    val artistKey: String,
    val timestampMs: Long,
    val stableTrackKey: String = "",
    val title: String = "",
    val artist: String = "",
)

fun RadioFeedbackType.tasteWeight(): Int = when (this) {
    RadioFeedbackType.STRONG_POSITIVE,
    RadioFeedbackType.REPLAY_POSITIVE,
    RadioFeedbackType.STRONG_NEGATIVE,
    -> 2

    RadioFeedbackType.POSITIVE,
    RadioFeedbackType.MILD_NEGATIVE,
    -> 1
}

/**
 * 长期累计口味画像：跨会话聚合，不随短期反馈窗口过期，用于让推荐模型真正"越用越懂"。
 * 只保留可读的歌手名/歌名，避免把内部 ID 直接喂给模型。
 */
data class TasteArtistStat(
    val key: String,
    val name: String,
    val positiveScore: Int = 0,
    val negativeScore: Int = 0,
    val playCount: Int = 0,
    val lastUpdatedMs: Long = 0L,
)

data class TasteTrackRef(
    val key: String,
    val title: String,
    val artist: String,
    val positive: Boolean,
    val lastUpdatedMs: Long = 0L,
)

data class TasteProfile(
    val artists: List<TasteArtistStat> = emptyList(),
    val tracks: List<TasteTrackRef> = emptyList(),
    val updatedAtMs: Long = 0L,
    val memoryPrompt: String = "",
    val recentSearchQueries: List<String> = emptyList(),
    val memory: PreferenceMemory? = null,
) {
    val isUsable: Boolean
        get() = artists.any { it.name.isNotBlank() } || tracks.any { it.title.isNotBlank() }
}

fun TasteProfile.toPromptLines(
    nowMs: Long = System.currentTimeMillis(),
    maxArtists: Int = MAX_TASTE_PROMPT_ARTISTS,
    maxTracks: Int = MAX_TASTE_PROMPT_TRACKS,
): String {
    if (!isUsable) return ""

    val likedArtists = artists
        .filter { it.name.isNotBlank() && it.positiveScore > it.negativeScore }
        .sortedWith(compareByDescending<TasteArtistStat> { it.positiveScore - it.negativeScore }
            .thenByDescending { it.lastUpdatedMs })
        .take(maxArtists)
    val dislikedArtists = artists
        .filter { it.name.isNotBlank() && it.negativeScore > it.positiveScore }
        .sortedWith(compareByDescending<TasteArtistStat> { it.negativeScore - it.positiveScore }
            .thenByDescending { it.lastUpdatedMs })
        .take(maxArtists)
    val likedTracks = tracks
        .filter { it.positive && it.title.isNotBlank() }
        .sortedByDescending(TasteTrackRef::lastUpdatedMs)
        .take(maxTracks)
    val dislikedTracks = tracks
        .filter { !it.positive && it.title.isNotBlank() }
        .sortedByDescending(TasteTrackRef::lastUpdatedMs)
        .take(maxTracks)

    return buildString {
        appendLine("【长期口味画像】（基于保留的历史行为摘要，历史偏好不代表本次意图）")
        if (likedArtists.isNotEmpty()) {
            appendLine("偏爱的歌手：")
            likedArtists.forEach { artist ->
                appendLine("- ${artist.name}（正向 ${artist.positiveScore}，播放 ${artist.playCount} 次，${relativeTimeLabel(artist.lastUpdatedMs, nowMs)}）")
            }
        }
        if (dislikedArtists.isNotEmpty()) {
            appendLine("不太接受的歌手：")
            dislikedArtists.forEach { artist ->
                appendLine("- ${artist.name}（负向 ${artist.negativeScore}，${relativeTimeLabel(artist.lastUpdatedMs, nowMs)}）")
            }
        }
        if (likedTracks.isNotEmpty()) {
            appendLine("最近喜欢/听完的歌：")
            likedTracks.forEach { track ->
                appendLine("- ${track.title} - ${track.artist}（${relativeTimeLabel(track.lastUpdatedMs, nowMs)}）")
            }
        }
        if (dislikedTracks.isNotEmpty()) {
            appendLine("最近跳过的歌：")
            dislikedTracks.forEach { track ->
                appendLine("- ${track.title} - ${track.artist}（${relativeTimeLabel(track.lastUpdatedMs, nowMs)}）")
            }
        }
    }.trim()
}

private fun relativeTimeLabel(
    timestampMs: Long,
    nowMs: Long,
): String {
    if (timestampMs <= 0L) return "时间未知"
    val elapsedMs = (nowMs - timestampMs).coerceAtLeast(0L)
    return when {
        elapsedMs < 60_000L -> "刚刚"
        elapsedMs < 60L * 60_000L -> "${elapsedMs / 60_000L} 分钟前"
        elapsedMs < 24L * 60L * 60_000L -> "${elapsedMs / (60L * 60_000L)} 小时前"
        else -> "${elapsedMs / (24L * 60L * 60_000L)} 天前"
    }
}

private const val MAX_TASTE_PROMPT_ARTISTS = 12
private const val MAX_TASTE_PROMPT_TRACKS = 12

data class RadioHistorySnapshot(
    val evaluatedAtMs: Long = System.currentTimeMillis(),
    val events: List<RadioFeedbackEvent> = emptyList(),
    val positiveTrackIds: Set<String> = emptySet(),
    val negativeTrackIds: Set<String> = emptySet(),
    val positiveArtistKeys: Set<String> = emptySet(),
    val negativeArtistKeys: Set<String> = emptySet(),
    val recentTrackIds: List<String> = emptyList(),
    val recentTrackKeys: List<String> = emptyList(),
    val recentArtistKeys: List<String> = emptyList(),
    val tasteProfile: TasteProfile = TasteProfile(),
    val listeningContext: RadioListeningContext = RadioListeningContext(nowMs = evaluatedAtMs),
)

fun radioStableTrackKey(title: String, artist: String): String {
    val normalizedTitle = title.lowercase().filter(Char::isLetterOrDigit)
    val normalizedArtist = artist
        .split(',', '、', '/', '&')
        .firstOrNull()
        .orEmpty()
        .lowercase()
        .filter(Char::isLetterOrDigit)
    return if (normalizedTitle.isBlank()) "" else "$normalizedTitle::$normalizedArtist"
}

fun Track.radioStableTrackKey(): String = radioStableTrackKey(title, artist)

data class RadioWaveTargets(
    val safeCount: Int,
    val adjacentCount: Int,
    val surpriseCount: Int,
) {
    val totalCount: Int
        get() = safeCount + adjacentCount + surpriseCount
}

data class RadioSessionState(
    val sessionId: Long,
    val startedAtMs: Long = System.currentTimeMillis(),
    val queuedRecommendations: List<AiRecommendedTrack> = emptyList(),
    val playedTrackIds: Set<String> = emptySet(),
    val skippedTrackIds: Set<String> = emptySet(),
    val unavailableTrackIds: Set<String> = emptySet(),
    val favoritedTrackIds: Set<String> = emptySet(),
    val boundaryState: RadioBoundaryState = RadioBoundaryState.BALANCED,
    val statusLabel: String = "探索中",
    val isLoadingMore: Boolean = false,
    val lastAutoAppendRemainingCount: Int = -1,
    val nextAutoRetryAtMs: Long = 0L,
    val consecutiveLowYieldCount: Int = 0,
    val usedSeedIds: Set<String> = emptySet(),
    val recentSeedIds: List<String> = emptyList(),
    /** 本次电台连续早跳次数；≥2 时视为方向不对，立即换方向。 */
    val consecutiveEarlySkips: Int = 0,
    /** 本次电台中被连续早跳的歌手，换方向时避开。 */
    val rejectedArtistKeys: Set<String> = emptySet(),
    val earlySkipsByArtist: Map<String, Int> = emptyMap(),
    /** 换方向时作废、从未播放的推荐；本次电台内不再推回来。 */
    val discardedTrackIds: Set<String> = emptySet(),
    /** 模型对用户此刻诉求的概括，展示给用户。 */
    val intentLabel: String = "",
)
