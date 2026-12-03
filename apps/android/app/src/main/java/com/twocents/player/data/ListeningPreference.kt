package com.twocents.player.data

import kotlin.math.exp
import kotlin.math.ln

internal fun listeningStage(e: PreferenceMemory.Evidence): String {
    val heard = e.observedPlayedMs ?: return "unknown"
    val duration = e.durationMs ?: 0
    return when {
        duration > 0 && heard.toDouble() / duration >= 0.7 -> "late"
        heard < 30_000 -> "early"
        else -> "middle"
    }
}

data class ListeningPreference(val affinity: Double = 0.0, val intent: Double = 0.0, val fatigue: Double = 0.0) {
    val adjustment: Int get() = (affinity + intent - fatigue).toInt()
    fun prompt() = "喜爱=${affinity.toInt()} 当前兴趣=${intent.toInt()} 疲劳=${fatigue.toInt()}（启发式分数，非概率）"
}

fun TasteProfile.preferenceFor(track: Track, now: Long): ListeningPreference {
    val evidence = memory?.let { it.today + it.summaries }.orEmpty().filter { it.lastMs <= now }
    val key = track.radioStableTrackKey()
    val artist = track.artist.preferenceArtistKey()
    val song = evidence.filter { radioStableTrackKey(it.subject, it.artist) == key }
    fun decay(time: Long, halfHours: Double) = exp(-ln(2.0) * (now - time).coerceAtLeast(0) / (halfHours * 3_600_000))
    fun positive(kind: String) = kind in setOf("STRONG_POSITIVE", "REPLAY_POSITIVE", "POSITIVE")
    val reset = song.filter { it.kind == "undoNegative" || it.kind == "REPLAY_POSITIVE" }.maxOfOrNull { it.lastMs } ?: Long.MIN_VALUE
    val replayTimes = song.filter { it.kind == "REPLAY_POSITIVE" }.map { it.lastMs }.distinct().sorted()
    val gaps = replayTimes.zipWithNext { a, b -> ((b - a) / 3_600_000.0).coerceIn(0.5, 48.0) }
    val fatigueHours = (6.0 * 5 + gaps.sum()) / (5 + gaps.size)
    var affinity = 0.0
    var fatigue = 0.0
    for (event in song) {
        val strength = ln(1.0 + event.count.coerceAtMost(20)) / ln(2.0)
        affinity += when (event.kind) {
            "STRONG_POSITIVE" -> 16 * decay(event.lastMs, 24.0 * 90)
            "REPLAY_POSITIVE" -> 20 * decay(event.lastMs, 24.0 * 14)
            "POSITIVE" -> 5 * decay(event.lastMs, 24.0 * 7)
            else -> 0.0
        } * strength
        if (event.lastMs > reset) fatigue += when (event.kind) {
            "play" -> 16 * decay(event.lastMs, fatigueHours)
            "MILD_NEGATIVE" -> (when (listeningStage(event)) { "early" -> 28; "late" -> 2; "middle" -> 12; else -> 8 }) * decay(event.lastMs, fatigueHours)
            else -> 0.0
        } * strength
    }
    // Search is interest, not a declaration of liking. Missing evidence stays unknown.
    var intent = evidence.filter { it.kind == "search" &&
        (it.subject.equals(track.artist, true) || it.subject.equals(track.title, true)) }
        .sumOf { 10 * decay(it.lastMs, 6.0) }
    intent += evidence.filter { it.artist.preferenceArtistKey() == artist && positive(it.kind) }
        .sumOf { (if (it.kind == "REPLAY_POSITIVE") 12 else 4) * decay(it.lastMs, 6.0) }
    return ListeningPreference(affinity.coerceAtMost(35.0), intent.coerceAtMost(25.0), fatigue.coerceAtMost(60.0))
}

private fun String.preferenceArtistKey() = split(',', '、', '/', '&').first().trim().lowercase()
