package com.twocents.player.data

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

/** The same golden fixtures are exercised by packages/PlayerCore on iOS. */
class SharedContractTest {
    private fun fixture(name: String): JSONArray {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("$name.json"))
        return stream.bufferedReader().use { JSONArray(it.readText()) }
    }

    @Test
    fun trackIdentityMatchesSharedContract() {
        val cases = fixture("track-identity")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val input = case.getJSONObject("input")
            val track = Track(
                id = input.getString("id"),
                source = TrackSource.fromStorageKey(input.getString("source")),
                sourceId = input.getString("sourceId"),
                title = input.getString("title"),
                artist = input.getString("artist"),
            ).withCanonicalIdentity()
            assertEquals(case.getString("canonicalId"), track.id)
            assertEquals(case.getString("sourceId"), track.sourceId)
        }
    }

    @Test
    fun playbackQualityMatchesSharedContract() {
        val cases = fixture("playback-quality")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val accepted = !case.getBoolean("isPreview") && !isSuspiciousPlaybackDuration(
                catalogDurationMs = case.getLong("catalogMs"),
                resolvedDurationMs = case.getLong("resolvedMs"),
            )
            assertEquals(case.toString(), case.getBoolean("accepted"), accepted)
        }
    }
}
