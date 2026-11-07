package com.twocents.player.data

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioQualityInfoTest {
    @Test
    fun reportsActualLosslessResolutionWithoutInventingBitrate() {
        assertEquals("无损 · FLAC · 24-bit / 48 kHz", AudioQualityInfo("FLAC", sampleRate = 48000, bitDepth = 24).summary)
        assertEquals("无损 · FLAC · 44.1 kHz", AudioQualityInfo("FLAC", sampleRate = 44100).summary)
    }

    @Test
    fun mp3QualityUsesActualBitrateAndLeavesUnknownUnclassified() {
        assertEquals("高音质 · MP3 · 320 kbps · 44.1 kHz", AudioQualityInfo("MP3", 320000, 44100).summary)
        assertEquals("标准音质 · MP3 · 128 kbps", AudioQualityInfo("MP3", 128012).summary)
        assertEquals("MP3 · 44.1 kHz", AudioQualityInfo("MP3", sampleRate = 44100).summary)
    }
}
