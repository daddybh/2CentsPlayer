package com.twocents.player.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class NeteaseSimiRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build(),
    private val endpoint: String = SIMI_SONG_URL,
    private val logger: RadioDiagnosticLogger = NoOpRadioDiagnosticLogger,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : RadioCandidateSource {

    private val candidateCache = object : LinkedHashMap<String, CachedCandidates>(
        MAX_CACHED_SEEDS + 1,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CachedCandidates>?,
        ): Boolean = size > MAX_CACHED_SEEDS
    }

    fun getSimiSongs(trackId: String, limit: Int = 20): List<AiSuggestedTrack> {
        if (trackId.isBlank()) return emptyList()

        val requestBody = FormBody.Builder()
            .add("songid", trackId)
            .add("offset", "0")
            .add("limit", limit.toString())
            .build()

        val request = Request.Builder()
            .url(endpoint)
            .addHeader("User-Agent", USER_AGENT)
            .addHeader("Referer", "https://music.163.com/")
            .addHeader("Origin", "https://music.163.com")
            .addHeader("Cookie", COOKIE)
            .post(requestBody)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()

            val body = response.body?.string().orEmpty()
            if (body.isBlank()) return emptyList()

            val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            if (root.optInt("code") != 200) return emptyList()

            val songs = root.optJSONArray("songs") ?: return emptyList()

            return buildList(songs.length().coerceAtMost(limit)) {
                for (index in 0 until songs.length()) {
                    if (size >= limit) break
                    val song = songs.optJSONObject(index) ?: continue

                    val songId = song.opt("id")?.toString().orEmpty()
                    val name = song.optString("name").trim()
                    if (songId.isBlank() || name.isBlank()) continue

                    val artists = buildList {
                        val artistsJson = song.optJSONArray("artists")
                            ?: song.optJSONArray("ar")
                        if (artistsJson != null) {
                            for (i in 0 until artistsJson.length()) {
                                val artistName = artistsJson.optJSONObject(i)
                                    ?.optString("name").orEmpty().trim()
                                if (artistName.isNotBlank()) add(artistName)
                            }
                        }
                    }
                    val artistStr = artists.joinToString(", ").ifBlank { "Unknown" }

                    val albumJson = song.optJSONObject("album")
                        ?: song.optJSONObject("al")
                    val albumName = albumJson?.optString("name").orEmpty()
                    val coverUrl = albumJson?.optString("picUrl").orEmpty()
                        .replace("http://", "https://")

                    val durationMs = song.optLong("duration", 0L)
                        .takeIf { it > 0 }
                        ?: song.optLong("dt", 0L)

                    val resolvedTrack = Track(
                        id = "${TrackSource.NETEASE.storageKey}:$songId",
                        source = TrackSource.NETEASE,
                        sourceId = songId,
                        title = name,
                        artist = artistStr,
                        album = albumName,
                        durationMs = durationMs,
                        coverUrl = coverUrl,
                    ).withCanonicalIdentity()

                    add(
                        AiSuggestedTrack(
                            title = name,
                            artist = artistStr,
                            reason = "Similar to your favorites",
                            bucket = RadioCandidateBucket.SAFE,
                            resolvedTrack = resolvedTrack,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun requestRadioCandidates(
        settings: AiServiceConfig,
        request: RadioRecommendationRequest,
    ): List<AiSuggestedTrack> = coroutineScope {
        val seeds = request.favoriteSeeds.mapNotNull { seed ->
            seed.neteaseTrackId()?.let { trackId -> seed to trackId }
        }.take(MAX_SEED_QUERIES)
        if (seeds.isEmpty()) return@coroutineScope emptyList()

        val avoidTrackIds = request.avoidTrackIds
        val avoidTrackKeys = request.avoidTrackKeys
        val negativeTrackIds = request.negativeTrackIds
        val avoidArtistKeys = request.avoidArtistKeys

        val totalStart = System.currentTimeMillis()
        logger.debug("Netease simi: seeds=${seeds.size}, limit=${request.rawCandidateLimit}")

        val fetchedSeeds = seeds.mapIndexed { seedIndex, (seed, neteaseTrackId) ->
            async(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val seedStart = System.currentTimeMillis()
                val (similarTracks, cacheHit) = runCatching {
                    loadCandidatePool(neteaseTrackId)
                }.getOrDefault(emptyList<AiSuggestedTrack>() to false)
                currentCoroutineContext().ensureActive()
                SeedFetch(
                    index = seedIndex,
                    seed = seed,
                    trackId = neteaseTrackId,
                    suggestions = similarTracks,
                    elapsedMs = System.currentTimeMillis() - seedStart,
                    cacheHit = cacheHit,
                )
            }
        }.awaitAll().sortedBy(SeedFetch::index)

        var duplicateInQueueCount = 0
        var negativeFeedbackCount = 0
        var recentArtistCount = 0
        val filteredBySeed = fetchedSeeds.map { fetch ->
            val stats = SeedFilterStats()
            val accepted = fetch.suggestions.mapNotNull { suggestion ->
                val trackId = suggestion.resolvedTrack?.id.orEmpty()
                when {
                    trackId in negativeTrackIds -> {
                        negativeFeedbackCount++
                        stats.negativeFeedbackCount++
                        null
                    }

                    trackId in avoidTrackIds -> {
                        duplicateInQueueCount++
                        stats.duplicateInQueueCount++
                        null
                    }

                    stableTrackKey(suggestion.title, suggestion.artist) in avoidTrackKeys -> {
                        duplicateInQueueCount++
                        stats.duplicateInQueueCount++
                        null
                    }

                    else -> {
                        val artistKey = artistKey(suggestion.artist)
                        if (artistKey in avoidArtistKeys) {
                            recentArtistCount++
                            stats.recentArtistCount++
                        }
                        suggestion.copy(
                            reason = "因为你喜欢「${fetch.seed.title}」",
                            matchedSeedIds = suggestion.matchedSeedIds + fetch.seed.id,
                            retrievalSources = suggestion.retrievalSources + SOURCE_KEY,
                        )
                    }
                }
            }
            FilteredSeedFetch(fetch, accepted, stats)
        }

        val suggestionsByKey = linkedMapOf<String, AiSuggestedTrack>()
        val newCounts = IntArray(filteredBySeed.size)
        val mergedCounts = IntArray(filteredBySeed.size)
        val maximumSeedCandidates = filteredBySeed.maxOfOrNull { it.suggestions.size } ?: 0
        for (candidateIndex in 0 until maximumSeedCandidates) {
            filteredBySeed.forEachIndexed { seedIndex, filtered ->
                val suggestion = filtered.suggestions.getOrNull(candidateIndex) ?: return@forEachIndexed
                val dedupeKey = stableTrackKey(suggestion.title, suggestion.artist)
                val existing = suggestionsByKey[dedupeKey]
                if (existing == null) {
                    suggestionsByKey[dedupeKey] = suggestion
                    newCounts[seedIndex]++
                } else {
                    suggestionsByKey[dedupeKey] = existing.copy(
                        matchedSeedIds = existing.matchedSeedIds + suggestion.matchedSeedIds,
                        retrievalSources = existing.retrievalSources + suggestion.retrievalSources,
                    )
                    mergedCounts[seedIndex]++
                }
            }
        }

        filteredBySeed.forEachIndexed { seedIndex, filtered ->
            val fetch = filtered.fetch
            logger.debug(
                "  seed #${fetch.index} '${fetch.seed.title} - ${fetch.seed.artist}' " +
                    "(id=${fetch.trackId}): raw=${fetch.suggestions.size}, " +
                    "new=${newCounts[seedIndex]}, " +
                    "duplicate_in_queue=${filtered.stats.duplicateInQueueCount}, " +
                    "negative_feedback=${filtered.stats.negativeFeedbackCount}, " +
                    "recent_artist_penalized=${filtered.stats.recentArtistCount}, " +
                    "merged_duplicate=${mergedCounts[seedIndex]}, " +
                    "cache_hit=${fetch.cacheHit} (${fetch.elapsedMs}ms)",
            )
        }

        val totalMs = System.currentTimeMillis() - totalStart
        val allSuggestions = suggestionsByKey.values.take(request.rawCandidateLimit)
        val rawCount = fetchedSeeds.sumOf { it.suggestions.size }
        val mergedDuplicateCount = mergedCounts.sum()
        val yieldPercent = if (rawCount == 0) 0 else allSuggestions.size * 100 / rawCount
        logger.debug(
            "Netease simi total: raw=$rawCount, duplicate_in_queue=$duplicateInQueueCount, " +
                "negative_feedback=$negativeFeedbackCount, " +
                "recent_artist_penalized=$recentArtistCount, merged_duplicate=$mergedDuplicateCount, " +
                "accepted=${allSuggestions.size}, yield=$yieldPercent%, " +
                "queries=${fetchedSeeds.count { !it.cacheHit }}, cache_hits=${fetchedSeeds.count { it.cacheHit }}, ${totalMs}ms",
        )
        allSuggestions
    }

    private fun loadCandidatePool(trackId: String): Pair<List<AiSuggestedTrack>, Boolean> {
        val nowMs = clock()
        synchronized(candidateCache) {
            candidateCache[trackId]?.let { cached ->
                val ttlMs = if (cached.suggestions.isEmpty()) {
                    EMPTY_CACHE_TTL_MS
                } else {
                    CACHE_TTL_MS
                }
                if (nowMs - cached.fetchedAtMs in 0L..ttlMs) {
                    return cached.suggestions to true
                }
                candidateCache.remove(trackId)
            }
        }

        val fetched = runCatching {
            getSimiSongs(trackId = trackId, limit = CANDIDATE_POOL_SIZE)
        }.getOrDefault(emptyList())
        synchronized(candidateCache) {
            candidateCache[trackId] = CachedCandidates(
                fetchedAtMs = nowMs,
                suggestions = fetched,
            )
        }
        return fetched to false
    }

    private fun artistKey(artist: String): String {
        return artist
            .split(',', '、', '/', '&')
            .firstOrNull()
            .orEmpty()
            .trim()
            .lowercase()
    }

    private fun stableTrackKey(title: String, artist: String): String {
        val normalizedTitle = title.lowercase().filter(Char::isLetterOrDigit)
        val normalizedArtist = artistKey(artist).filter(Char::isLetterOrDigit)
        return "$normalizedTitle::$normalizedArtist"
    }

    private fun Track.neteaseTrackId(): String? {
        return when {
            source == TrackSource.NETEASE && sourceId.isNotBlank() -> sourceId
            id.startsWith("${TrackSource.NETEASE.storageKey}:") ->
                id.removePrefix("${TrackSource.NETEASE.storageKey}:").takeIf(String::isNotBlank)
            else -> null
        }
    }

    private data class CachedCandidates(
        val fetchedAtMs: Long,
        val suggestions: List<AiSuggestedTrack>,
    )

    private data class SeedFetch(
        val index: Int,
        val seed: Track,
        val trackId: String,
        val suggestions: List<AiSuggestedTrack>,
        val elapsedMs: Long,
        val cacheHit: Boolean,
    )

    private data class FilteredSeedFetch(
        val fetch: SeedFetch,
        val suggestions: List<AiSuggestedTrack>,
        val stats: SeedFilterStats,
    )

    private data class SeedFilterStats(
        var duplicateInQueueCount: Int = 0,
        var negativeFeedbackCount: Int = 0,
        var recentArtistCount: Int = 0,
    )

    private companion object {
        const val SIMI_SONG_URL = "https://music.163.com/api/v1/discovery/simiSong"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        const val COOKIE = "os=pc; appver=2.7.1.198277;"
        const val MAX_SEED_QUERIES = 3
        const val CANDIDATE_POOL_SIZE = 20
        const val MAX_CACHED_SEEDS = 24
        const val CACHE_TTL_MS = 30L * 60L * 1000L
        const val EMPTY_CACHE_TTL_MS = 30L * 1000L
        const val SOURCE_KEY = "netease-simi"
    }
}
