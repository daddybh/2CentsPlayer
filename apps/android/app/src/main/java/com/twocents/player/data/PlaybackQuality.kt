package com.twocents.player.data

const val MIN_EXPECTED_FULL_TRACK_DURATION_MS: Long = 60_000L
const val MIN_DURATION_CONSISTENCY_PERCENT: Long = 70L

fun isSuspiciousPlaybackDuration(
    catalogDurationMs: Long,
    resolvedDurationMs: Long,
): Boolean {
    if (resolvedDurationMs <= 0L) return false
    if (catalogDurationMs <= 0L) {
        return resolvedDurationMs < MIN_EXPECTED_FULL_TRACK_DURATION_MS
    }

    val isUnexpectedlyShort =
        catalogDurationMs >= MIN_EXPECTED_FULL_TRACK_DURATION_MS &&
            resolvedDurationMs < MIN_EXPECTED_FULL_TRACK_DURATION_MS
    val isLargeDurationMismatch =
        catalogDurationMs >= 90_000L &&
            resolvedDurationMs * 100L < catalogDurationMs * MIN_DURATION_CONSISTENCY_PERCENT

    return isUnexpectedlyShort || isLargeDurationMismatch
}

// Highest supported plain-audio tier first; complete provider downgrades are accepted.
internal val PREFERRED_PLAYBACK_LEVELS = listOf("lossless", "exhigh", "standard")
internal val PREFERRED_KUWO_FORMATS = listOf("format=flac&br=2000kflac", "format=mp3&br=320kmp3", "format=mp3")

/** Describes the selected encoded audio stream, never the requested quality tier. */
data class AudioQualityInfo(
    val codec: String,
    val bitRate: Int = 0,
    val sampleRate: Int = 0,
    val bitDepth: Int = 0,
) {
    val summary: String
        get() {
            val lossless = codec in setOf("FLAC", "ALAC", "PCM")
            val tier = when {
                lossless -> "无损"
                codec == "MP3" && bitRate >= 256_000 -> "高音质"
                codec == "MP3" && bitRate >= 160_000 -> "较高音质"
                codec == "MP3" && bitRate > 0 -> "标准音质"
                else -> null
            }
            val resolution = listOfNotNull(
                bitDepth.takeIf { lossless && it > 0 }?.let { "$it-bit" },
                sampleRate.takeIf { it > 0 }?.let { "${(it / 1000.0).toString().removeSuffix(".0")} kHz" },
            ).joinToString(" / ").takeIf { it.isNotBlank() }
            return listOfNotNull(
                tier, codec,
                bitRate.takeIf { !lossless && it > 0 }?.let { "${(it + 500) / 1000} kbps" },
                resolution,
            ).joinToString(" · ")
        }
}
