package com.twocents.player.data

import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Proxy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kotlin is the reference implementation. Explicit fixture generation is opt-in. */
class RadioParityContractTest {
    @Test fun androidMatchesSharedRadioCases() {
        val update = System.getenv("RADIO_PARITY_UPDATE")?.takeIf { it.isNotBlank() }?.let(::File)
        val root = JSONObject(update?.readText() ?: requireNotNull(javaClass.classLoader?.getResourceAsStream("radio-parity.json")).bufferedReader().use { it.readText() })
        val now = root.getLong("nowMs")
        root.getJSONArray("feedback").objects().forEach { input ->
            val result = JSONObject().put("skip", classifySkip(input.getLong("positionMs"), input.getLong("durationMs")).name)
                .put("completion", classifyCompletion(input.getLong("positionMs"), input.getLong("durationMs"))?.name ?: JSONObject.NULL)
            check(input, result, update)
        }
        root.getJSONArray("histories").objects().forEach { input ->
            val store = history(input, now)
            check(input, historyJson(store.loadSnapshot(now), store.loadRecentSeedIds()), update)
        }
        root.getJSONArray("rules").objects().forEach { input ->
            val store = history(input, now)
            val history = store.loadSnapshot(now)
            val rawSession = input.getJSONObject("session")
            val session = RadioSessionState(sessionId = 1,
                queuedRecommendations = rawSession.optJSONArray("queuedRecommendations").objects().map { AiRecommendedTrack(track(it.getJSONObject("track")), it.optString("reason")) },
                playedTrackIds = rawSession.strings("playedTrackIds").toSet(), skippedTrackIds = rawSession.strings("skippedTrackIds").toSet(),
                unavailableTrackIds = rawSession.strings("unavailableTrackIds").toSet(), favoritedTrackIds = rawSession.strings("favoritedTrackIds").toSet(),
                recentSeedIds = rawSession.strings("recentSeedIds"), usedSeedIds = rawSession.strings("usedSeedIds").toSet())
            val request = RadioRecommendationPlanner().buildRequest(input.getJSONArray("favorites").objects().map(::track), history, session)
            val candidates = input.getJSONArray("candidates").objects().map { item ->
                RadioResolvedCandidate(AiRecommendedTrack(track(item.getJSONObject("track")), item.optString("reason")),
                    RadioCandidateBucket.valueOf(item.getString("bucket").uppercase()), item.strings("matchedSeedIds").toSet(),
                    item.strings("retrievalSources").toSet(), sourceRank = item.getInt("sourceRank"))
            }
            val ranked = RadioCandidateScorer().score(candidates, request)
            val composed = RadioQueueComposer().compose(session.queuedRecommendations, ranked, request.boundaryState)
            val result = JSONObject().put("seeds", JSONArray(request.favoriteSeeds.map { it.id })).put("boundary", request.boundaryState.name)
                .put("targets", JSONArray(listOf(request.waveTargets.safeCount, request.waveTargets.adjacentCount, request.waveTargets.surpriseCount)))
                .put("ranked", JSONArray(ranked.map { JSONObject().put("id", it.recommendation.track.id).put("score", it.score).put("stableKey", it.stableKey) }))
                .put("queue", JSONArray(composed.map { it.recommendation.track.id }))
                .put("avoidTrackIds", JSONArray(request.avoidTrackIds.sorted())).put("negativeTrackIds", JSONArray(request.negativeTrackIds.sorted()))
            check(input, result, update)
        }
        if (update != null) update.writeText(root.toString(2) + "\n")
    }

    private fun history(input: JSONObject, now: Long): RadioHistoryStore {
        var clock = now
        val store = RadioHistoryStore(preferences()) { clock }
        input.getJSONArray("operations").objects().forEach { op ->
            clock = op.optLong("timestampMs", now)
            when (op.getString("action")) {
                "feedback" -> {
                    val track = track(op.getJSONObject("track"))
                    val event = RadioFeedbackEvent(track.id, artistKey(track.artist), RadioFeedbackType.valueOf(op.getString("type")), clock, track.title, track.artist)
                    if (op.getBoolean("inRadio")) store.recordEvent(event) else store.recordTasteFeedback(event)
                }
                "exposure" -> {
                    val track = track(op.getJSONObject("track"))
                    val event = RadioExposureEvent(track.id, artistKey(track.artist), clock, track.radioStableTrackKey(), track.title, track.artist)
                    if (op.getBoolean("inRadio")) store.recordExposure(event) else store.recordTasteExposure(event)
                }
                "undo" -> store.removeLatestNegativeEvent(op.getString("trackId"))
                "seeds" -> store.recordSeedExposure(op.strings("ids"))
            }
        }
        clock = now
        return store
    }
    private fun historyJson(s: RadioHistorySnapshot, seeds: List<String>) = JSONObject()
        .put("events", JSONArray(s.events.map { "${it.trackId}|${it.type.name}" }))
        .put("positiveTrackIds", JSONArray(s.positiveTrackIds.sorted())).put("negativeTrackIds", JSONArray(s.negativeTrackIds.sorted()))
        .put("positiveArtistKeys", JSONArray(s.positiveArtistKeys.sorted())).put("negativeArtistKeys", JSONArray(s.negativeArtistKeys.sorted()))
        .put("recentTrackIds", JSONArray(s.recentTrackIds)).put("recentTrackKeys", JSONArray(s.recentTrackKeys)).put("recentArtistKeys", JSONArray(s.recentArtistKeys))
        .put("recentSeedIds", JSONArray(seeds))
        .put("artists", JSONArray(s.tasteProfile.artists.map { JSONObject().put("key", it.key).put("positive", it.positiveScore).put("negative", it.negativeScore).put("plays", it.playCount) }))
        .put("tracks", JSONArray(s.tasteProfile.tracks.map { "${it.key}|${it.positive}" }))
    private fun check(input: JSONObject, result: JSONObject, update: File?) {
        if (update != null) input.put("expected", result)
        else assertTrue("${input.optString("name", input.toString())}\nexpected=${input.getJSONObject("expected")}\nactual=$result", input.getJSONObject("expected").similar(result))
    }
    private fun track(v: JSONObject) = Track(id = v.getString("id"), source = TrackSource.fromStorageKey(v.getString("source")), sourceId = v.getString("sourceId"),
        title = v.getString("title"), artist = v.getString("artist"), album = v.optString("album"), durationMs = v.optLong("durationMs"), coverUrl = v.optString("coverUrl"))
    private fun artistKey(value: String) = value.split(',', '、', '/', '&').first().trim().lowercase()
    private fun JSONObject.strings(key: String): List<String> = optJSONArray(key)?.let { array -> (0 until array.length()).map { array.getString(it) } }.orEmpty()
    private fun JSONArray?.objects(): List<JSONObject> = this?.let { array -> (0 until array.length()).map { array.getJSONObject(it) } }.orEmpty()
    private fun preferences(): SharedPreferences {
        val data = mutableMapOf<String, Any?>()
        return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "edit" -> Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { editor, m, a ->
                    when {
                        m.name.startsWith("put") -> { data[a!![0] as String] = a[1]; editor }
                        m.name == "remove" -> { data.remove(a!![0]); editor }
                        m.name == "clear" -> { data.clear(); editor }
                        m.name == "commit" -> true
                        else -> null
                    }
                }
                "getAll" -> data.toMap()
                "contains" -> data.containsKey(args!![0])
                "getString", "getInt", "getLong", "getFloat", "getBoolean", "getStringSet" -> data[args!![0]] ?: args[1]
                else -> null
            }
        } as SharedPreferences
    }
}
