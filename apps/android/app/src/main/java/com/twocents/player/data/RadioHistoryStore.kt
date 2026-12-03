package com.twocents.player.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

class RadioHistoryStore(
    private val preferences: SharedPreferences,
    private val database: PlaybackHistoryDatabase? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    @Synchronized
    fun loadSnapshot(nowMs: Long = clock()): RadioHistorySnapshot {
        val storedEvents = readEvents()
        val retainedEvents = pruneAndBound(storedEvents, nowMs)
        if (retainedEvents.size != storedEvents.size) {
            persistEvents(retainedEvents)
        }
        val storedExposures = database?.recent(nowMs) ?: readExposures()
        val retainedExposures = if (database != null) storedExposures else pruneAndBoundExposures(storedExposures, nowMs)
        if (retainedExposures.size != storedExposures.size) {
            persistExposures(retainedExposures)
        }

        val effectiveEvents = retainedEvents.filter { event ->
            event.isEffectiveAt(nowMs)
        }
        val positiveTrackIds = linkedSetOf<String>()
        val negativeTrackIds = linkedSetOf<String>()
        val positiveArtistKeys = linkedSetOf<String>()
        val negativeArtistKeys = linkedSetOf<String>()

        retainedEvents.associateBy(RadioFeedbackEvent::trackId).values.forEach { event ->
            if (!event.isEffectiveAt(nowMs)) return@forEach
            when (event.type) {
                RadioFeedbackType.STRONG_POSITIVE,
                RadioFeedbackType.POSITIVE,
                RadioFeedbackType.REPLAY_POSITIVE,
                -> {
                    positiveTrackIds += event.trackId
                }

                RadioFeedbackType.STRONG_NEGATIVE -> negativeTrackIds += event.trackId
                RadioFeedbackType.MILD_NEGATIVE -> Unit
            }
        }

        // Count each song once, so repeated skips of one song cannot condemn an artist.
        retainedEvents.associateBy(RadioFeedbackEvent::trackId).values
            .filter { it.isEffectiveAt(nowMs) }
            .groupBy(RadioFeedbackEvent::artistKey)
            .forEach { (artist, events) ->
                val positiveScore = events.fold(0) { score, event ->
                    score + when (event.type) {
                        RadioFeedbackType.STRONG_POSITIVE,
                        RadioFeedbackType.REPLAY_POSITIVE -> 2
                        RadioFeedbackType.POSITIVE -> 1
                        else -> 0
                    }
                }
                val negatives = events.filter {
                    it.type == RadioFeedbackType.MILD_NEGATIVE ||
                        it.type == RadioFeedbackType.STRONG_NEGATIVE
                }
                val negativeScore = negatives.fold(0) { score, event ->
                    score + if (event.type == RadioFeedbackType.STRONG_NEGATIVE) 2 else 1
                }
                if ((negatives.size >= 3 || negatives.count { it.type == RadioFeedbackType.STRONG_NEGATIVE } >= 2) && negativeScore > positiveScore) {
                    negativeArtistKeys += artist
                } else if (positiveScore > 0) {
                    positiveArtistKeys += artist
                }
            }

        val recentSignals = (
            effectiveEvents.map { event ->
                RecentSignal(event.trackId, event.artistKey, event.timestampMs, if (event.title.isBlank()) "" else radioStableTrackKey(event.title, event.artist))
            } + retainedExposures.map { exposure ->
                RecentSignal(
                    exposure.trackId,
                    exposure.artistKey,
                    exposure.timestampMs,
                    exposure.stableTrackKey,
                )
            }
        ).sortedByDescending(RecentSignal::timestampMs)

        val memory = loadMemory(nowMs)
        return RadioHistorySnapshot(
            evaluatedAtMs = nowMs,
            events = effectiveEvents,
            positiveTrackIds = positiveTrackIds,
            negativeTrackIds = negativeTrackIds,
            positiveArtistKeys = positiveArtistKeys,
            negativeArtistKeys = negativeArtistKeys,
            recentTrackIds = recentSignals.map(RecentSignal::trackId).distinct(),
            recentTrackKeys = recentSignals.map(RecentSignal::stableTrackKey)
                .filter(String::isNotBlank)
                .distinct(),
            recentArtistKeys = recentSignals.map(RecentSignal::artistKey).distinct(),
            tasteProfile = readTasteProfile().copy(memoryPrompt = memory.prompt(), recentSearchQueries = memory.recentSearchQueries(nowMs), memory = memory),
            listeningContext = RadioListeningContextBuilder.build(
                nowMs = nowMs,
                memory = memory,
                events = retainedEvents,
                exposures = retainedExposures,
                unplayableKeys = readUnplayable(nowMs).keys,
                steer = loadSteer(nowMs),
            ),
        )
    }

    @Synchronized
    fun loadSteer(nowMs: Long = clock()): RadioSteer? {
        val raw = preferences.getString(KEY_STEER, null) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return RadioSteer(
            label = json.optString("label"),
            prompt = json.optString("prompt"),
            searchQuery = json.optString("searchQuery"),
            prefersNovelty = json.optBoolean("prefersNovelty"),
            setAtMs = json.optLong("setAtMs"),
        ).takeIf { it.isActiveAt(nowMs) }
    }

    @Synchronized
    fun saveSteer(steer: RadioSteer?) {
        if (steer == null || steer.label.isBlank()) {
            preferences.edit().remove(KEY_STEER).apply()
            return
        }
        preferences.edit().putString(
            KEY_STEER,
            JSONObject().put("label", steer.label).put("prompt", steer.prompt)
                .put("searchQuery", steer.searchQuery).put("prefersNovelty", steer.prefersNovelty)
                .put("setAtMs", steer.setAtMs).toString(),
        ).apply()
        if (steer.searchQuery.isNotBlank() && PRESET_LABELS.none { it == steer.label }) {
            remember("steer", steer.label, "", steer.setAtMs, clock())
        }
    }

    /** 音源不可用的歌曲在 3 天内不再推荐（跨音源键），避免每轮都挑到放不了的歌。 */
    @Synchronized
    fun recordUnplayable(tracks: Collection<Track>) {
        if (tracks.isEmpty()) return
        val nowMs = clock()
        val existing = readUnplayable(nowMs).toMutableMap()
        tracks.forEach { track ->
            track.radioStableTrackKey().takeIf(String::isNotBlank)?.let { existing[it] = nowMs }
        }
        val bounded = existing.entries.sortedByDescending { it.value }.take(MAX_UNPLAYABLE)
        val json = JSONObject()
        bounded.forEach { json.put(it.key, it.value) }
        preferences.edit().putString(KEY_UNPLAYABLE, json.toString()).apply()
    }

    private fun readUnplayable(nowMs: Long): Map<String, Long> {
        val raw = preferences.getString(KEY_UNPLAYABLE, null) ?: return emptyMap()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            json.keys().forEach { key ->
                val at = json.optLong(key)
                if (nowMs - at in 0..UNPLAYABLE_TTL_MS) put(key, at)
            }
        }
    }

    @Synchronized
    fun recordEvent(event: RadioFeedbackEvent) {
        val nowMs = clock()
        val retainedEvents = pruneAndBound(readEvents() + event, nowMs)
        persistEvents(retainedEvents)
        rememberFeedback(event, nowMs)
        applyFeedbackToTasteProfile(event, nowMs)
    }

    @Synchronized
    fun recordExposure(event: RadioExposureEvent) {
        if (event.trackId.isBlank() || event.artistKey.isBlank()) return
        val nowMs = clock()
        remember("play", event.title, event.artist, event.timestampMs, nowMs, "recommendation")
        if (database != null) {
            database.record(event, "radio", nowMs)
            applyExposureToTasteProfile(event, nowMs)
            return
        }
        val retainedExposures = pruneAndBoundExposures(
            events = readExposures().filterNot { it.trackId == event.trackId } + event,
            nowMs = nowMs,
        )
        persistExposures(retainedExposures)
        applyExposureToTasteProfile(event, nowMs)
    }

    /**
     * 只更新长期口味画像，不写入短期反馈窗口。
     * 用于普通播放（非探索电台）的播放/跳过/喜欢信号，避免污染电台的短期避让逻辑。
     */
    @Synchronized
    fun recordTasteFeedback(event: RadioFeedbackEvent) {
        if (event.trackId.isBlank() && event.artistKey.isBlank()) return
        rememberFeedback(event, clock())
        applyFeedbackToTasteProfile(event, event.timestampMs)
    }

    @Synchronized
    fun recordTasteExposure(event: RadioExposureEvent) {
        if (event.trackId.isBlank() || event.artistKey.isBlank()) return
        remember("play", event.title, event.artist, event.timestampMs, clock(), "ordinary")
        database?.record(event, "ordinary", clock())
        applyExposureToTasteProfile(event, event.timestampMs)
    }

    @Synchronized
    fun removeLatestNegativeEvent(trackId: String): Boolean {
        if (trackId.isBlank()) return false

        val events = readEvents().toMutableList()
        val eventIndex = events.indexOfLast { event ->
            event.trackId == trackId &&
                event.type in setOf(
                    RadioFeedbackType.MILD_NEGATIVE,
                    RadioFeedbackType.STRONG_NEGATIVE,
                )
        }
        if (eventIndex < 0) return false

        val removedEvent = events.removeAt(eventIndex)
        val nowMs = clock()
        persistEvents(pruneAndBound(events, nowMs))
        remember("undoNegative", removedEvent.title, removedEvent.artist, nowMs, nowMs)
        applyFeedbackUndoToTasteProfile(removedEvent, nowMs)
        return true
    }

    @Synchronized
    fun loadRecentSeedIds(): List<String> {
        val raw = preferences.getString(KEY_RECENT_SEED_IDS, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                array.optString(index)
                    .trim()
                    .takeIf(String::isNotBlank)
                    ?.let(::add)
            }
        }.distinct().takeLast(MAX_RECENT_SEEDS)
    }

    @Synchronized
    fun recordSeedExposure(seedIds: Collection<String>) {
        val normalizedSeedIds = seedIds
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
        if (normalizedSeedIds.isEmpty()) return

        val exposedSet = normalizedSeedIds.toSet()
        val updatedSeedIds = (
            loadRecentSeedIds().filterNot { it in exposedSet } + normalizedSeedIds
        ).takeLast(MAX_RECENT_SEEDS)
        val array = JSONArray()
        updatedSeedIds.forEach(array::put)
        preferences.edit().putString(KEY_RECENT_SEED_IDS, array.toString()).apply()
    }

    @Synchronized
    fun recordSearch(query: String) {
        if (query.isNotBlank()) remember("search", query.trim(), "", clock(), clock())
    }

    private fun loadMemory(now: Long): PreferenceMemory {
        val stored = preferences.getString("preference_memory_v1", null)
        val memory = PreferenceMemory(stored)
        if (!preferences.getBoolean("preference_memory_backfilled_v1", false)) {
            // Newer events are already represented, including any daily aggregates.
            val cutoff = (memory.today + memory.summaries).minOfOrNull { it.firstMs } ?: Long.MAX_VALUE
            readEvents().filter { it.timestampMs < cutoff }.forEach { event ->
                memory.record(event.type.name, event.title, event.artist, event.timestampMs, now,
                    event.positionMs, event.durationMs, event.observedPlayedMs, event.origin)
            }
            readExposures().filter { it.timestampMs < cutoff }.forEach { event ->
                memory.record("play", event.title, event.artist, event.timestampMs, now, origin = "legacy")
            }
            preferences.edit().putString("preference_memory_v1", memory.json())
                .putBoolean("preference_memory_backfilled_v1", true).apply()
        }
        memory.compact(now)
        val updated = memory.json()
        if (updated != stored) preferences.edit().putString("preference_memory_v1", updated).apply()
        return memory
    }

    private fun rememberFeedback(event: RadioFeedbackEvent, now: Long) {
        val memory = PreferenceMemory(preferences.getString("preference_memory_v1", null))
        memory.record(event.type.name, event.title, event.artist, event.timestampMs, now,
            event.positionMs, event.durationMs, event.observedPlayedMs, event.origin)
        preferences.edit().putString("preference_memory_v1", memory.json()).apply()
    }

    private fun remember(kind: String, subject: String, artist: String, timestamp: Long, now: Long, origin: String = "unknown") {
        val memory = PreferenceMemory(preferences.getString("preference_memory_v1", null))
        memory.record(kind, subject, artist, timestamp, now, origin = origin)
        preferences.edit().putString("preference_memory_v1", memory.json()).apply()
    }

    private fun readEvents(): List<RadioFeedbackEvent> {
        val raw = preferences.getString(KEY_EVENTS, null) ?: return emptyList()
        val jsonArray = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList(jsonArray.length()) {
            for (index in 0 until jsonArray.length()) {
                val item = jsonArray.optJSONObject(index) ?: continue
                val trackId = item.optString(KEY_TRACK_ID).orEmpty()
                val artistKey = item.optString(KEY_ARTIST_KEY).orEmpty()
                val type = item.optString(KEY_TYPE).orEmpty()
                    .let { runCatching { RadioFeedbackType.valueOf(it) }.getOrNull() }
                    ?: continue
                if (trackId.isBlank() || artistKey.isBlank()) continue
                add(
                    RadioFeedbackEvent(
                        trackId = trackId,
                        artistKey = artistKey,
                        type = type,
                        timestampMs = item.optLong(KEY_TIMESTAMP_MS),
                        title = item.optString(KEY_TITLE).trim(),
                        artist = item.optString(KEY_ARTIST).trim(),
                        positionMs = item.optLong("positionMs").takeIf { item.has("positionMs") },
                        durationMs = item.optLong("durationMs").takeIf { item.has("durationMs") },
                        observedPlayedMs = item.optLong("observedPlayedMs").takeIf { item.has("observedPlayedMs") },
                        origin = item.optString("origin", "unknown"),
                    ),
                )
            }
        }
    }

    private fun readExposures(): List<RadioExposureEvent> {
        database?.let { return it.recent(clock()) }
        return readLegacyExposures()
    }

    private fun readLegacyExposures(): List<RadioExposureEvent> {
        val raw = preferences.getString(KEY_EXPOSURES, null) ?: return emptyList()
        val jsonArray = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList(jsonArray.length()) {
            for (index in 0 until jsonArray.length()) {
                val item = jsonArray.optJSONObject(index) ?: continue
                val trackId = item.optString(KEY_TRACK_ID).trim()
                val artistKey = item.optString(KEY_ARTIST_KEY).trim()
                if (trackId.isBlank() || artistKey.isBlank()) continue
                add(
                    RadioExposureEvent(
                        trackId = trackId,
                        artistKey = artistKey,
                        timestampMs = item.optLong(KEY_TIMESTAMP_MS),
                        stableTrackKey = item.optString(KEY_STABLE_TRACK_KEY).trim(),
                        title = item.optString(KEY_TITLE).trim(),
                        artist = item.optString(KEY_ARTIST).trim(),
                    ),
                )
            }
        }
    }

    private fun pruneAndBound(
        events: List<RadioFeedbackEvent>,
        nowMs: Long,
    ): List<RadioFeedbackEvent> {
        val cutoffMs = nowMs - MAX_EVENT_AGE_MS
        return events.asSequence()
            .filter { it.timestampMs in cutoffMs..nowMs }
            .sortedBy { it.timestampMs }
            .toList()
            .takeLast(MAX_EVENTS)
    }

    private fun pruneAndBoundExposures(
        events: List<RadioExposureEvent>,
        nowMs: Long,
    ): List<RadioExposureEvent> {
        val cutoffMs = nowMs - MAX_EXPOSURE_AGE_MS
        return events.asSequence()
            .filter { it.timestampMs in cutoffMs..nowMs }
            .sortedBy(RadioExposureEvent::timestampMs)
            .toList()
            .takeLast(MAX_EXPOSURES)
    }

    private fun persistEvents(events: List<RadioFeedbackEvent>) {
        val array = JSONArray()
        events.forEach { event ->
            array.put(
                JSONObject()
                    .put(KEY_TRACK_ID, event.trackId)
                    .put(KEY_ARTIST_KEY, event.artistKey)
                    .put(KEY_TYPE, event.type.name)
                    .put("positionMs", event.positionMs)
                    .put("durationMs", event.durationMs)
                    .put("observedPlayedMs", event.observedPlayedMs)
                    .put("origin", event.origin)
                    .put(KEY_TIMESTAMP_MS, event.timestampMs)
                    .put(KEY_TITLE, event.title)
                    .put(KEY_ARTIST, event.artist),
            )
        }
        preferences.edit().putString(KEY_EVENTS, array.toString()).apply()
    }

    private fun persistExposures(events: List<RadioExposureEvent>) {
        val array = JSONArray()
        events.forEach { event ->
            array.put(
                JSONObject()
                    .put(KEY_TRACK_ID, event.trackId)
                    .put(KEY_ARTIST_KEY, event.artistKey)
                    .put(KEY_TIMESTAMP_MS, event.timestampMs)
                    .put(KEY_STABLE_TRACK_KEY, event.stableTrackKey)
                    .put(KEY_TITLE, event.title)
                    .put(KEY_ARTIST, event.artist),
            )
        }
        preferences.edit().putString(KEY_EXPOSURES, array.toString()).apply()
    }

    private fun RadioFeedbackEvent.isEffectiveAt(nowMs: Long): Boolean {
        return type != RadioFeedbackType.MILD_NEGATIVE ||
            timestampMs >= nowMs - MILD_NEGATIVE_EFFECTIVE_AGE_MS
    }

    @Synchronized
    private fun readTasteProfile(): TasteProfile {
        val raw = preferences.getString(KEY_TASTE_PROFILE, null) ?: return TasteProfile()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return TasteProfile()
        val artistsArray = root.optJSONArray(KEY_PROFILE_ARTISTS)
        val tracksArray = root.optJSONArray(KEY_PROFILE_TRACKS)
        val artists = buildList {
            if (artistsArray != null) {
                for (index in 0 until artistsArray.length()) {
                    val item = artistsArray.optJSONObject(index) ?: continue
                    val key = item.optString(KEY_ARTIST_KEY).trim()
                    if (key.isBlank()) continue
                    add(
                        TasteArtistStat(
                            key = key,
                            name = item.optString(KEY_ARTIST).trim(),
                            positiveScore = item.optInt(KEY_POSITIVE_SCORE),
                            negativeScore = item.optInt(KEY_NEGATIVE_SCORE),
                            playCount = item.optInt(KEY_PLAY_COUNT),
                            lastUpdatedMs = item.optLong(KEY_LAST_UPDATED_MS),
                        ),
                    )
                }
            }
        }
        val tracks = buildList {
            if (tracksArray != null) {
                for (index in 0 until tracksArray.length()) {
                    val item = tracksArray.optJSONObject(index) ?: continue
                    val key = item.optString(KEY_TRACK_KEY).trim()
                    if (key.isBlank()) continue
                    add(
                        TasteTrackRef(
                            key = key,
                            title = item.optString(KEY_TITLE).trim(),
                            artist = item.optString(KEY_ARTIST).trim(),
                            positive = item.optBoolean(KEY_POSITIVE),
                            lastUpdatedMs = item.optLong(KEY_LAST_UPDATED_MS),
                        ),
                    )
                }
            }
        }
        return TasteProfile(
            artists = artists,
            tracks = tracks,
            updatedAtMs = root.optLong(KEY_UPDATED_AT_MS),
        )
    }

    @Synchronized
    private fun persistTasteProfile(profile: TasteProfile) {
        val artistsArray = JSONArray()
        profile.artists.forEach { artist ->
            artistsArray.put(
                JSONObject()
                    .put(KEY_ARTIST_KEY, artist.key)
                    .put(KEY_ARTIST, artist.name)
                    .put(KEY_POSITIVE_SCORE, artist.positiveScore)
                    .put(KEY_NEGATIVE_SCORE, artist.negativeScore)
                    .put(KEY_PLAY_COUNT, artist.playCount)
                    .put(KEY_LAST_UPDATED_MS, artist.lastUpdatedMs),
            )
        }
        val tracksArray = JSONArray()
        profile.tracks.forEach { track ->
            tracksArray.put(
                JSONObject()
                    .put(KEY_TRACK_KEY, track.key)
                    .put(KEY_TITLE, track.title)
                    .put(KEY_ARTIST, track.artist)
                    .put(KEY_POSITIVE, track.positive)
                    .put(KEY_LAST_UPDATED_MS, track.lastUpdatedMs),
            )
        }
        val root = JSONObject()
            .put(KEY_PROFILE_ARTISTS, artistsArray)
            .put(KEY_PROFILE_TRACKS, tracksArray)
            .put(KEY_UPDATED_AT_MS, profile.updatedAtMs)
        preferences.edit().putString(KEY_TASTE_PROFILE, root.toString()).apply()
    }

    private fun applyFeedbackToTasteProfile(
        event: RadioFeedbackEvent,
        nowMs: Long,
    ) {
        if (event.trackId.isBlank() && event.artistKey.isBlank()) return
        val weight = event.type.tasteWeight()
        val isPositive = event.type.isPositiveFeedback()
        val profile = readTasteProfile()
        val artists = profile.artists.toMutableList()
        val artistKey = event.artistKey.ifBlank { normalizeArtistKey(event.artist) }
        // An ordinary skip affects the song first. Escalate only after different
        // songs by this artist were skipped, without an intervening positive signal.
        val priorArtistTracks = profile.tracks.filter { normalizeArtistKey(it.artist) == artistKey }
            .sortedByDescending { it.lastUpdatedMs }
        val consecutiveSkipped = priorArtistTracks.takeWhile { !it.positive }
            .filter { it.key != radioStableTrackKey(event.title, event.artist) }
        val affectArtist = event.type != RadioFeedbackType.MILD_NEGATIVE || consecutiveSkipped.size >= 2
        if (artistKey.isNotBlank() && affectArtist) {
            val index = artists.indexOfFirst { it.key == artistKey }
            if (index >= 0) {
                val existing = artists[index]
                artists[index] = existing.copy(
                    name = existing.name.ifBlank { event.artist.trim() },
                    positiveScore = (existing.positiveScore + if (isPositive) weight else 0)
                        .coerceAtMost(MAX_PROFILE_SCORE),
                    negativeScore = (existing.negativeScore + if (isPositive) 0 else weight)
                        .coerceAtMost(MAX_PROFILE_SCORE),
                    lastUpdatedMs = maxOf(existing.lastUpdatedMs, nowMs),
                )
            } else {
                artists += TasteArtistStat(
                    key = artistKey,
                    name = event.artist.trim(),
                    positiveScore = if (isPositive) weight else 0,
                    negativeScore = if (isPositive) 0 else weight,
                    lastUpdatedMs = nowMs,
                )
            }
        }

        val tracks = profile.tracks.toMutableList()
        if (event.title.isNotBlank()) {
            val trackKey = radioStableTrackKey(event.title, event.artist).ifBlank { event.trackId }
            if (trackKey.isNotBlank()) {
                val index = tracks.indexOfFirst { it.key == trackKey }
                val base = if (index >= 0) {
                    tracks[index]
                } else {
                    TasteTrackRef(
                        key = trackKey,
                        title = event.title.trim(),
                        artist = event.artist.trim(),
                        positive = isPositive,
                    )
                }
                val updated = base.copy(
                    title = base.title.ifBlank { event.title.trim() },
                    artist = base.artist.ifBlank { event.artist.trim() },
                    positive = isPositive,
                    lastUpdatedMs = nowMs,
                )
                if (index >= 0) tracks[index] = updated else tracks += updated
            }
        }

        persistTasteProfile(
            profile.copy(
                artists = boundArtists(artists),
                tracks = boundTracks(tracks),
                updatedAtMs = nowMs,
            ),
        )
    }

    private fun applyExposureToTasteProfile(
        event: RadioExposureEvent,
        nowMs: Long,
    ) {
        val artistKey = event.artistKey.ifBlank { normalizeArtistKey(event.artist) }
        if (artistKey.isBlank()) return
        val profile = readTasteProfile()
        val artists = profile.artists.toMutableList()
        val index = artists.indexOfFirst { it.key == artistKey }
        if (index >= 0) {
            val existing = artists[index]
            artists[index] = existing.copy(
                name = existing.name.ifBlank { event.artist.trim() },
                playCount = (existing.playCount + 1).coerceAtMost(MAX_PROFILE_SCORE),
                lastUpdatedMs = maxOf(existing.lastUpdatedMs, nowMs),
            )
        } else {
            artists += TasteArtistStat(
                key = artistKey,
                name = event.artist.trim(),
                playCount = 1,
                lastUpdatedMs = nowMs,
            )
        }
        persistTasteProfile(profile.copy(artists = boundArtists(artists), updatedAtMs = nowMs))
    }

    private fun applyFeedbackUndoToTasteProfile(
        event: RadioFeedbackEvent,
        nowMs: Long,
    ) {
        if (event.type.isPositiveFeedback()) return
        val artistKey = event.artistKey.ifBlank { normalizeArtistKey(event.artist) }
        if (artistKey.isBlank()) return
        val profile = readTasteProfile()
        val artists = profile.artists.toMutableList()
        val index = artists.indexOfFirst { it.key == artistKey }
        if (index < 0) return
        val existing = artists[index]
        artists[index] = existing.copy(
            negativeScore = (existing.negativeScore - event.type.tasteWeight()).coerceAtLeast(0),
            lastUpdatedMs = maxOf(existing.lastUpdatedMs, nowMs),
        )
        persistTasteProfile(profile.copy(artists = boundArtists(artists), updatedAtMs = nowMs))
    }

    private fun boundArtists(artists: List<TasteArtistStat>): List<TasteArtistStat> {
        val eligible = artists.filter { it.name.isNotBlank() }
        val negative = eligible.filter { it.negativeScore > it.positiveScore }
            .sortedByDescending { it.lastUpdatedMs }.take(MAX_PROFILE_ARTISTS / 3)
        val other = eligible.filter { it.key !in negative.map { n -> n.key } }
            .sortedWith(compareByDescending<TasteArtistStat> { it.positiveScore - it.negativeScore }
                .thenByDescending { it.lastUpdatedMs })
        return negative + other.take(MAX_PROFILE_ARTISTS - negative.size)
    }

    private fun boundTracks(tracks: List<TasteTrackRef>): List<TasteTrackRef> {
        val recent = tracks.filter { it.title.isNotBlank() }.sortedByDescending { it.lastUpdatedMs }
        val negative = recent.filter { !it.positive }.take(MAX_PROFILE_TRACKS / 2)
        val positive = recent.filter { it.positive }.take(MAX_PROFILE_TRACKS / 2)
        val reserved = negative + positive
        return (reserved + recent.filter { t -> reserved.none { it.key == t.key } }
            .take(MAX_PROFILE_TRACKS - reserved.size)).sortedByDescending { it.lastUpdatedMs }
    }

    private fun normalizeArtistKey(artist: String): String {
        return artist
            .split(',', '、', '/', '&')
            .firstOrNull()
            .orEmpty()
            .trim()
            .lowercase()
    }

    private fun RadioFeedbackType.isPositiveFeedback(): Boolean {
        return this == RadioFeedbackType.STRONG_POSITIVE ||
            this == RadioFeedbackType.POSITIVE ||
            this == RadioFeedbackType.REPLAY_POSITIVE
    }

    companion object {
        const val MAX_EVENTS = 400
        const val MAX_EXPOSURES = 200
        const val MAX_EVENT_AGE_MS = 30L * 24L * 60L * 60L * 1000L
        const val MAX_EXPOSURE_AGE_MS = 14L * 24L * 60L * 60L * 1000L
        const val MILD_NEGATIVE_EFFECTIVE_AGE_MS = 7L * 24L * 60L * 60L * 1000L
        const val MAX_RECENT_SEEDS = 9
        const val UNPLAYABLE_TTL_MS = 3L * 24L * 60L * 60L * 1000L
        private const val MAX_UNPLAYABLE = 300
        private const val KEY_STEER = "radio_steer_v1"
        private const val KEY_UNPLAYABLE = "radio_unplayable_v1"
        private val PRESET_LABELS = RadioSteer.PRESETS.map { it.label }
        private const val PREFERENCES_NAME = "two_cents_player"
        private const val KEY_EVENTS = "radio_feedback_events_v1"
        private const val KEY_EXPOSURES = "radio_track_exposures_v1"
        private const val KEY_RECENT_SEED_IDS = "radio_recent_seed_ids_v1"
        private const val KEY_TRACK_ID = "trackId"
        private const val KEY_ARTIST_KEY = "artistKey"
        private const val KEY_TYPE = "type"
        private const val KEY_TIMESTAMP_MS = "timestampMs"
        private const val KEY_STABLE_TRACK_KEY = "stableTrackKey"
        private const val KEY_TITLE = "title"
        private const val KEY_ARTIST = "artist"
        private const val KEY_TASTE_PROFILE = "radio_taste_profile_v1"
        private const val KEY_PROFILE_ARTISTS = "artists"
        private const val KEY_PROFILE_TRACKS = "tracks"
        private const val KEY_UPDATED_AT_MS = "updatedAtMs"
        private const val KEY_TRACK_KEY = "trackKey"
        private const val KEY_POSITIVE_SCORE = "positiveScore"
        private const val KEY_NEGATIVE_SCORE = "negativeScore"
        private const val KEY_PLAY_COUNT = "playCount"
        private const val KEY_LAST_UPDATED_MS = "lastUpdatedMs"
        private const val KEY_POSITIVE = "positive"
        private const val MAX_PROFILE_SCORE = 999
        const val MAX_PROFILE_ARTISTS = 60
        const val MAX_PROFILE_TRACKS = 80

        fun fromContext(context: Context): RadioHistoryStore {
            val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            // JVM 单元测试中的 Context 不支持 SQLite；退回 SharedPreferences 播放流水。
            val database = runCatching {
                PlaybackHistoryDatabase(context).also { db ->
                    db.migrateLegacy(RadioHistoryStore(preferences).readLegacyExposures())
                }
            }.getOrNull()
            return RadioHistoryStore(preferences, database)
        }
    }

    private data class RecentSignal(
        val trackId: String,
        val artistKey: String,
        val timestampMs: Long,
        val stableTrackKey: String,
    )
}
