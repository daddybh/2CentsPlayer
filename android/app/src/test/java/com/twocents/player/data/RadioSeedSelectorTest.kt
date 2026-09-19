package com.twocents.player.data

import org.junit.Assert.assertEquals
import org.junit.Test

class RadioSeedSelectorTest {
    private val selector = RadioSeedSelector()

    @Test
    fun select_isDeterministicAndUsesDifferentArtists() {
        val favorites = listOf(
            track("fav-a1", "Artist A"),
            track("fav-a2", "artist a / Guest"),
            track("fav-b", "Artist B"),
            track("fav-c", "Artist C"),
        )

        val first = selector.select(favorites, RadioHistorySnapshot(), RadioSessionState(1L))
        val second = selector.select(favorites, RadioHistorySnapshot(), RadioSessionState(1L))

        assertEquals(listOf("fav-a1", "fav-b", "fav-c"), first.map(Track::id))
        assertEquals(first, second)
    }

    @Test
    fun select_prioritizesRecentPositiveOverFavoriteOrder() {
        val favorites = listOf(
            track("ordinary-a", "Artist A"),
            track("ordinary-b", "Artist B"),
            track("positive-c", "Artist C"),
            track("ordinary-d", "Artist D"),
        )
        val positive = RadioFeedbackEvent(
            trackId = "positive-c",
            artistKey = "artist c",
            type = RadioFeedbackType.REPLAY_POSITIVE,
            timestampMs = 30L,
        )

        val result = selector.select(
            favorites = favorites,
            history = RadioHistorySnapshot(
                events = listOf(positive),
                positiveTrackIds = setOf("positive-c"),
            ),
            session = RadioSessionState(2L),
        )

        assertEquals("positive-c", result.first().id)
    }

    @Test
    fun select_rotatesAllRecentlyUsedSeedsIncludingPreviousAnchor() {
        val favorites = (1..6).map { index ->
            track("fav-$index", "Artist $index")
        }

        val result = selector.select(
            favorites = favorites,
            history = RadioHistorySnapshot(),
            session = RadioSessionState(
                sessionId = 3L,
                usedSeedIds = setOf("fav-1", "fav-2", "fav-3"),
            ),
        )

        assertEquals(listOf("fav-4", "fav-5", "fav-6"), result.map(Track::id))
    }

    @Test
    fun select_demotesArtistsWithRecentNegativeFeedback() {
        val favorites = listOf(
            track("negative-artist", "Shakira"),
            track("fav-b", "Artist B"),
            track("fav-c", "Artist C"),
            track("fav-d", "Artist D"),
        )

        val result = selector.select(
            favorites = favorites,
            history = RadioHistorySnapshot(negativeArtistKeys = setOf("shakira")),
            session = RadioSessionState(sessionId = 4L),
        )

        assertEquals(listOf("fav-b", "fav-c", "fav-d"), result.map(Track::id))
    }

    @Test
    fun select_keepsOneUsableNeteaseSeedWhenTopFavoritesComeFromKuwo() {
        val favorites = listOf(
            sourcedTrack("kuwo:1", "Artist 1", TrackSource.KUWO),
            sourcedTrack("kuwo:2", "Artist 2", TrackSource.KUWO),
            sourcedTrack("kuwo:3", "Artist 3", TrackSource.KUWO),
            sourcedTrack("netease:4", "Artist 4", TrackSource.NETEASE),
        )

        val result = selector.select(
            favorites = favorites,
            history = RadioHistorySnapshot(),
            session = RadioSessionState(sessionId = 5L),
        )

        assertEquals(listOf("kuwo:1", "kuwo:2", "netease:4"), result.map(Track::id))
    }

    @Test
    fun select_largeLibraryStillPrioritizesFeedbackAndRotatesSeeds() {
        val favorites = (1..500).map { track("fav-$it", "Artist $it") }
        val history = RadioHistorySnapshot(events = listOf(
            RadioFeedbackEvent("fav-500", "artist 500", RadioFeedbackType.POSITIVE, 1L),
        ))
        val first = selector.select(favorites, history, RadioSessionState(1L))
        assertEquals("fav-500", first.first().id)
        val rotated = selector.select(favorites, RadioHistorySnapshot(), RadioSessionState(
            sessionId = 2L, recentSeedIds = listOf("fav-1", "fav-2", "fav-3"),
        ))
        assertEquals(listOf("fav-4", "fav-5", "fav-6"), rotated.map(Track::id))
    }

    @Test
    fun select_positiveSongCanOvercomeArtistPenalty() {
        val favorites = listOf(track("ordinary", "Other"), track("liked", "Artist"))
        val result = selector.select(favorites, RadioHistorySnapshot(
            negativeArtistKeys = setOf("artist"),
            events = listOf(RadioFeedbackEvent("liked", "artist", RadioFeedbackType.STRONG_POSITIVE, 1L)),
        ), RadioSessionState(1L, favoritedTrackIds = setOf("liked")))
        assertEquals("liked", result.first().id)
    }

    @Test
    fun select_usesLongTermTasteProfileToPrioritizeSeed() {
        val favorites = listOf(
            track("ordinary-a", "Artist A"),
            track("taste-b", "Artist B"),
            track("ordinary-c", "Artist C"),
        )
        val history = RadioHistorySnapshot(
            tasteProfile = TasteProfile(
                artists = listOf(
                    TasteArtistStat(
                        key = "artist b",
                        name = "Artist B",
                        positiveScore = 20,
                        playCount = 9,
                    ),
                ),
            ),
        )

        val result = selector.select(favorites, history, RadioSessionState(sessionId = 6L))

        assertEquals("taste-b", result.first().id)
    }

    private fun track(id: String, artist: String): Track {
        return Track(id = id, title = id, artist = artist)
    }

    private fun sourcedTrack(id: String, artist: String, source: TrackSource): Track {
        return Track(
            id = id,
            source = source,
            sourceId = id.substringAfter(':'),
            title = id,
            artist = artist,
        )
    }
}
