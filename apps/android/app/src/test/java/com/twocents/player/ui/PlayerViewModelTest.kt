package com.twocents.player.ui

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.twocents.player.data.AiRecommendedTrack
import com.twocents.player.data.AiSuggestedTrack
import com.twocents.player.data.FavoritesStore
import com.twocents.player.data.MusicSearchPage
import com.twocents.player.data.MusicSourceRepository
import com.twocents.player.data.MusicLibraryRepository
import com.twocents.player.data.RadioCandidateSource
import com.twocents.player.data.RadioFeedbackType
import com.twocents.player.data.RadioHistoryStore
import com.twocents.player.data.RadioReplenishmentEngine
import com.twocents.player.data.RadioSessionState
import com.twocents.player.data.RadioSessionStore
import com.twocents.player.data.Track
import com.twocents.player.data.TrackSource
import com.twocents.player.data.sourceTrackId
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelTest {
    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun audioQualityClearsOnSwitchAndRejectsPreviousTrackMetadata() {
        val viewModel = PlayerViewModel(FakeApplication())
        val first = track("first", "First")
        val next = track("next", "Next")
        val lossless = com.twocents.player.data.AudioQualityInfo("FLAC", sampleRate = 48000, bitDepth = 24)
        viewModel.onPlayerQueueChanged(listOf(first), 0, 10000L, first.durationMs, true)
        viewModel.onAudioQualityChanged(first.id, lossless)
        assertEquals(lossless, viewModel.playbackState.audioQuality)
        viewModel.selectTrack(next)
        assertNull(viewModel.playbackState.audioQuality)
        viewModel.onAudioQualityChanged(first.id, lossless)
        assertNull(viewModel.playbackState.audioQuality)
        viewModel.onPlayerQueueChanged(listOf(next), 0, 0L, next.durationMs, true)
        val mp3 = com.twocents.player.data.AudioQualityInfo("MP3", 128000, 44100)
        viewModel.onAudioQualityChanged(next.id, mp3)
        assertEquals(mp3, viewModel.playbackState.audioQuality)
    }

    @Test
    fun latePlaybackErrorForOldSongDoesNotRestartSelectedSong() {
        val viewModel = PlayerViewModel(FakeApplication())
        val selected = track("selected", "Selected")
        viewModel.selectTrack(selected)
        val command = viewModel.pendingPlayerCommand
        viewModel.onPlayerError("late error", "netease:old")
        assertEquals(command, viewModel.pendingPlayerCommand)
        assertEquals(selected.id, viewModel.playbackState.currentTrack?.id)
        assertTrue(viewModel.playbackState.playWhenReady)
    }

    @Test
    fun prefetchedQueueDoesNotReloadOrPauseCurrentStream() {
        val viewModel = PlayerViewModel(FakeApplication())
        val current = track("current", "Current")
        val next = track("next", "Next")
        viewModel.onPlayerQueueChanged(listOf(current), 0, 42000L, current.durationMs, true)
        viewModel.invokePublishQueue(listOf(current, next), "REGULAR")
        val command = viewModel.pendingPlayerCommand as PlayerCommand.UpdateQueue
        assertEquals(current.id, command.currentTrackId)
        assertEquals(listOf(current.id, next.id), command.queue.map { it.id })
        assertEquals(42000L, viewModel.playbackState.currentPositionMs)
        assertTrue(viewModel.playbackState.playWhenReady)
    }

    @Test
    fun oldRadioPrefetchCannotRestoreRadioAfterRegularSelection() {
        val viewModel = PlayerViewModel(FakeApplication())
        val current = track("regular", "Regular")
        viewModel.onPlayerQueueChanged(listOf(current), 0, 12000L, current.durationMs, true)
        viewModel.applyPlaybackSource("REGULAR")
        viewModel.invokePublishQueue(listOf(current, track("old-radio", "Old Radio")), "AI")
        assertNull(viewModel.pendingPlayerCommand)
        assertEquals("REGULAR", viewModel.getPlaybackSource())
        assertEquals(listOf(current.id), viewModel.playbackState.playlist.map { it.id })
    }

    @Test
    fun controllerSnapshotForOldSongCannotOverwriteNewSelection() {
        val viewModel = PlayerViewModel(FakeApplication())
        val old = track("old", "Old")
        val selected = track("selected", "Selected")
        viewModel.onPlayerQueueChanged(listOf(old), 0, 14000L, old.durationMs, true)
        viewModel.selectTrack(selected)
        viewModel.onPlayerQueueChanged(listOf(old), 0, 15000L, old.durationMs, false)
        assertEquals(selected.id, viewModel.playbackState.currentTrack?.id)
        assertTrue(viewModel.playbackState.playWhenReady)
        viewModel.onPlayerQueueChanged(listOf(selected), 0, 0L, selected.durationMs, false, true, true)
        assertEquals(selected.id, viewModel.playbackState.currentTrack?.id)
        assertTrue(viewModel.playbackState.isPreparing)
    }

    @Test
    fun toggleHeartMode_whenRadioActive_unwindsToSingleTrackRegularQueue() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val queue = listOf(
            track(id = "radio-1", title = "Radio 1"),
            track(id = "radio-2", title = "Radio 2"),
        )

        viewModel.onPlayerQueueChanged(
            queue = queue,
            currentIndex = 1,
            positionMs = 42_000L,
            durationMs = queue[1].durationMs,
            isPlaying = true,
        )
        viewModel.setPrivateField("radioSession", radioSession(queue))
        viewModel.applyPlaybackSource("AI")

        viewModel.toggleHeartMode()

        val command = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals(1, command.queue.size)
        assertEquals(queue[1].id, command.queue.single().id)
        assertEquals(0, command.index)
        assertTrue(command.playWhenReady)
        assertEquals(42_000L, command.startPositionMs)
        assertTrue(command.repeatQueue)
        assertFalse(viewModel.aiRecommendationState.isActive)
        assertNull(viewModel.getPrivateField("radioSession"))
        assertEquals("REGULAR", viewModel.getPlaybackSource())
        assertEquals(listOf(queue[1].id), viewModel.playbackState.playlist.map { it.id })
    }

    @Test
    fun init_doesNotActivateRadioFromCachedRecommendationsWhenRadioWasOff() {
        val application = FakeApplication()
        val favorite = track("favorite", "Favorite")
        FavoritesStore(application).saveFavorites(listOf(favorite))
        RadioSessionStore(application).saveRecommendations(
            listOf(AiRecommendedTrack(track("cached", "Cached"), "cached")),
        )

        val viewModel = PlayerViewModel(application)

        assertEquals("REGULAR", viewModel.getPlaybackSource())
        assertFalse(viewModel.aiRecommendationState.isActive)
        assertNull(viewModel.playbackState.currentTrack)
    }

    @Test
    fun skippedRadioTrack_isNotRecordedAsPositiveOnFollowingQueueTransition() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val skippedTrack = track(id = "radio-skip", title = "Radio Skip", durationMs = 200_000L)
        val nextTrack = track(id = "radio-next", title = "Radio Next", durationMs = 200_000L)
        val queue = listOf(skippedTrack, nextTrack)

        viewModel.onPlayerQueueChanged(
            queue = queue,
            currentIndex = 0,
            positionMs = 190_000L,
            durationMs = skippedTrack.durationMs,
            isPlaying = true,
        )
        viewModel.setPrivateField("radioSession", radioSession(queue))
        viewModel.applyPlaybackSource("AI")
        val sessionStore = RadioSessionStore(application)
        sessionStore.saveRecommendations(
            queue.map { AiRecommendedTrack(track = it, reason = "test") },
        )

        viewModel.invokePrivate("recordCurrentAiTrackSkipped")
        viewModel.onPlayerQueueChanged(
            queue = queue,
            currentIndex = 1,
            positionMs = 0L,
            durationMs = nextTrack.durationMs,
            isPlaying = true,
        )

        val history = RadioHistoryStore(
            application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        ).loadSnapshot(System.currentTimeMillis())
        val eventsForSkippedTrack = history.events.filter { it.trackId == skippedTrack.id }

        assertEquals(1, eventsForSkippedTrack.size)
        assertEquals(RadioFeedbackType.MILD_NEGATIVE, eventsForSkippedTrack.single().type)
        assertFalse(history.negativeTrackIds.contains(skippedTrack.id))
        assertFalse(history.positiveTrackIds.contains(skippedTrack.id))
        assertEquals(
            listOf(nextTrack.id),
            sessionStore.loadRecommendations().map { it.track.id },
        )
    }

    @Test
    fun regularPlaybackSkip_recordsLongTermTasteWithoutTouchingRadioShortTermWindows() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val skippedTrack = track(id = "regular-skip", title = "Regular Skip", durationMs = 200_000L)

        viewModel.onPlayerQueueChanged(
            queue = listOf(skippedTrack),
            currentIndex = 0,
            positionMs = 10_000L,
            durationMs = skippedTrack.durationMs,
            isPlaying = true,
        )
        viewModel.invokePrivate("recordCurrentAiTrackSkipped")

        val history = RadioHistoryStore(
            application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        ).loadSnapshot(System.currentTimeMillis())
        assertTrue(history.tasteProfile.artists.none { it.key == "artist regular-skip" && it.negativeScore > 0 })
        assertTrue(history.tasteProfile.tracks.any { it.title == "Regular Skip" && !it.positive })
        // 普通播放不应写入电台短期反馈/曝光窗口
        assertTrue(history.events.isEmpty())
        assertTrue(history.negativeTrackIds.isEmpty())
        assertTrue(history.recentTrackIds.isEmpty())
    }

    @Test
    fun suspiciousShortRadioAudio_skipsWithoutRecordingUserDislike() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val clippedTrack = track(id = "radio-clip", title = "Radio Clip", durationMs = 180_000L)
        val nextTrack = track(id = "radio-next", title = "Radio Next", durationMs = 200_000L)
        val queue = listOf(clippedTrack, nextTrack)
        viewModel.setPrivateField("radioSession", radioSession(queue))
        viewModel.applyPlaybackSource("AI")

        viewModel.onPlayerQueueChanged(
            queue = queue,
            currentIndex = 0,
            positionMs = 0L,
            durationMs = 42_000L,
            isPlaying = true,
        )

        assertEquals(nextTrack.id, viewModel.playbackState.currentTrack?.id)
        val history = RadioHistoryStore(
            application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        ).loadSnapshot(System.currentTimeMillis())
        assertFalse(history.events.any { event -> event.trackId == clippedTrack.id })
    }

    @Test
    fun dislikeCurrentRadioTrack_canUndoRecommendationFeedback() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val dislikedTrack = track(id = "radio-dislike", title = "Radio Dislike")
        val nextTrack = track(id = "radio-next", title = "Radio Next")
        val queue = listOf(dislikedTrack, nextTrack)
        viewModel.onPlayerQueueChanged(
            queue = queue,
            currentIndex = 0,
            positionMs = 90_000L,
            durationMs = dislikedTrack.durationMs,
            isPlaying = true,
        )
        viewModel.setPrivateField("radioSession", radioSession(queue))
        viewModel.applyPlaybackSource("AI")

        viewModel.dislikeCurrentRadioTrack()

        val notice = viewModel.aiRecommendationState.feedbackNotice
        val historyAfterDislike = RadioHistoryStore(
            application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        ).loadSnapshot(System.currentTimeMillis())
        assertEquals(dislikedTrack.id, notice?.trackId)
        assertTrue(dislikedTrack.id in historyAfterDislike.negativeTrackIds)
        assertEquals(
            RadioFeedbackType.STRONG_NEGATIVE,
            historyAfterDislike.events.last { it.trackId == dislikedTrack.id }.type,
        )
        assertTrue(
            dislikedTrack.id in (
                viewModel.getPrivateField("radioSession") as RadioSessionState
            ).skippedTrackIds,
        )

        viewModel.undoLastRadioDislike(notice?.trackId.orEmpty())

        val historyAfterUndo = RadioHistoryStore(
            application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        ).loadSnapshot(System.currentTimeMillis())
        assertFalse(dislikedTrack.id in historyAfterUndo.negativeTrackIds)
        assertFalse(
            dislikedTrack.id in (
                viewModel.getPrivateField("radioSession") as RadioSessionState
            ).skippedTrackIds,
        )
        assertNull(viewModel.aiRecommendationState.feedbackNotice)
    }

    @Test
    fun playAiRecommendations_withoutFavorites_keepsSettingsClosedAndShowsGuidance() {
        val viewModel = PlayerViewModel(FakeApplication())

        viewModel.playAiRecommendations()

        assertFalse(viewModel.aiSettingsState.isVisible)
        assertEquals(
            "先收藏几首喜欢的歌，再开始探索电台。",
            viewModel.aiRecommendationState.errorMessage,
        )
    }

    @Test
    fun prepareTrackForPlayback_resolvesCurrentTrackBeforeRemainingQueue() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val neteaseSource = RecordingMusicSourceRepository(source = TrackSource.NETEASE)
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = neteaseSource,
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )
        val queue = listOf(
            unresolvedTrack(id = "start").copy(
                album = "Album start",
                coverUrl = "https://cover.example/start.jpg",
            ),
            unresolvedTrack(id = "next-1").copy(
                album = "Album next-1",
                coverUrl = "https://cover.example/next-1.jpg",
            ),
            unresolvedTrack(id = "next-2").copy(
                album = "Album next-2",
                coverUrl = "https://cover.example/next-2.jpg",
            ),
        )

        viewModel.invokePrepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = true,
            startPositionMs = 0L,
            sourceName = "REGULAR",
        )
        advanceUntilIdle()
        var attempts = 0
        while (
            (
                neteaseSource.resolveCalls.size < 3 ||
                    (viewModel.pendingPlayerCommand as? PlayerCommand.LoadTrack)?.queue?.size != 3
            ) &&
            attempts < 50
        ) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        assertEquals(
            listOf(
                listOf("netease:start"),
                listOf("netease:next-1"),
                listOf("netease:next-2"),
            ),
            neteaseSource.resolveCalls,
        )
    }

    @Test
    fun prepareTrackForPlayback_neverEmitsUnresolvedMediaItems() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = PlayerViewModel(FakeApplication())
        val queue = listOf(
            track(id = "ready", title = "Ready"),
            unresolvedTrack(id = "pending"),
        )

        viewModel.invokePrepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = true,
            startPositionMs = 0L,
            sourceName = "AI",
        )

        val command = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals(listOf("netease:ready"), command.queue.map { it.id })
        assertTrue(command.queue.all { it.audioUrl.isNotBlank() })
        assertEquals(0, command.index)
    }

    @Test
    fun onPlayerError_reResolvesFailedTrackAndKeepsAutoPlayIntent() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val neteaseSource = RecordingMusicSourceRepository(source = TrackSource.NETEASE)
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = neteaseSource,
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )
        val failedTrack = track(id = "expired", title = "Expired").copy(
            album = "Expired Album",
            coverUrl = "https://cover.example/expired.jpg",
        )
        viewModel.onPlayerQueueChanged(
            queue = listOf(failedTrack),
            currentIndex = 0,
            positionMs = 18L,
            durationMs = failedTrack.durationMs,
            isPlaying = false,
            playWhenReady = true,
        )
        viewModel.applyPlaybackSource("AI")

        viewModel.onPlayerError("Source error")
        advanceUntilIdle()
        var attempts = 0
        while (viewModel.playbackState.currentTrack?.audioUrl.isNullOrBlank() && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        val command = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals("netease:expired", command.queue[command.index].id)
        assertTrue(command.queue.all { it.audioUrl.isNotBlank() })
        assertTrue(command.playWhenReady)
        assertEquals(18L, command.startPositionMs)
    }

    @Test
    fun onPlayerError_afterRetry_skipsToNextPlayableTrack() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val neteaseSource = RecordingMusicSourceRepository(source = TrackSource.NETEASE)
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = neteaseSource,
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )
        val first = track(id = "broken", title = "Broken").copy(
            album = "Broken Album",
            coverUrl = "https://cover.example/broken.jpg",
        )
        val next = track(id = "next", title = "Next").copy(
            album = "Next Album",
            coverUrl = "https://cover.example/next.jpg",
        )
        viewModel.onPlayerQueueChanged(
            queue = listOf(first, next),
            currentIndex = 0,
            positionMs = 10L,
            durationMs = first.durationMs,
            isPlaying = false,
            playWhenReady = true,
        )
        viewModel.applyPlaybackSource("AI")

        viewModel.onPlayerError("Source error")
        advanceUntilIdle()
        var attempts = 0
        while (viewModel.playbackState.currentTrack?.audioUrl.isNullOrBlank() && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }
        viewModel.onPlayerError("Source error")
        advanceUntilIdle()

        val command = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals("netease:next", command.queue[command.index].id)
        assertTrue(command.playWhenReady)
    }

    @Test
    fun onPlayerQueueChanged_preservesAutoPlayIntentWhileBuffering() {
        val viewModel = PlayerViewModel(FakeApplication())
        val bufferingTrack = track(id = "buffering", title = "Buffering")

        viewModel.onPlayerQueueChanged(
            queue = listOf(bufferingTrack),
            currentIndex = 0,
            positionMs = 0L,
            durationMs = bufferingTrack.durationMs,
            isPlaying = false,
            playWhenReady = true,
            isPreparing = true,
        )

        assertFalse(viewModel.playbackState.isPlaying)
        assertTrue(viewModel.playbackState.playWhenReady)
        assertTrue(viewModel.playbackState.isPreparing)
    }

    @Test
    fun onPlayerQueueChanged_ignoresTransientEmptyQueueWhileRadioIsPreparing() {
        val viewModel = PlayerViewModel(FakeApplication())
        val preparingTrack = unresolvedTrack("preparing")
        viewModel.onPlayerQueueChanged(
            queue = listOf(preparingTrack),
            currentIndex = 0,
            positionMs = 0L,
            durationMs = preparingTrack.durationMs,
            isPlaying = false,
            playWhenReady = true,
            isPreparing = true,
        )
        viewModel.setPrivateField("radioSession", radioSession(listOf(preparingTrack)))
        viewModel.applyPlaybackSource("AI")

        viewModel.onPlayerQueueChanged(
            queue = emptyList(),
            currentIndex = 0,
            positionMs = 0L,
            durationMs = 0L,
            isPlaying = false,
        )

        assertEquals("AI", viewModel.getPlaybackSource())
        assertTrue(viewModel.playbackState.isPreparing)
        assertTrue(viewModel.playbackState.playWhenReady)
        assertEquals(preparingTrack.id, viewModel.playbackState.currentTrack?.id)
        assertTrue(viewModel.getPrivateField("radioSession") is RadioSessionState)
    }

    @Test
    fun onPlayerQueueChanged_ignoresInitialEmptyQueueBeforeRadioResultsArrive() {
        val viewModel = PlayerViewModel(FakeApplication())
        viewModel.setPrivateField("radioSession", RadioSessionState(sessionId = 1L, isLoadingMore = true))
        viewModel.applyPlaybackSource("AI")

        viewModel.onPlayerQueueChanged(
            queue = emptyList(),
            currentIndex = 0,
            positionMs = 0L,
            durationMs = 0L,
            isPlaying = false,
        )

        assertEquals("AI", viewModel.getPlaybackSource())
        assertTrue(viewModel.getPrivateField("radioSession") is RadioSessionState)
    }

    @Test
    fun prepareTrackForPlayback_radioFallsForwardWhenRequestedTrackIsUnavailable() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val neteaseSource = RecordingMusicSourceRepository(
            source = TrackSource.NETEASE,
            unplayableTrackIds = setOf("netease:blocked"),
        )
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = neteaseSource,
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )
        val queue = listOf(
            unresolvedTrack("blocked").copy(
                album = "Blocked Album",
                coverUrl = "https://cover.example/blocked.jpg",
            ),
            unresolvedTrack("playable-next").copy(
                album = "Next Album",
                coverUrl = "https://cover.example/playable-next.jpg",
            ),
        )

        viewModel.invokePrepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = true,
            startPositionMs = 90_000L,
            sourceName = "AI",
        )
        advanceUntilIdle()
        var attempts = 0
        while (
            (
                viewModel.playbackState.currentTrack?.id != "netease:playable-next" ||
                    viewModel.playbackState.currentTrack?.audioUrl.isNullOrBlank()
            ) &&
            attempts < 50
        ) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        assertEquals("netease:playable-next", viewModel.playbackState.currentTrack?.id)
        assertTrue(viewModel.playbackState.currentTrack?.audioUrl?.isNotBlank() == true)
        val command = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals(0, command.index)
        assertEquals(0L, command.startPositionMs)
        assertTrue(command.queue.all { it.audioUrl.isNotBlank() })
        assertFalse(command.repeatQueue)
        assertEquals(
            listOf("netease:blocked", "netease:playable-next"),
            neteaseSource.resolveCalls.single(),
        )
    }

    @Test
    fun prefetchUnresolvedQueue_removesUnavailableTracksFromRadioSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val unavailableIds = setOf("netease:missing-1", "netease:missing-2")
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = RecordingMusicSourceRepository(
                    source = TrackSource.NETEASE,
                    unplayableTrackIds = unavailableIds,
                ),
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )
        val current = track("current-playable", "Current Playable")
        val queue = listOf(current, unresolvedTrack("missing-1"), unresolvedTrack("missing-2"))
        viewModel.setPrivateField("radioSession", radioSession(queue))

        viewModel.invokePrepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = true,
            startPositionMs = 0L,
            sourceName = "AI",
        )
        advanceUntilIdle()
        var session = viewModel.getPrivateField("radioSession") as RadioSessionState
        var attempts = 0
        while (!session.unavailableTrackIds.containsAll(unavailableIds) && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            session = viewModel.getPrivateField("radioSession") as RadioSessionState
            attempts += 1
        }

        assertTrue(session.unavailableTrackIds.containsAll(unavailableIds))
        assertEquals(listOf(current.id), session.queuedRecommendations.map { it.track.id })
    }

    @Test
    fun queueMoreRadioRecommendations_resolvesFirstAppendedTrackBeforeAdvancing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val neteaseSource = RecordingMusicSourceRepository(source = TrackSource.NETEASE)
        val library = MusicLibraryRepository(
            neteaseRepository = neteaseSource,
            kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
        )
        val appendedTrack = unresolvedTrack("appended").copy(
            album = "Appended Album",
            coverUrl = "https://cover.example/appended.jpg",
        )
        val fastSource = object : RadioCandidateSource {
            override suspend fun requestRadioCandidates(
                settings: com.twocents.player.data.AiServiceConfig,
                request: com.twocents.player.data.RadioRecommendationRequest,
            ): List<AiSuggestedTrack> {
                return listOf(
                    AiSuggestedTrack(
                        title = appendedTrack.title,
                        artist = appendedTrack.artist,
                        resolvedTrack = appendedTrack,
                    ),
                )
            }
        }
        viewModel.setPrivateField("musicLibraryRepository", library)
        viewModel.setPrivateField(
            "radioEngine",
            RadioReplenishmentEngine(
                retriever = com.twocents.player.data.RadioCandidateRetriever(similarSource = fastSource),
                trackLookup = library,
            ),
        )
        val current = track("current", "Current")
        viewModel.onPlayerQueueChanged(
            queue = listOf(current),
            currentIndex = 0,
            positionMs = 30_000L,
            durationMs = current.durationMs,
            isPlaying = true,
        )
        viewModel.setPrivateFavoritesState(FavoritesUiState(tracks = listOf(track("seed", "Seed"))))
        viewModel.setPrivateField("radioSession", radioSession(listOf(current)))
        viewModel.applyPlaybackSource("AI")

        viewModel.invokeQueueMoreRecommendations(force = true, advanceToFirstNewTrack = true)
        advanceUntilIdle()
        var attempts = 0
        while (
            (
                viewModel.playbackState.currentTrack?.id != "netease:appended" ||
                    viewModel.playbackState.currentTrack?.audioUrl.isNullOrBlank()
            ) &&
            attempts < 50
        ) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        assertEquals("netease:appended", viewModel.playbackState.currentTrack?.id)
        assertTrue(viewModel.playbackState.currentTrack?.audioUrl?.isNotBlank() == true)
        val playbackCommand = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        viewModel.onPlayerCommandHandled(playbackCommand.id)
        viewModel.onPlayerQueueChanged(playbackCommand.queue, playbackCommand.index, 0L, appendedTrack.durationMs, true)
        viewModel.onPlayerIsPlayingChanged(true)
        viewModel.onPlayerProgress(1_000L, appendedTrack.durationMs)
        val historyStore = RadioHistoryStore(
                application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
            )
        var exposureRecorded = false
        repeat(50) {
            exposureRecorded = historyStore.loadSnapshot().recentTrackIds.contains("netease:appended")
            if (exposureRecorded) return@repeat
            Thread.sleep(20L)
        }
        assertTrue(exposureRecorded)
    }

    @Test
    fun radioSessionStore_expiresStaleRecommendationQueue() {
        val application = FakeApplication()
        var nowMs = 10_000L
        val store = RadioSessionStore(application) { nowMs }
        store.saveRecommendations(
            listOf(AiRecommendedTrack(track("cached", "Cached"), "cached reason")),
        )

        assertEquals(1, store.loadRecommendations().size)

        nowMs += RadioSessionStore.RECOMMENDATIONS_TTL_MS + 1L
        assertTrue(store.loadRecommendations().isEmpty())
    }

    @Test
    fun prepareTrackForPlayback_enrichesCurrentTrackArtworkFromAlternateSourceMetadata() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val targetTrack = Track(
            id = "netease:art",
            source = TrackSource.NETEASE,
            sourceId = "art",
            title = "Title art",
            artist = "Artist art",
            durationMs = 180_000L,
            audioUrl = "https://audio.example/art.mp3",
        )
        val kuwoMatch = Track(
            id = "kuwo:art-alt",
            source = TrackSource.KUWO,
            sourceId = "art-alt",
            title = "Title art",
            artist = "Artist art",
            album = "Artwork Album",
            coverUrl = "https://cover.example/art.jpg",
        )
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = RecordingMusicSourceRepository(source = TrackSource.NETEASE),
                kuwoRepository = RecordingMusicSourceRepository(
                    source = TrackSource.KUWO,
                    bestMatch = kuwoMatch,
                ),
            ),
        )

        viewModel.invokePrepareTrackForPlayback(
            queue = listOf(targetTrack),
            index = 0,
            playWhenReady = true,
            startPositionMs = 0L,
            sourceName = "REGULAR",
        )
        advanceUntilIdle()
        var attempts = 0
        while (viewModel.playbackState.currentTrack?.coverUrl.isNullOrBlank() && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        assertEquals("https://cover.example/art.jpg", viewModel.playbackState.currentTrack?.coverUrl)
        assertEquals("Artwork Album", viewModel.playbackState.currentTrack?.album)
        assertEquals("https://cover.example/art.jpg", viewModel.playbackState.playlist.single().coverUrl)
    }

    @Test
    fun openSearch_setsSearchPageVisible() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)

        assertFalse(viewModel.isSearchPageVisible)

        viewModel.openSearch()

        assertTrue(viewModel.isSearchPageVisible)
    }

    @Test
    fun openSearch_keepsExistingSearchQueryAndResults() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val existingResults = listOf(
            track(id = "existing-1", title = "Existing 1"),
            track(id = "existing-2", title = "Existing 2"),
        )
        viewModel.setPrivateSearchState(
            viewModel.searchState.copy(
                query = "existing query",
                activeQuery = "existing query",
                results = existingResults,
                hasSearched = true,
            ),
        )
        val existingState = viewModel.searchState

        viewModel.openSearch()

        assertEquals(existingState, viewModel.searchState)
        assertTrue(viewModel.isSearchPageVisible)
    }

    @Test
    fun closeSearch_hidesSearchPage() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)

        viewModel.openSearch()
        assertTrue(viewModel.isSearchPageVisible)

        viewModel.closeSearch()

        assertFalse(viewModel.isSearchPageVisible)
    }

    @Test
    fun selectTrack_closesSearchPageAfterQueueingPlayback() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val track = track(id = "search-track", title = "Search Track")

        viewModel.openSearch()
        assertTrue(viewModel.isSearchPageVisible)

        viewModel.selectTrack(track)

        assertFalse(viewModel.isSearchPageVisible)
        assertEquals(track.id, viewModel.playbackState.currentTrack?.id)
    }

    @Test
    fun selectTrack_keepsSearchDataButReturnsToHomeLayer() {
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val results = listOf(
            track(id = "search-1", title = "Search 1"),
            track(id = "search-2", title = "Search 2"),
        )
        viewModel.setPrivateSearchState(
            viewModel.searchState.copy(
                query = "search query",
                activeQuery = "search query",
                results = results,
                hasSearched = true,
            ),
        )
        viewModel.openSearch()

        viewModel.selectTrack(results.first())

        assertFalse(viewModel.isSearchPageVisible)
        assertEquals("search query", viewModel.searchState.query)
        assertEquals("search query", viewModel.searchState.activeQuery)
        assertEquals(results.map { it.id }, viewModel.searchState.results.map { it.id })
        assertEquals(results.first().id, viewModel.playbackState.currentTrack?.id)
    }

    @Test
    fun prepareTrackForPlayback_radioProbeFallForward_unblocksPlayerEventsAndProgress() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val neteaseSource = RecordingMusicSourceRepository(
            source = TrackSource.NETEASE,
            unplayableTrackIds = setOf("netease:blocked"),
        )
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = neteaseSource,
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )
        val queue = listOf(
            unresolvedTrack("blocked").copy(album = "Blocked Album", coverUrl = "https://cover.example/blocked.jpg"),
            unresolvedTrack("playable-next").copy(album = "Next Album", coverUrl = "https://cover.example/playable-next.jpg"),
        )

        viewModel.invokePrepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = true,
            startPositionMs = 0L,
            sourceName = "AI",
        )
        advanceUntilIdle()
        var attempts = 0
        while (viewModel.pendingPlayerCommand == null && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        val loadCommand = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals("netease:playable-next", loadCommand.queue[loadCommand.index].id)
        viewModel.onPlayerCommandHandled(loadCommand.id)
        viewModel.onPlayerQueueChanged(
            queue = loadCommand.queue,
            currentIndex = loadCommand.index,
            positionMs = 5_000L,
            durationMs = loadCommand.queue[loadCommand.index].durationMs,
            isPlaying = true,
            playWhenReady = true,
        )
        viewModel.onPlayerProgress(12_000L, loadCommand.queue[loadCommand.index].durationMs)

        assertEquals(12_000L, viewModel.playbackState.currentPositionMs)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun prepareTrackForPlayback_whenResolutionFails_clearsAwaitingPlayerTrackId() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = PlayerViewModel(FakeApplication())
        val neteaseSource = RecordingMusicSourceRepository(
            source = TrackSource.NETEASE,
            unplayableTrackIds = setOf("netease:blocked"),
        )
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = neteaseSource,
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )

        viewModel.invokePrepareTrackForPlayback(
            queue = listOf(unresolvedTrack("blocked")),
            index = 0,
            playWhenReady = true,
            startPositionMs = 0L,
            sourceName = "REGULAR",
        )
        advanceUntilIdle()
        var attempts = 0
        while (viewModel.playbackState.isPreparing && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        val fallback = track("fallback", "Fallback")
        viewModel.onPlayerQueueChanged(listOf(fallback), 0, 1_000L, fallback.durationMs, true)

        assertEquals(fallback.id, viewModel.playbackState.currentTrack?.id)
        assertEquals(1_000L, viewModel.playbackState.currentPositionMs)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun queueMoreRadioRecommendations_whenSkipNextArrivesDuringInFlightRefill_advancesAfterRefillCompletes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val library = MusicLibraryRepository(
            neteaseRepository = RecordingMusicSourceRepository(source = TrackSource.NETEASE),
            kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
        )
        val refillGate = CompletableDeferred<Unit>()
        val appendedTrack = track("appended", "Appended").copy(
            album = "Appended Album",
            coverUrl = "https://cover.example/appended.jpg",
        )
        val gatedSource = object : RadioCandidateSource {
            override suspend fun requestRadioCandidates(
                settings: com.twocents.player.data.AiServiceConfig,
                request: com.twocents.player.data.RadioRecommendationRequest,
            ): List<AiSuggestedTrack> {
                refillGate.await()
                return listOf(
                    AiSuggestedTrack(
                        title = appendedTrack.title,
                        artist = appendedTrack.artist,
                        resolvedTrack = appendedTrack,
                    ),
                )
            }
        }
        viewModel.setPrivateField("musicLibraryRepository", library)
        viewModel.setPrivateField(
            "radioEngine",
            RadioReplenishmentEngine(
                retriever = com.twocents.player.data.RadioCandidateRetriever(similarSource = gatedSource),
                trackLookup = library,
            ),
        )
        val current = track("current", "Current")
        viewModel.onPlayerQueueChanged(listOf(current), 0, 30_000L, current.durationMs, true)
        viewModel.setPrivateFavoritesState(FavoritesUiState(tracks = listOf(track("seed", "Seed"))))
        viewModel.setPrivateField("radioSession", radioSession(listOf(current)))
        viewModel.applyPlaybackSource("AI")

        // Background auto-refill starts first (advanceToFirstNewTrack = false).
        viewModel.invokeQueueMoreRecommendations(force = false, advanceToFirstNewTrack = false)
        // User hits skipNext at end of queue while refill is still in flight.
        viewModel.skipNext()
        refillGate.complete(Unit)

        var attempts = 0
        while (
            (
                viewModel.playbackState.currentTrack?.id != appendedTrack.id ||
                    viewModel.pendingPlayerCommand !is PlayerCommand.LoadTrack
            ) &&
            attempts < 50
        ) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        assertEquals(appendedTrack.id, viewModel.playbackState.currentTrack?.id)
        val loadCommand = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals(appendedTrack.id, loadCommand.queue[loadCommand.index].id)
        assertTrue(loadCommand.playWhenReady)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun maybeEndAiPlaybackIfQueueDrained_doesNotKillRadioWhilePreparing() {
        val viewModel = PlayerViewModel(FakeApplication())
        val current = track("last", "Last", durationMs = 180_000L)
        viewModel.setPrivateField("radioSession", radioSession(listOf(current)))
        viewModel.applyPlaybackSource("AI")

        viewModel.onPlayerQueueChanged(
            queue = listOf(current),
            currentIndex = 0,
            positionMs = current.durationMs - 500L,
            durationMs = current.durationMs,
            isPlaying = false,
            playWhenReady = true,
            isPreparing = true,
        )

        assertEquals("AI", viewModel.getPlaybackSource())
        assertTrue(viewModel.aiRecommendationState.isActive)
        assertTrue(viewModel.getPrivateField("radioSession") is RadioSessionState)
    }

    @Test
    fun emitPlayerCommand_updateQueueDoesNotDropPendingPlayOrSeekCommand() {
        val viewModel = PlayerViewModel(FakeApplication())
        val current = track("current", "Current")
        val next = track("next", "Next")
        viewModel.onPlayerQueueChanged(listOf(current), 0, 10_000L, current.durationMs, true)

        viewModel.seekTo(30_000L)
        viewModel.invokePublishQueue(listOf(current, next), "REGULAR")

        val firstCommand = viewModel.pendingPlayerCommand
        assertTrue("Expected SeekTo at queue head, got $firstCommand", firstCommand is PlayerCommand.SeekTo)
        assertEquals(30_000L, (firstCommand as PlayerCommand.SeekTo).positionMs)

        viewModel.onPlayerCommandHandled(firstCommand.id)
        val secondCommand = viewModel.pendingPlayerCommand
        assertTrue("Expected UpdateQueue after SeekTo, got $secondCommand", secondCommand is PlayerCommand.UpdateQueue)
        assertEquals(listOf(current.id, next.id), (secondCommand as PlayerCommand.UpdateQueue).queue.map { it.id })
    }

    @Test
    fun queueMoreRadioRecommendations_resetsLastAutoAppendRemainingCountAcrossWaves() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val library = MusicLibraryRepository(
            neteaseRepository = RecordingMusicSourceRepository(source = TrackSource.NETEASE),
            kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
        )
        val waveTracks = ArrayDeque(
            listOf(
                track("wave-1", "Wave 1"),
                track("wave-2", "Wave 2"),
            ),
        )
        var requestCount = 0
        val waveSource = object : RadioCandidateSource {
            override suspend fun requestRadioCandidates(
                settings: com.twocents.player.data.AiServiceConfig,
                request: com.twocents.player.data.RadioRecommendationRequest,
            ): List<AiSuggestedTrack> {
                requestCount += 1
                val next = waveTracks.removeFirstOrNull() ?: return emptyList()
                return listOf(AiSuggestedTrack(next.title, next.artist, resolvedTrack = next))
            }
        }
        viewModel.setPrivateField("musicLibraryRepository", library)
        viewModel.setPrivateField(
            "radioEngine",
            RadioReplenishmentEngine(
                retriever = com.twocents.player.data.RadioCandidateRetriever(similarSource = waveSource),
                trackLookup = library,
            ),
        )
        val track1 = track("t1", "T1")
        val track2 = track("t2", "T2")
        viewModel.setPrivateFavoritesState(FavoritesUiState(tracks = listOf(track("seed", "Seed"))))
        viewModel.setPrivateField("radioSession", radioSession(listOf(track1, track2)))
        viewModel.applyPlaybackSource("AI")

        // Wave 1: remainingCount = 2 triggers replenishment and appends wave-1.
        viewModel.onPlayerQueueChanged(listOf(track1, track2), 0, 5_000L, track1.durationMs, true)
        var attempts = 0
        while (viewModel.playbackState.playlist.none { it.id == "netease:wave-1" } && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }
        assertEquals(1, requestCount)

        // Advance to track2: remainingCount is 2 again (track2 + wave-1). Wave 2 must still trigger.
        val queueAfterWave1 = viewModel.playbackState.playlist
        val track2Index = queueAfterWave1.indexOfFirst { it.id == track2.id }
        viewModel.onPlayerQueueChanged(queueAfterWave1, track2Index, 0L, track2.durationMs, true)
        attempts = 0
        while (viewModel.playbackState.playlist.none { it.id == "netease:wave-2" } && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }
        assertEquals(2, requestCount)
        assertTrue(viewModel.playbackState.playlist.any { it.id == "netease:wave-2" })
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun prefetchUnresolvedQueue_includesRemainingUnresolvedRadioSessionTracks() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val neteaseSource = RecordingMusicSourceRepository(source = TrackSource.NETEASE)
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = neteaseSource,
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )
        val first = track("first", "First").copy(album = "A1", coverUrl = "https://cover.example/1.jpg")
        val second = track("second", "Second").copy(album = "A2", coverUrl = "https://cover.example/2.jpg")
        val orphaned = unresolvedTrack("orphaned").copy(album = "A3", coverUrl = "https://cover.example/3.jpg")
        viewModel.setPrivateField("radioSession", radioSession(listOf(first, second, orphaned)))

        // Simulate skipping to `second` when `playbackState.playlist` only held [first, second].
        viewModel.invokePrepareTrackForPlayback(
            queue = listOf(first, second),
            index = 1,
            playWhenReady = true,
            startPositionMs = 0L,
            sourceName = "AI",
        )
        var attempts = 0
        while (viewModel.playbackState.playlist.none { it.id == orphaned.id } && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        assertTrue(viewModel.playbackState.playlist.any { it.id == orphaned.id && it.audioUrl.isNotBlank() })
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun replanRadioQueue_cancelsInFlightPrefetchJob() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val library = MusicLibraryRepository(
            neteaseRepository = RecordingMusicSourceRepository(source = TrackSource.NETEASE),
            kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
        )
        viewModel.setPrivateField("musicLibraryRepository", library)
        viewModel.setPrivateField(
            "radioEngine",
            RadioReplenishmentEngine(
                retriever = com.twocents.player.data.RadioCandidateRetriever(),
                trackLookup = library,
            ),
        )
        val current = track("current", "Current").copy(album = "A1", coverUrl = "https://cover.example/1.jpg")
        val pending = unresolvedTrack("pending").copy(album = "A2", coverUrl = "https://cover.example/2.jpg")
        viewModel.setPrivateFavoritesState(FavoritesUiState(tracks = listOf(track("seed", "Seed"))))
        viewModel.setPrivateField("radioSession", radioSession(listOf(current, pending)))
        viewModel.invokePrepareTrackForPlayback(
            queue = listOf(current, pending),
            index = 0,
            playWhenReady = true,
            startPositionMs = 0L,
            sourceName = "AI",
        )
        val prefetchJob = viewModel.getPrivateField("queuePrefetchJob") as? Job
        assertTrue("Expected prefetch job to be active before replan", prefetchJob?.isActive == true)

        viewModel.setRadioSteer("放松")

        assertTrue("Expected replanRadioQueue to cancel in-flight prefetchJob", prefetchJob?.isCancelled == true)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun queueMoreRadioRecommendations_retriesOnceAfterTransientFailureWhenWaitingToAdvance() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val library = MusicLibraryRepository(
            neteaseRepository = RecordingMusicSourceRepository(source = TrackSource.NETEASE),
            kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
        )
        val appendedTrack = track("recovered", "Recovered").copy(
            album = "Recovered Album",
            coverUrl = "https://cover.example/recovered.jpg",
        )
        var attemptsCount = 0
        val flakySource = object : RadioCandidateSource {
            override suspend fun requestRadioCandidates(
                settings: com.twocents.player.data.AiServiceConfig,
                request: com.twocents.player.data.RadioRecommendationRequest,
            ): List<AiSuggestedTrack> {
                attemptsCount += 1
                if (attemptsCount == 1) {
                    throw java.io.IOException("transient timeout")
                }
                return listOf(
                    AiSuggestedTrack(
                        title = appendedTrack.title,
                        artist = appendedTrack.artist,
                        resolvedTrack = appendedTrack,
                    ),
                )
            }
        }
        viewModel.setPrivateField("musicLibraryRepository", library)
        viewModel.setPrivateField(
            "radioEngine",
            RadioReplenishmentEngine(
                retriever = com.twocents.player.data.RadioCandidateRetriever(similarSource = flakySource),
                trackLookup = library,
            ),
        )
        val current = track("current", "Current")
        viewModel.onPlayerQueueChanged(listOf(current), 0, 30_000L, current.durationMs, true)
        viewModel.setPrivateFavoritesState(FavoritesUiState(tracks = listOf(track("seed", "Seed"))))
        viewModel.setPrivateField("radioSession", radioSession(listOf(current)))
        viewModel.applyPlaybackSource("AI")

        viewModel.invokeQueueMoreRecommendations(force = true, advanceToFirstNewTrack = true)
        var poll = 0
        while (viewModel.playbackState.currentTrack?.id != appendedTrack.id && poll < 50) {
            advanceTimeBy(2_500L)
            advanceUntilIdle()
            Thread.sleep(20L)
            poll += 1
        }

        assertEquals(2, attemptsCount)
        assertEquals(appendedTrack.id, viewModel.playbackState.currentTrack?.id)
        val loadCommand = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals(appendedTrack.id, loadCommand.queue[loadCommand.index].id)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun onPlayerError_delaysFirstRecoveryAttemptBeforeReResolving() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val neteaseSource = RecordingMusicSourceRepository(source = TrackSource.NETEASE)
        viewModel.setPrivateField(
            "musicLibraryRepository",
            MusicLibraryRepository(
                neteaseRepository = neteaseSource,
                kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
            ),
        )
        val failedTrack = track(id = "delayed", title = "Delayed").copy(
            album = "Delayed Album",
            coverUrl = "https://cover.example/delayed.jpg",
        )
        viewModel.onPlayerQueueChanged(
            queue = listOf(failedTrack),
            currentIndex = 0,
            positionMs = 18L,
            durationMs = failedTrack.durationMs,
            isPlaying = false,
            playWhenReady = true,
        )
        viewModel.applyPlaybackSource("AI")

        viewModel.onPlayerError("Source error")
        runCurrent()
        Thread.sleep(50L)
        advanceTimeBy(700L)
        runCurrent()
        assertTrue("Expected first recovery attempt to delay before resolving", neteaseSource.resolveCalls.isEmpty())

        advanceTimeBy(200L)
        advanceUntilIdle()
        var attempts = 0
        while (viewModel.playbackState.currentTrack?.audioUrl.isNullOrBlank() && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        val command = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals("netease:delayed", command.queue[command.index].id)
        assertTrue(command.playWhenReady)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun onPlayerQueueChanged_whenPlaybackEndedOnLastRadioTrack_refillsAndLoadsNextTrack() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val library = MusicLibraryRepository(
            neteaseRepository = RecordingMusicSourceRepository(source = TrackSource.NETEASE),
            kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
        )
        val appendedTrack = track("next-after-end", "Next After End").copy(
            album = "End Album",
            coverUrl = "https://cover.example/next-after-end.jpg",
        )
        val fastSource = object : RadioCandidateSource {
            override suspend fun requestRadioCandidates(
                settings: com.twocents.player.data.AiServiceConfig,
                request: com.twocents.player.data.RadioRecommendationRequest,
            ): List<AiSuggestedTrack> {
                return listOf(AiSuggestedTrack(appendedTrack.title, appendedTrack.artist, resolvedTrack = appendedTrack))
            }
        }
        viewModel.setPrivateField("musicLibraryRepository", library)
        viewModel.setPrivateField(
            "radioEngine",
            RadioReplenishmentEngine(
                retriever = com.twocents.player.data.RadioCandidateRetriever(similarSource = fastSource),
                trackLookup = library,
            ),
        )
        val lastTrack = track("last", "Last", durationMs = 180_000L)
        viewModel.setPrivateFavoritesState(FavoritesUiState(tracks = listOf(track("seed", "Seed"))))
        viewModel.setPrivateField("radioSession", radioSession(listOf(lastTrack)))
        viewModel.applyPlaybackSource("AI")

        viewModel.onPlayerQueueChanged(
            queue = listOf(lastTrack),
            currentIndex = 0,
            positionMs = lastTrack.durationMs,
            durationMs = lastTrack.durationMs,
            isPlaying = false,
            playWhenReady = true,
            isPreparing = false,
            playbackEnded = true,
        )

        var attempts = 0
        while (viewModel.playbackState.currentTrack?.id != appendedTrack.id && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        assertEquals("AI", viewModel.getPlaybackSource())
        assertEquals(appendedTrack.id, viewModel.playbackState.currentTrack?.id)
        val loadCommand = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals(appendedTrack.id, loadCommand.queue[loadCommand.index].id)
        assertTrue(loadCommand.playWhenReady)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun onPlayerQueueChanged_whenPlaybackEndedDuringInFlightRefill_advancesAfterRefillCompletes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val application = FakeApplication()
        val viewModel = PlayerViewModel(application)
        val library = MusicLibraryRepository(
            neteaseRepository = RecordingMusicSourceRepository(source = TrackSource.NETEASE),
            kuwoRepository = RecordingMusicSourceRepository(source = TrackSource.KUWO),
        )
        val refillGate = CompletableDeferred<Unit>()
        val appendedTrack = track("after-inflight", "After Inflight").copy(
            album = "Inflight Album",
            coverUrl = "https://cover.example/after-inflight.jpg",
        )
        val gatedSource = object : RadioCandidateSource {
            override suspend fun requestRadioCandidates(
                settings: com.twocents.player.data.AiServiceConfig,
                request: com.twocents.player.data.RadioRecommendationRequest,
            ): List<AiSuggestedTrack> {
                refillGate.await()
                return listOf(AiSuggestedTrack(appendedTrack.title, appendedTrack.artist, resolvedTrack = appendedTrack))
            }
        }
        viewModel.setPrivateField("musicLibraryRepository", library)
        viewModel.setPrivateField(
            "radioEngine",
            RadioReplenishmentEngine(
                retriever = com.twocents.player.data.RadioCandidateRetriever(similarSource = gatedSource),
                trackLookup = library,
            ),
        )
        val lastTrack = track("last-inflight", "Last Inflight", durationMs = 180_000L)
        viewModel.onPlayerQueueChanged(listOf(lastTrack), 0, 150_000L, lastTrack.durationMs, true)
        viewModel.setPrivateFavoritesState(FavoritesUiState(tracks = listOf(track("seed", "Seed"))))
        viewModel.setPrivateField("radioSession", radioSession(listOf(lastTrack)))
        viewModel.applyPlaybackSource("AI")

        // Background auto-refill starts while song is playing.
        viewModel.invokeQueueMoreRecommendations(force = false, advanceToFirstNewTrack = false)
        // Song reaches STATE_ENDED before refill returns.
        viewModel.onPlayerQueueChanged(
            queue = listOf(lastTrack),
            currentIndex = 0,
            positionMs = lastTrack.durationMs,
            durationMs = lastTrack.durationMs,
            isPlaying = false,
            playWhenReady = true,
            isPreparing = false,
            playbackEnded = true,
        )
        refillGate.complete(Unit)

        var attempts = 0
        while (viewModel.playbackState.currentTrack?.id != appendedTrack.id && attempts < 50) {
            advanceUntilIdle()
            Thread.sleep(20L)
            attempts += 1
        }

        assertEquals("AI", viewModel.getPlaybackSource())
        assertEquals(appendedTrack.id, viewModel.playbackState.currentTrack?.id)
        val loadCommand = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals(appendedTrack.id, loadCommand.queue[loadCommand.index].id)
        assertTrue(loadCommand.playWhenReady)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun emitPlayerCommand_coalescesUpdateQueueAndClearsOnLoadTrack() {
        val viewModel = PlayerViewModel(FakeApplication())
        val first = track("first", "First")
        val second = track("second", "Second")
        val third = track("third", "Third")
        viewModel.onPlayerQueueChanged(listOf(first), 0, 10_000L, first.durationMs, true)

        viewModel.seekTo(20_000L)
        viewModel.invokePublishQueue(listOf(first, second), "REGULAR")
        viewModel.invokePublishQueue(listOf(first, second, third), "REGULAR")

        val seek = viewModel.pendingPlayerCommand as PlayerCommand.SeekTo
        viewModel.onPlayerCommandHandled(seek.id)
        val coalescedUpdate = viewModel.pendingPlayerCommand as PlayerCommand.UpdateQueue
        assertEquals(listOf(first.id, second.id, third.id), coalescedUpdate.queue.map { it.id })

        // LoadTrack clears queued UpdateQueue.
        viewModel.selectTrack(third)
        val load = viewModel.pendingPlayerCommand as PlayerCommand.LoadTrack
        assertEquals(third.id, load.queue[load.index].id)
        viewModel.onPlayerCommandHandled(load.id)
        assertNull(viewModel.pendingPlayerCommand)
    }

    private fun radioSession(queue: List<Track>): RadioSessionState {
        return RadioSessionState(
            sessionId = 1L,
            queuedRecommendations = queue.map { AiRecommendedTrack(it, "reason-${it.id}") },
        )
    }

    private fun track(
        id: String,
        title: String,
        durationMs: Long = 180_000L,
    ): Track {
        return Track(
            id = "netease:$id",
            source = TrackSource.NETEASE,
            sourceId = id,
            title = title,
            artist = "Artist $id",
            durationMs = durationMs,
            audioUrl = "https://audio.example/$id.mp3",
        )
    }

    private fun unresolvedTrack(id: String): Track {
        return Track(
            id = "netease:$id",
            source = TrackSource.NETEASE,
            sourceId = id,
            title = "Title $id",
            artist = "Artist $id",
            durationMs = 180_000L,
            audioUrl = "",
        )
    }

    private fun PlayerViewModel.applyPlaybackSource(name: String) {
        val enumValue = playbackSourceEnum(name)
        val method = PlayerViewModel::class.java.getDeclaredMethod("applyPlaybackSource", enumValue.javaClass)
        method.isAccessible = true
        method.invoke(this, enumValue)
    }

    private fun PlayerViewModel.playbackSourceEnum(name: String): Any {
        val field = PlayerViewModel::class.java.getDeclaredField("activePlaybackSource")
        field.isAccessible = true
        return field.type.enumConstants
            ?.first { constant -> (constant as Enum<*>).name == name }
            ?: error("Missing playback source enum $name")
    }

    private fun PlayerViewModel.getPlaybackSource(): String {
        val field = PlayerViewModel::class.java.getDeclaredField("activePlaybackSource")
        field.isAccessible = true
        return (field.get(this) as Enum<*>).name
    }

    private fun PlayerViewModel.setPrivateField(
        name: String,
        value: Any?,
    ) {
        val field = PlayerViewModel::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(this, value)
    }

    private fun PlayerViewModel.setPrivateSearchState(state: SearchUiState) {
        val method = PlayerViewModel::class.java.getDeclaredMethod("setSearchState", SearchUiState::class.java)
        method.isAccessible = true
        method.invoke(this, state)
    }

    private fun PlayerViewModel.setPrivateFavoritesState(state: FavoritesUiState) {
        val method = PlayerViewModel::class.java.getDeclaredMethod("setFavoritesState", FavoritesUiState::class.java)
        method.isAccessible = true
        method.invoke(this, state)
    }

    private fun PlayerViewModel.getPrivateField(name: String): Any? {
        val field = PlayerViewModel::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(this)
    }

    private fun PlayerViewModel.invokePrivate(name: String) {
        val method = PlayerViewModel::class.java.getDeclaredMethod(name)
        method.isAccessible = true
        method.invoke(this)
    }

    private fun PlayerViewModel.invokePublishQueue(queue: List<Track>, source: String) {
        val enumValue = playbackSourceEnum(source)
        val method = PlayerViewModel::class.java.getDeclaredMethod("publishResolvedQueue", List::class.java, Long::class.javaPrimitiveType, enumValue.javaClass)
        method.isAccessible = true
        method.invoke(this, queue, getPrivateField("latestPlaybackRequestId"), enumValue)
    }

    private fun PlayerViewModel.invokePrepareTrackForPlayback(
        queue: List<Track>,
        index: Int,
        playWhenReady: Boolean,
        startPositionMs: Long,
        sourceName: String,
    ) {
        val enumValue = playbackSourceEnum(sourceName)
        val method = PlayerViewModel::class.java.getDeclaredMethod(
            "prepareTrackForPlayback",
            List::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            enumValue.javaClass,
        )
        method.isAccessible = true
        method.invoke(this, queue, index, playWhenReady, startPositionMs, enumValue)
    }

    private fun PlayerViewModel.invokeQueueMoreRecommendations(
        force: Boolean,
        advanceToFirstNewTrack: Boolean,
    ) {
        val method = PlayerViewModel::class.java.getDeclaredMethod(
            "queueMoreAiRecommendations",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        method.invoke(this, force, advanceToFirstNewTrack)
    }

    private class FakeApplication : Application() {
        private val preferencesByName = mutableMapOf<String, SharedPreferences>()

        override fun getSharedPreferences(
            name: String?,
            mode: Int,
        ): SharedPreferences {
            val safeName = name ?: error("SharedPreferences name required")
            return preferencesByName.getOrPut(safeName) { FakeSharedPreferences() }
        }
    }

    private class RecordingMusicSourceRepository(
        override val source: TrackSource,
        private val bestMatch: Track? = null,
        private val searchResults: List<Track> = emptyList(),
        private val unplayableTrackIds: Set<String> = emptySet(),
    ) : MusicSourceRepository {
        val resolveCalls = mutableListOf<List<String>>()

        override fun searchTracks(
            keyword: String,
            limit: Int,
            offset: Int,
        ): List<Track> = searchResults.drop(offset).take(limit)

        override fun findBestMatchTrack(
            title: String,
            artist: String,
        ): Track? = bestMatch

        override fun fetchLyrics(track: Track): String? = null

        override fun resolvePlayableTracks(tracks: List<Track>): List<Track> {
            resolveCalls += tracks.map { it.id }
            return tracks.map { track ->
                if (track.id in unplayableTrackIds) {
                    track.copy(audioUrl = "")
                } else {
                    track.copy(audioUrl = "https://audio.example/${track.sourceTrackId()}.mp3")
                }
            }
        }
    }

    private class FakeSharedPreferences(
        private val values: MutableMap<String, Any?> = mutableMapOf(),
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? {
            return (values[key] as? String) ?: defValue
        }

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            val value = values[key] as? Set<*>
            @Suppress("UNCHECKED_CAST")
            return (value?.filterIsInstance<String>()?.toMutableSet()) ?: defValues
        }

        override fun getInt(key: String?, defValue: Int): Int = (values[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long = (values[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = (values[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (values[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = values.containsKey(key)

        override fun edit(): SharedPreferences.Editor = FakeEditor(values)

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class FakeEditor(
        private val backing: MutableMap<String, Any?>,
    ) : SharedPreferences.Editor {
        private val staged = mutableMapOf<String, Any?>()
        private var shouldClear = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = values?.toSet()
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = REMOVED
        }

        override fun clear(): SharedPreferences.Editor = apply {
            shouldClear = true
            staged.clear()
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (shouldClear) backing.clear()
            staged.forEach { (key, value) ->
                if (value === REMOVED) {
                    backing.remove(key)
                } else {
                    backing[key] = value
                }
            }
            staged.clear()
            shouldClear = false
        }

        private companion object {
            val REMOVED = Any()
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "two_cents_player"
    }
}
