package com.twocents.player.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.twocents.player.data.AiRecommendationRepository
import com.twocents.player.data.AiRecommendedTrack
import com.twocents.player.data.AiServiceConfig
import com.twocents.player.data.AiSettingsStore
import com.twocents.player.data.AndroidRadioDiagnosticLogger
import com.twocents.player.data.FavoritesStore
import com.twocents.player.data.MusicLibraryRepository
import com.twocents.player.data.MusicChart
import com.twocents.player.data.MusicArtist
import com.twocents.player.data.MusicChartCategory
import com.twocents.player.data.MusicChartsRepository
import com.twocents.player.data.NeteaseHotSongsRepository
import com.twocents.player.data.NeteaseSearchRepository
import com.twocents.player.data.NeteaseSimiRepository
import com.twocents.player.data.RadioSessionStore
import com.twocents.player.data.PlaybackState
import com.twocents.player.data.AudioQualityInfo
import com.twocents.player.data.RadioFeedbackEvent
import com.twocents.player.data.RadioFeedbackType
import com.twocents.player.data.RadioExposureEvent
import com.twocents.player.data.RadioHistoryStore
import com.twocents.player.data.RadioListeningContextBuilder
import com.twocents.player.data.RadioSteer
import com.twocents.player.data.RadioRecommendationRequest
import com.twocents.player.data.RadioReplenishmentEngine
import com.twocents.player.data.RadioSessionState
import com.twocents.player.data.RadioWaveTargets
import com.twocents.player.data.Track
import com.twocents.player.data.classifyCompletion
import com.twocents.player.data.classifySkip
import com.twocents.player.data.isSuspiciousPlaybackDuration
import com.twocents.player.data.optimizedArtworkUrl
import com.twocents.player.data.radioStableTrackKey
import com.twocents.player.data.withCanonicalIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random

class PlayerViewModel(
    application: Application,
) : AndroidViewModel(application) {

    private companion object {
        const val AI_PREFETCH_THRESHOLD = 3
        const val RADIO_REPLAY_SEEK_THRESHOLD_MS = 5_000L
        const val RADIO_LOADING_LABEL = "正在准备电台中"
        const val RADIO_ENDED_LABEL = "探索电台已结束"
        const val RADIO_DEGRADED_LABEL = "暂时没有更多歌曲"
        const val RADIO_START_MIN_APPEND = 1
        const val RADIO_START_RAW_CANDIDATE_LIMIT = 4
        const val RADIO_AUTO_RETRY_DELAY_MS = 15_000L
        const val RADIO_DRAINED_RETRY_DELAY_MS = 2_000L
        const val PLAYBACK_ERROR_RETRY_DELAY_MS = 800L
        const val RADIO_PLAYABLE_PROBE_COUNT = 3
        const val SEARCH_PAGE_SIZE = 20
        const val MAX_PLAYBACK_RECOVERY_ATTEMPTS = 1
        const val MAX_LYRICS_CACHE_ENTRIES = 20
        val RADIO_START_WAVE_TARGETS = RadioWaveTargets(
            safeCount = 1,
            adjacentCount = 1,
            surpriseCount = 0,
        )
        val LYRIC_TIMESTAMP_REGEX = Regex("""\[(\d{2}):(\d{2})(?:\.(\d{1,3}))?]""")
        val LYRIC_CREDIT_ROLES = setOf(
            "作词",
            "作曲",
            "编曲",
            "制作人",
            "和声编写",
            "和声",
            "吉他",
            "贝斯",
            "鼓",
            "录音工程",
            "录音助理",
            "混音",
            "母带",
            "配唱制作人",
            "人声编辑",
            "监制",
        )
    }

    private data class LyricsContent(
        val credits: List<LyricCredit>,
        val lines: List<LyricLine>,
    )

    private enum class PlaybackSource {
        REGULAR,
        AI,
    }

    private val radioDiagnosticLogger = AndroidRadioDiagnosticLogger(application)
    private val neteaseSimiRepository = NeteaseSimiRepository(logger = radioDiagnosticLogger)
    private val neteaseSearchRepository = NeteaseSearchRepository(logger = radioDiagnosticLogger)
    private val aiSettingsStore = AiSettingsStore(application)
    private val musicLibraryRepository = MusicLibraryRepository(
        neteaseRepository = neteaseSearchRepository,
        logger = radioDiagnosticLogger,
    )
    private val musicChartsRepository = MusicChartsRepository()
    private val hotSongsRepository = NeteaseHotSongsRepository(chartsRepository = musicChartsRepository)
    private val radioPromptLog by lazy {
        com.twocents.player.data.RadioPromptLog(java.io.File(application.filesDir, "radio_prompts"))
    }
    private val aiRecommendationRepository = AiRecommendationRepository(
        enableAdjacentDiscovery = true,
        requestAudit = { entry ->
            radioPromptLog.append(entry)
        },
        hotSongsProvider = { limit -> hotSongsRepository.fetchHotTracks(limit) },
        artistTracksProvider = { name ->
            musicChartsRepository.searchArtists(name).firstOrNull { it.name.equals(name, true) }
                ?.let { musicChartsRepository.fetchArtistTracks(it.id) }.orEmpty()
        },
    )
    private val favoritesStore = FavoritesStore(application)
    private val radioSessionStore = RadioSessionStore(application)
    private val radioHistoryStore = RadioHistoryStore.fromContext(application)
    private val radioEngine = RadioReplenishmentEngine(
        retriever = com.twocents.player.data.RadioCandidateRetriever(
            searchTool = com.twocents.player.data.AiSearchTool { query, limit ->
                musicLibraryRepository.searchTracks(keyword = query, limitPerSource = limit)
            },
            similarSource = neteaseSimiRepository,
            artistTracksProvider = { name ->
                musicChartsRepository.searchArtists(name).firstOrNull { it.name.equals(name, true) }
                    ?.let { musicChartsRepository.fetchArtistTracks(it.id) }.orEmpty()
            },
            hotSongsProvider = { limit -> hotSongsRepository.fetchHotTracks(limit) },
            logger = radioDiagnosticLogger,
        ),
        trackLookup = musicLibraryRepository,
        dj = aiRecommendationRepository,
        logger = radioDiagnosticLogger,
    )
    private val shuffleRandom = Random(System.currentTimeMillis())
    private val radioHistoryWriteMutex = Mutex()
    private val lyricsCache = object : LinkedHashMap<String, LyricsContent>(MAX_LYRICS_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, LyricsContent>?,
        ): Boolean = size > MAX_LYRICS_CACHE_ENTRIES
    }

    private var latestSearchRequestId = 0L
    private var latestChartsRequestId = 0L
    private var latestChartTracksRequestId = 0L
    private var queuePrefetchJob: Job? = null
    private var playbackResolveJob: Job? = null
    private var playbackErrorRetryJob: Job? = null
    private var radioRefillRetryJob: Job? = null
    private val playerCommandQueue = ArrayDeque<PlayerCommand>()
    private var awaitingPlayerTrackId: String? = null
    private var isResolvingTrack = false
    private var latestPlaybackRequestId = 0L
    private var latestPlayerCommandId = 0L
    private var latestLyricsRequestId = 0L
    private var latestTrackMetadataRequestId = 0L
    private var latestAiSessionId = 0L
    private var latestFeedbackNoticeId = 0L

    private var activePlaybackSource = PlaybackSource.REGULAR
    private var radioSession: RadioSessionState? = null
    private var lastPlaybackExposureTrackId: String? = null
    private var lastTasteFeedbackTrackId: String? = null
    private var suppressedTasteCompletionTrackId: String? = null
    private var playRadioAfterCurrentRefresh = false
    private var latestCompletedRadioTrackId: String? = null
    private var suppressedRadioCompletionTrackId: String? = null
    private var pendingRadioReplan = false
    private var pendingAdvanceAfterRefill = false
    private var lastPlayerEnded = false
    private var hasRetriedDrainedRefill = false
    private var playbackRecoveryTrackId: String? = null
    private var playbackRecoveryAttemptCount = 0
    private var lastDiagnosedPlaybackTrackId: String? = null
    private var lastDiagnosedDurationKey: String? = null

    private val initialAiSettings = aiSettingsStore.loadSettings()
    private val initialFavorites = favoritesStore.loadFavorites().map { track ->
        track.withCanonicalIdentity().copy(isFavorite = true)
    }

    var playbackState by mutableStateOf(
        PlaybackState(),
    )
        private set

    var searchState by mutableStateOf(SearchUiState())
        private set

    var isSearchPageVisible by mutableStateOf(false)
        private set

    var chartsState by mutableStateOf(ChartsUiState())
        private set

    var favoritesState by mutableStateOf(FavoritesUiState(tracks = initialFavorites))
        private set

    var lyricsState by mutableStateOf(LyricsUiState())
        private set

    var aiSettingsState by mutableStateOf(
        AiSettingsUiState(
            endpoint = initialAiSettings.endpoint,
            model = initialAiSettings.model,
            accessKey = initialAiSettings.accessKey,
            lastFmApiKey = initialAiSettings.lastFmApiKey,
        ),
    )
        private set

    var aiRecommendationState by mutableStateOf(
        AiRecommendationUiState(steerLabel = radioHistoryStore.loadSteer()?.label),
    )
        private set

    var pendingPlayerCommand by mutableStateOf<PlayerCommand?>(null)
        private set

    init {
        if (initialFavorites.isNotEmpty()) {
            val recentTrackIds = radioHistoryStore.loadSnapshot().recentTrackIds.toSet()
            val cached = radioSessionStore.loadRecommendations()
                .filterNot { it.track.id in recentTrackIds }
            val wasRadioActive = radioSessionStore.isRadioActive()
            if (wasRadioActive && cached.isNotEmpty()) {
                restoreCachedAiRecommendations(cached)
            } else if (wasRadioActive) {
                activePlaybackSource = PlaybackSource.AI
                aiRecommendationState = aiRecommendationState.copy(isActive = true)
                refreshAiRecommendations(playAfterRefresh = true)
            }
        }
    }

    fun togglePlayPause() {
        val currentTrack = playbackState.currentTrack ?: return
        if (playbackState.isPreparing) return

        if (currentTrack.audioUrl.isBlank()) {
            prepareTrackForPlayback(
                queue = playbackState.playlist.ifEmpty { listOf(currentTrack) },
                index = playbackState.currentIndex.coerceAtLeast(0),
                playWhenReady = true,
                startPositionMs = playbackState.currentPositionMs,
                source = activePlaybackSource,
            )
            return
        }

        val shouldPlay = !playbackState.playWhenReady
        if (!shouldPlay) {
            pendingAdvanceAfterRefill = false
            hasRetriedDrainedRefill = false
            radioRefillRetryJob?.cancel()
            playbackErrorRetryJob?.cancel()
            if (radioSession?.isLoadingMore != true && aiRecommendationState.isLoadingMore) {
                aiRecommendationState = aiRecommendationState.copy(isLoadingMore = false)
            }
        }
        playbackState = playbackState.copy(
            isPlaying = shouldPlay,
            playWhenReady = shouldPlay,
            statusMessage = null,
        )
        emitPlayerCommand(PlayerCommand.SetPlayWhenReady(nextPlayerCommandId(), shouldPlay))
    }

    fun skipNext() {
        val playlist = playbackState.playlist
        if (playlist.isEmpty()) return
        recordCurrentAiTrackSkipped()
        if (activePlaybackSource == PlaybackSource.AI && playbackState.currentIndex >= playlist.lastIndex) {
            maybeAutoQueueMoreAiRecommendations(
                force = true,
                advanceToFirstNewTrack = true,
            )
            return
        }
        val nextIndex = if (activePlaybackSource == PlaybackSource.AI) {
            (playbackState.currentIndex + 1).coerceAtMost(playlist.lastIndex)
        } else {
            (playbackState.currentIndex + 1) % playlist.size
        }
        val session = radioSession
        if (
            activePlaybackSource == PlaybackSource.AI && session != null &&
            session.consecutiveEarlySkips >= 2 && session.consecutiveEarlySkips % 2 == 0
        ) {
            // 连续早跳：当前方向不对。只保留马上要播的一首，其余推荐作废并立刻换方向。
            val retained = playlist.take(nextIndex + 1)
            replanRadioQueue(retained = retained, statusLabel = "收到，换个方向…", publish = false)
            prepareTrackForPlayback(
                queue = retained,
                index = nextIndex,
                playWhenReady = true,
                source = activePlaybackSource,
            )
            return
        }
        prepareTrackForPlayback(
            queue = playlist,
            index = nextIndex,
            playWhenReady = true,
            source = activePlaybackSource,
        )
    }

    fun skipPrevious() {
        val playlist = playbackState.playlist
        if (playlist.isEmpty()) return
        val prevIndex = if (activePlaybackSource == PlaybackSource.AI) {
            (playbackState.currentIndex - 1).coerceAtLeast(0)
        } else if (playbackState.currentIndex > 0) {
            playbackState.currentIndex - 1
        } else {
            playlist.lastIndex
        }
        recordExplicitReplay(playlist[prevIndex])
        prepareTrackForPlayback(
            queue = playlist,
            index = prevIndex,
            playWhenReady = true,
            source = activePlaybackSource,
        )
    }

    fun toggleFavorite() {
        playbackState.currentTrack?.let(::toggleFavorite)
    }

    fun toggleFavorite(track: Track) {
        val normalizedTrack = normalizeTrack(track)
        val wasFavorite = normalizedTrack.isFavorite
        val existingFavorites = favoritesState.tracks.filterNot { it.id == normalizedTrack.id }
        val updatedFavorites = if (normalizedTrack.isFavorite) {
            existingFavorites
        } else {
            listOf(normalizedTrack.copy(isFavorite = true, audioUrl = "")) + existingFavorites
        }

        favoritesStore.saveFavorites(updatedFavorites)
        favoritesState = favoritesState.copy(tracks = updatedFavorites)
        syncFavoriteFlags()
        if (!wasFavorite) {
            recordAiTrackFavorited(normalizedTrack)
        }

        if (updatedFavorites.isEmpty()) {
            clearAiRecommendations(errorMessage = "先收藏几首歌，再生成 AI 推荐。")
        }
    }

    fun seekTo(positionMs: Long) {
        if (playbackState.currentTrack == null) return
        maybeRecordAiReplay(positionMs)
        playbackState = playbackState.copy(currentPositionMs = positionMs)
        emitPlayerCommand(
            PlayerCommand.SeekTo(
                id = nextPlayerCommandId(),
                positionMs = positionMs,
            ),
        )
    }

    fun openSearch() {
        favoritesState = favoritesState.copy(isVisible = false)
        lyricsState = lyricsState.copy(isVisible = false)
        aiSettingsState = aiSettingsState.copy(isVisible = false)
        chartsState = chartsState.copy(isVisible = false)
        isSearchPageVisible = true
    }

    fun closeSearch() {
        isSearchPageVisible = false
    }

    fun openFavorites() {
        lyricsState = lyricsState.copy(isVisible = false)
        aiSettingsState = aiSettingsState.copy(isVisible = false)
        chartsState = chartsState.copy(isVisible = false)
        favoritesState = favoritesState.copy(isVisible = true)
        isSearchPageVisible = false
    }

    fun closeFavorites() {
        favoritesState = favoritesState.copy(isVisible = false)
    }

    fun openLyricsScreen() {
        aiSettingsState = aiSettingsState.copy(isVisible = false)
        lyricsState = lyricsState.copy(isVisible = true)
        loadLyricsForCurrentTrack()
    }

    fun closeLyricsScreen() {
        lyricsState = lyricsState.copy(isVisible = false)
    }

    fun openAiSettings() {
        favoritesState = favoritesState.copy(isVisible = false)
        lyricsState = lyricsState.copy(isVisible = false)
        chartsState = chartsState.copy(isVisible = false)
        loadStoredAiSettings(isVisible = true)
        isSearchPageVisible = false
    }

    fun closeAiSettings() {
        loadStoredAiSettings()
    }

    fun openCharts() {
        favoritesState = favoritesState.copy(isVisible = false)
        lyricsState = lyricsState.copy(isVisible = false)
        aiSettingsState = aiSettingsState.copy(isVisible = false)
        isSearchPageVisible = false
        latestChartTracksRequestId += 1L
        chartsState = chartsState.copy(
            isVisible = true,
            selectedChart = null,
            selectedArtist = null,
            isLoadingTracks = false,
            tracks = emptyList(),
            tracksErrorMessage = null,
        )
        refreshCharts()
    }

    fun navigateBackFromCharts() {
        if (chartsState.selectedChart != null || chartsState.selectedArtist != null) {
            latestChartTracksRequestId += 1L
            chartsState = chartsState.copy(
                selectedChart = null,
                selectedArtist = null,
                isLoadingTracks = false,
                tracks = emptyList(),
                tracksErrorMessage = null,
            )
        } else {
            closeCharts()
        }
    }

    fun closeCharts() {
        latestChartTracksRequestId += 1L
        chartsState = chartsState.copy(
            isVisible = false,
            selectedChart = null,
            selectedArtist = null,
            isLoadingTracks = false,
            tracks = emptyList(),
            tracksErrorMessage = null,
        )
    }

    fun selectChartCategory(category: MusicChartCategory) {
        chartsState = chartsState.copy(selectedCategory = category)
    }

    fun selectDiscoverArtists(showArtists: Boolean) {
        chartsState = chartsState.copy(showArtists = showArtists)
        if (showArtists) refreshArtists() else refreshCharts()
    }

    private fun refreshArtists() {
        if (chartsState.isLoadingArtists) return
        chartsState = chartsState.copy(isLoadingArtists = true, artistsError = null)
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { musicChartsRepository.fetchPopularArtists() } }
                .onSuccess { chartsState = chartsState.copy(artists = it, isLoadingArtists = false) }
                .onFailure { chartsState = chartsState.copy(artistsError = it.message ?: "歌手列表加载失败", isLoadingArtists = false) }
        }
    }

    fun selectMusicArtist(artist: MusicArtist) {
        val requestId = ++latestChartTracksRequestId
        chartsState = chartsState.copy(selectedArtist = artist, selectedChart = null, tracks = emptyList(),
            isLoadingTracks = true, tracksErrorMessage = null)
        loadArtistTracks(artist, requestId)
    }

    fun openArtistByName(name: String) {
        val requestId = ++latestChartTracksRequestId
        chartsState = chartsState.copy(selectedArtist = MusicArtist(0, name, "", 0),
            selectedChart = null, tracks = emptyList(), isLoadingTracks = true, tracksErrorMessage = null)
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { musicChartsRepository.searchArtists(name) } }
                .onSuccess { artists ->
                    if (requestId != latestChartTracksRequestId) return@onSuccess
                    val artist = artists.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    if (artist != null) selectMusicArtist(artist)
                    else chartsState = chartsState.copy(isLoadingTracks = false, tracksErrorMessage = "未找到这位歌手")
                }.onFailure {
                    if (requestId == latestChartTracksRequestId) chartsState = chartsState.copy(
                        isLoadingTracks = false, tracksErrorMessage = "歌手信息加载失败，请稍后重试")
                }
        }
    }

    private fun loadArtistTracks(artist: MusicArtist, requestId: Long) {
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { musicChartsRepository.fetchArtistTracks(artist.id) } }
                .onSuccess { tracks ->
                    if (requestId != latestChartTracksRequestId || chartsState.selectedArtist?.id != artist.id) return@onSuccess
                    chartsState = chartsState.copy(tracks = tracks.map(::normalizeTrack), isLoadingTracks = false,
                        tracksErrorMessage = if (tracks.isEmpty()) "这位歌手暂时没有可展示的热门歌曲。" else null)
                }.onFailure {
                    if (requestId != latestChartTracksRequestId || chartsState.selectedArtist?.id != artist.id) return@onFailure
                    chartsState = chartsState.copy(isLoadingTracks = false, tracksErrorMessage = it.message ?: "歌手歌曲加载失败")
                }
        }
    }

    fun refreshCharts() {
        if (chartsState.showArtists) { refreshArtists(); return }
        if (chartsState.isLoading || chartsState.isRefreshing) return

        val hasCachedCharts = chartsState.charts.isNotEmpty()
        val requestId = ++latestChartsRequestId
        chartsState = chartsState.copy(
            isLoading = !hasCachedCharts,
            isRefreshing = hasCachedCharts,
            errorMessage = null,
        )

        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    musicChartsRepository.fetchCharts()
                }
            }.onSuccess { charts ->
                if (requestId != latestChartsRequestId) return@onSuccess
                chartsState = chartsState.copy(
                    isLoading = false,
                    isRefreshing = false,
                    charts = charts,
                    errorMessage = if (charts.isEmpty()) "线上暂时没有返回可用榜单。" else null,
                    lastSyncedAtMillis = System.currentTimeMillis(),
                )
            }.onFailure { error ->
                if (requestId != latestChartsRequestId) return@onFailure
                chartsState = chartsState.copy(
                    isLoading = false,
                    isRefreshing = false,
                    errorMessage = error.message ?: "在线榜单加载失败，请稍后重试。",
                )
            }
        }
    }

    fun selectMusicChart(chart: MusicChart) {
        val requestId = ++latestChartTracksRequestId
        chartsState = chartsState.copy(
            selectedChart = chart,
            selectedArtist = null,
            isLoadingTracks = true,
            tracks = emptyList(),
            tracksErrorMessage = null,
        )
        loadChartTracks(chart = chart, requestId = requestId)
    }

    fun retrySelectedChart() {
        chartsState.selectedArtist?.let { artist ->
            if (artist.id == 0L) {
                if (!chartsState.isLoadingTracks) openArtistByName(artist.name)
                return
            }
            if (!chartsState.isLoadingTracks) {
                chartsState = chartsState.copy(isLoadingTracks = true, tracksErrorMessage = null)
                loadArtistTracks(artist, ++latestChartTracksRequestId)
            }
            return
        }
        val chart = chartsState.selectedChart ?: return
        if (chartsState.isLoadingTracks) return
        val requestId = ++latestChartTracksRequestId
        chartsState = chartsState.copy(
            isLoadingTracks = true,
            tracksErrorMessage = null,
        )
        loadChartTracks(chart = chart, requestId = requestId)
    }

    fun playSelectedChart() {
        val queue = chartsState.tracks.map(::normalizeTrack)
        if (queue.isEmpty()) return
        closeCharts()
        prepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = true,
            source = PlaybackSource.REGULAR,
        )
    }

    fun selectChartTrack(track: Track) {
        val queue = chartsState.tracks.map(::normalizeTrack)
        if (queue.isEmpty()) return
        val selectedIndex = queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        closeCharts()
        prepareTrackForPlayback(
            queue = queue,
            index = selectedIndex,
            playWhenReady = true,
            source = PlaybackSource.REGULAR,
        )
    }

    private fun loadChartTracks(
        chart: MusicChart,
        requestId: Long,
    ) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    musicChartsRepository.fetchChartTracks(chart.id)
                }
            }.onSuccess { tracks ->
                if (requestId != latestChartTracksRequestId) return@onSuccess
                if (chartsState.selectedChart?.id != chart.id) return@onSuccess
                chartsState = chartsState.copy(
                    isLoadingTracks = false,
                    tracks = tracks.map(::normalizeTrack),
                    tracksErrorMessage = if (tracks.isEmpty()) "这个榜单暂时没有可播放的歌曲。" else null,
                )
            }.onFailure { error ->
                if (requestId != latestChartTracksRequestId) return@onFailure
                if (chartsState.selectedChart?.id != chart.id) return@onFailure
                chartsState = chartsState.copy(
                    isLoadingTracks = false,
                    tracks = emptyList(),
                    tracksErrorMessage = error.message ?: "榜单歌曲加载失败，请稍后重试。",
                )
            }
        }
    }

    fun updateAiEndpoint(endpoint: String) {
        aiSettingsState = aiSettingsState.copy(endpoint = endpoint)
    }

    fun updateAiModel(model: String) {
        aiSettingsState = aiSettingsState.copy(model = model)
    }

    fun updateAiAccessKey(accessKey: String) {
        aiSettingsState = aiSettingsState.copy(accessKey = accessKey)
    }

    fun updateLastFmApiKey(apiKey: String) {
        aiSettingsState = aiSettingsState.copy(lastFmApiKey = apiKey)
    }

    fun saveAiSettings() {
        val config = buildAiServiceConfig()
        aiSettingsStore.saveSettings(config)
        aiSettingsState = AiSettingsUiState(
            endpoint = config.endpoint,
            model = config.model,
            accessKey = config.accessKey,
            lastFmApiKey = config.lastFmApiKey,
        )

        refreshAiRecommendations()
    }

    fun toggleHeartMode() {
        if (aiRecommendationState.isLoading && radioSessionStore.isRadioActive()) {
            radioSessionStore.setRadioActive(false)
            clearRadioPlaybackState()
            return
        }
        if (activePlaybackSource == PlaybackSource.AI) {
            radioSessionStore.setRadioActive(false)
            unwindRadioPlaybackToRegularQueue(
                track = playbackState.currentTrack,
                playWhenReady = playbackState.playWhenReady,
                startPositionMs = playbackState.currentPositionMs,
            )
        } else {
            radioSessionStore.setRadioActive(true)
            playAiRecommendations()
        }
    }

    fun playAiRecommendations() {
        if (aiRecommendationState.isLoading) {
            playRadioAfterCurrentRefresh = true
            return
        }
        refreshAiRecommendations(playAfterRefresh = true)
    }

    /**
     * 设置收听诉求：预设标签（放松、粤语…）、自定义一句话，或 null 回到「懂我」。
     * 电台进行中时保留当前歌曲，立即按新诉求重排后续队列；未开启时直接开播。
     */
    fun setRadioSteer(label: String?, customText: String? = null) {
        val now = System.currentTimeMillis()
        val steer = when {
            !customText.isNullOrBlank() -> RadioSteer.custom(customText, now)
            label.isNullOrBlank() -> null
            else -> RadioSteer.preset(label, now) ?: RadioSteer.custom(label, now)
        }
        if (steer?.label == aiRecommendationState.steerLabel && activePlaybackSource == PlaybackSource.AI) return
        radioHistoryStore.saveSteer(steer)
        aiRecommendationState = aiRecommendationState.copy(steerLabel = steer?.label)
        radioDiagnosticLogger.debug("Radio steer: ${steer?.label ?: "auto"}")
        if (favoritesState.tracks.isEmpty()) return
        if (activePlaybackSource == PlaybackSource.AI && radioSession != null) {
            val playlist = playbackState.playlist
            replanRadioQueue(
                retained = playlist.take((playbackState.currentIndex.coerceAtLeast(0) + 1).coerceAtMost(playlist.size)),
                statusLabel = steer?.let { "按「${it.label}」重新挑选…" } ?: "回到懂你模式…",
                publish = true,
            )
        } else if (!aiRecommendationState.isLoading) {
            radioSessionStore.setRadioActive(true)
            playAiRecommendations()
        }
    }

    /**
     * 换方向：只保留 [retained]（当前歌曲及即将播放的一首），丢掉其余未播推荐并立即补一批新的。
     * 用于连续早跳和用户改变诉求。
     */
    private fun replanRadioQueue(retained: List<Track>, statusLabel: String, publish: Boolean) {
        val session = radioSession ?: return
        queuePrefetchJob?.cancel()
        radioRefillRetryJob?.cancel()
        pendingAdvanceAfterRefill = false
        hasRetriedDrainedRefill = false
        val retainedIds = retained.mapTo(hashSetOf()) { it.id }
        val droppedIds = session.queuedRecommendations.map { it.track.id }.filter { it !in retainedIds }
        val dropped = droppedIds.size
        val updatedSession = session.copy(
            queuedRecommendations = session.queuedRecommendations.filter { it.track.id in retainedIds },
            discardedTrackIds = session.discardedTrackIds + droppedIds,
            lastAutoAppendRemainingCount = -1,
            nextAutoRetryAtMs = 0L,
            statusLabel = statusLabel,
        )
        radioSession = updatedSession
        persistRadioRecommendations(updatedSession.queuedRecommendations)
        aiRecommendationState = aiRecommendationState.copy(
            tracks = updatedSession.queuedRecommendations,
            statusLabel = statusLabel,
        )
        radioDiagnosticLogger.debug("Radio replan: drop $dropped upcoming, keep ${retained.size}, reason=$statusLabel")
        if (publish && retained.size < playbackState.playlist.size) {
            publishResolvedQueue(retained, latestPlaybackRequestId, PlaybackSource.AI)
        }
        if (session.isLoadingMore) {
            pendingRadioReplan = true
        } else {
            queueMoreAiRecommendations(force = true)
        }
    }

    fun dislikeCurrentRadioTrack() {
        if (activePlaybackSource != PlaybackSource.AI) return
        val currentTrack = playbackState.currentTrack ?: return
        val session = radioSession ?: return
        if (currentTrack.id.isBlank() || currentTrack.id in session.skippedTrackIds) return

        recordCurrentAiTrackDisliked()
        aiRecommendationState = aiRecommendationState.copy(
            feedbackNotice = AiFeedbackNotice(
                id = ++latestFeedbackNoticeId,
                trackId = currentTrack.id,
                message = "已减少类似歌曲推荐",
            ),
        )
        skipNext()
    }

    fun undoLastRadioDislike(trackId: String) {
        val notice = aiRecommendationState.feedbackNotice ?: return
        if (trackId.isBlank() || notice.trackId != trackId) return

        val session = radioSession
        if (radioHistoryStore.removeLatestNegativeEvent(trackId) && session != null) {
            val updatedSession = session.copy(
                skippedTrackIds = session.skippedTrackIds - trackId,
            )
            radioSession = updatedSession
            persistRadioRecommendations(updatedSession.queuedRecommendations)
            aiRecommendationState = aiRecommendationState.copy(
                skippedCount = updatedSession.skippedTrackIds.size,
                feedbackNotice = null,
            )
        } else {
            clearRadioFeedbackNotice()
        }
    }

    fun clearRadioFeedbackNotice() {
        aiRecommendationState = aiRecommendationState.copy(feedbackNotice = null)
    }

    fun refreshAiRecommendations(playAfterRefresh: Boolean = false) {
        if (activePlaybackSource == PlaybackSource.AI && radioSession != null) {
            queueMoreAiRecommendations(force = true)
            return
        }

        if (aiRecommendationState.isLoading) return

        val config = buildAiServiceConfig()
        val favorites = favoritesState.tracks.map(::normalizeTrack)
        if (favorites.isEmpty()) {
            if (playAfterRefresh) {
                radioSessionStore.setRadioActive(false)
            }
            aiRecommendationState = aiRecommendationState.copy(
                isLoading = false,
                errorMessage = "先收藏几首喜欢的歌，再开始探索电台。",
                statusLabel = "需要收藏作为推荐种子",
                isDegraded = true,
            )
            return
        }

        val recentSeedIds = radioHistoryStore.loadRecentSeedIds()
        val initialSession = RadioSessionState(
            sessionId = nextAiSessionId(),
            usedSeedIds = recentSeedIds.toSet(),
            recentSeedIds = recentSeedIds,
        )
        viewModelScope.launch {
            aiRecommendationState = aiRecommendationState.copy(
                isLoading = true,
                isLoadingMore = false,
                errorMessage = null,
                statusLabel = RADIO_LOADING_LABEL,
                isDegraded = false,
            )

            runCatching {
                withContext(Dispatchers.IO) {
                    radioEngine.replenish(
                        settings = config,
                        favorites = favorites,
                        history = radioHistoryStore.loadSnapshot(),
                        session = initialSession,
                        preferFastStart = playAfterRefresh,
                        minimumRequiredAppend = if (playAfterRefresh) {
                            RADIO_START_MIN_APPEND
                        } else {
                            RadioReplenishmentEngine.MIN_SAFE_APPEND
                        },
                        requestTransform = if (playAfterRefresh) {
                            { request: RadioRecommendationRequest ->
                                request.copy(
                                    waveTargets = RADIO_START_WAVE_TARGETS,
                                    rawCandidateLimit = RADIO_START_RAW_CANDIDATE_LIMIT,
                                )
                            }
                        } else {
                            { request: RadioRecommendationRequest -> request }
                        },
                    )
                }
            }.onSuccess { result ->
                if (initialSession.sessionId != latestAiSessionId) return@onSuccess
                val shouldStartPlayback = playAfterRefresh || playRadioAfterCurrentRefresh
                playRadioAfterCurrentRefresh = false
                if (shouldStartPlayback && !radioSessionStore.isRadioActive()) return@onSuccess
                val normalizedTracks = result.updatedSession.queuedRecommendations.map { recommendation ->
                    recommendation.copy(track = normalizeTrack(recommendation.track))
                }
                val normalizedSession = result.updatedSession.copy(
                    queuedRecommendations = normalizedTracks,
                )
                radioHistoryStore.recordSeedExposure(result.exposedSeedIds)
                radioSession = normalizedSession
                latestCompletedRadioTrackId = null
                suppressedRadioCompletionTrackId = null
                persistRadioRecommendations(normalizedTracks)

                aiRecommendationState = aiRecommendationState.copy(
                    isLoading = false,
                    isLoadingMore = false,
                    tracks = normalizedTracks,
                    errorMessage = if (normalizedTracks.isEmpty()) {
                        "探索电台暂时没准备好。"
                    } else {
                        null
                    },
                    sourceFavoriteCount = favorites.size,
                    suggestionCount = result.suggestionCount,
                    skippedCount = normalizedSession.skippedTrackIds.size,
                    statusLabel = if (normalizedTracks.isEmpty()) {
                        RADIO_DEGRADED_LABEL
                    } else {
                        normalizedSession.statusLabel
                    },
                    isDegraded = normalizedTracks.isEmpty(),
                )

                if (shouldStartPlayback && normalizedTracks.isNotEmpty()) {
                    playResolvedAiRecommendations(normalizedTracks)
                } else if (shouldStartPlayback && normalizedTracks.isEmpty()) {
                    stopRadioPlayback(
                        statusLabel = RADIO_DEGRADED_LABEL,
                        isDegraded = true,
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (initialSession.sessionId != latestAiSessionId) return@onFailure
                playRadioAfterCurrentRefresh = false
                radioSession = null
                aiRecommendationState = aiRecommendationState.copy(
                    isLoading = false,
                    isLoadingMore = false,
                    statusLabel = null,
                    isDegraded = false,
                    errorMessage = error.message ?: "探索电台启动失败，请稍后重试。",
                )
            }
        }
    }

    fun updateSearchQuery(query: String) {
        val trimmedQuery = query.trim()
        val isEditingNewQuery = trimmedQuery != searchState.activeQuery
        if (isEditingNewQuery) {
            latestSearchRequestId += 1L
        }

        searchState = searchState.copy(
            query = query,
            isLoading = if (isEditingNewQuery) false else searchState.isLoading,
            isLoadingMore = false,
            errorMessage = null,
            loadMoreErrorMessage = null,
        )
    }

    fun searchTracks() {
        val query = searchState.query.trim()
        if (query.isBlank()) {
            latestSearchRequestId += 1
            searchState = searchState.copy(
                activeQuery = "",
                isLoading = false,
                isLoadingMore = false,
                hasSearched = false,
                errorMessage = null,
                loadMoreErrorMessage = null,
                canLoadMore = false,
                nextOffset = 0,
                nextNeteaseOffset = 0,
                nextKuwoOffset = 0,
                results = emptyList(),
                artists = emptyList(),
            )
            return
        }

        radioHistoryStore.recordSearch(query)
        viewModelScope.launch {
            val requestId = ++latestSearchRequestId
            searchState = searchState.copy(
                activeQuery = query,
                isLoading = true,
                isLoadingMore = false,
                hasSearched = true,
                errorMessage = null,
                loadMoreErrorMessage = null,
                canLoadMore = false,
                nextOffset = 0,
                nextNeteaseOffset = 0,
                nextKuwoOffset = 0,
                results = emptyList(),
                artists = emptyList(),
            )

            val artists = withContext(Dispatchers.IO) {
                runCatching {
                    musicChartsRepository.searchArtists(query)
                        .firstOrNull { it.name.trim() == query }
                        ?.let { listOf(it) }
                        .orEmpty()
                }.getOrDefault(emptyList())
            }
            if (requestId != latestSearchRequestId) return@launch
            searchState = searchState.copy(artists = artists)
            runCatching {
                withContext(Dispatchers.IO) {
                    musicLibraryRepository.searchTracks(
                        keyword = query,
                        limitPerSource = SEARCH_PAGE_SIZE,
                        neteaseOffset = 0,
                        kuwoOffset = 0,
                    )
                }
            }.onSuccess { searchPage ->
                if (requestId != latestSearchRequestId) return@onSuccess
                val normalizedResults = searchPage.tracks.map(::normalizeTrack)
                searchState = searchState.copy(
                    isLoading = false,
                    activeQuery = query,
                    results = normalizedResults,
                    errorMessage = null,
                    loadMoreErrorMessage = null,
                    canLoadMore = searchPage.canLoadMore,
                    nextOffset = normalizedResults.size,
                    nextNeteaseOffset = searchPage.nextNeteaseOffset,
                    nextKuwoOffset = searchPage.nextKuwoOffset,
                )
            }.onFailure {
                if (requestId != latestSearchRequestId) return@onFailure
                searchState = searchState.copy(
                    activeQuery = query,
                    isLoading = false,
                    isLoadingMore = false,
                    results = emptyList(),
                    artists = artists,
                    errorMessage = if (artists.isEmpty()) it.message ?: "搜索失败，请稍后重试" else null,
                    loadMoreErrorMessage = null,
                    canLoadMore = false,
                    nextOffset = 0,
                    nextNeteaseOffset = 0,
                    nextKuwoOffset = 0,
                )
            }
        }
    }

    fun loadMoreSearchTracks() {
        val activeQuery = searchState.activeQuery.trim()
        if (activeQuery.isBlank()) return
        if (searchState.query.trim() != activeQuery) return
        if (searchState.isLoading || searchState.isLoadingMore || !searchState.canLoadMore) return

        val neteaseOffset = searchState.nextNeteaseOffset
        val kuwoOffset = searchState.nextKuwoOffset

        viewModelScope.launch {
            val requestId = ++latestSearchRequestId
            searchState = searchState.copy(
                isLoadingMore = true,
                loadMoreErrorMessage = null,
            )

            runCatching {
                withContext(Dispatchers.IO) {
                    musicLibraryRepository.searchTracks(
                        keyword = activeQuery,
                        limitPerSource = SEARCH_PAGE_SIZE,
                        neteaseOffset = neteaseOffset,
                        kuwoOffset = kuwoOffset,
                    )
                }
            }.onSuccess { searchPage ->
                if (requestId != latestSearchRequestId) return@onSuccess
                val mergedResults = mergeSearchResults(
                    existing = searchState.results,
                    incoming = searchPage.tracks.map(::normalizeTrack),
                )
                searchState = searchState.copy(
                    isLoadingMore = false,
                    results = mergedResults,
                    loadMoreErrorMessage = null,
                    canLoadMore = searchPage.canLoadMore,
                    nextOffset = mergedResults.size,
                    nextNeteaseOffset = searchPage.nextNeteaseOffset,
                    nextKuwoOffset = searchPage.nextKuwoOffset,
                )
            }.onFailure {
                if (requestId != latestSearchRequestId) return@onFailure
                searchState = searchState.copy(
                    isLoadingMore = false,
                    loadMoreErrorMessage = it.message ?: "加载更多失败，请重试",
                )
            }
        }
    }

    fun selectPlaylistTrack(index: Int) {
        val playlist = playbackState.playlist
        if (index !in playlist.indices) return
        if (index != playbackState.currentIndex) {
            recordCurrentAiTrackSkipped()
        }
        recordExplicitReplay(playlist[index])
        prepareTrackForPlayback(
            queue = playlist,
            index = index,
            playWhenReady = true,
            source = activePlaybackSource,
        )
    }

    fun selectTrack(track: Track) {
        val queue = searchState.results.ifEmpty { listOf(track) }.map(::normalizeTrack)
        val selectedIndex = queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        recordExplicitReplay(track)
        closeSearch()
        prepareTrackForPlayback(
            queue = queue,
            index = selectedIndex,
            playWhenReady = true,
            source = PlaybackSource.REGULAR,
        )
    }

    fun selectFavoriteTrack(track: Track) {
        val queue = favoritesState.tracks.map(::normalizeTrack)
        val selectedIndex = queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        closeFavorites()
        prepareTrackForPlayback(
            queue = queue,
            index = selectedIndex,
            playWhenReady = true,
            source = PlaybackSource.REGULAR,
        )
    }

    fun playFavoriteTracks(shuffle: Boolean) {
        val favorites = favoritesState.tracks.map(::normalizeTrack)
        if (favorites.isEmpty()) return

        val queue = if (shuffle) {
            favorites.shuffled(shuffleRandom)
        } else {
            favorites
        }

        closeFavorites()
        prepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = true,
            source = PlaybackSource.REGULAR,
        )
    }

    private fun playResolvedAiRecommendations(recommendations: List<AiRecommendedTrack>) {
        val normalizedRecommendations = recommendations.map { recommendation ->
            recommendation.copy(track = normalizeTrack(recommendation.track))
        }
        val queue = normalizedRecommendations.map { it.track }
        if (queue.isEmpty()) return

        val session = (radioSession ?: RadioSessionState(sessionId = nextAiSessionId())).copy(
            queuedRecommendations = normalizedRecommendations,
            isLoadingMore = false,
            lastAutoAppendRemainingCount = -1,
        )
        radioSession = session
        latestCompletedRadioTrackId = null
        suppressedRadioCompletionTrackId = null
        activePlaybackSource = PlaybackSource.AI
        aiRecommendationState = aiRecommendationState.copy(
            tracks = normalizedRecommendations,
            isActive = true,
            isLoading = false,
            isLoadingMore = false,
            skippedCount = session.skippedTrackIds.size,
            statusLabel = session.statusLabel,
            isDegraded = false,
        )

        prepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = true,
            source = PlaybackSource.AI,
        )
    }

    fun onPlayerCommandHandled(commandId: Long) {
        if (playerCommandQueue.firstOrNull()?.id == commandId) {
            playerCommandQueue.removeFirst()
            syncPendingPlayerCommand()
        }
    }

    fun onAudioQualityChanged(trackId: String?, quality: AudioQualityInfo?) {
        if (isResolvingTrack || awaitingPlayerTrackId != null) return
        if (trackId == null || trackId != playbackState.currentTrack?.id) return
        if (quality != playbackState.audioQuality) {
            playbackState = playbackState.copy(audioQuality = quality)
        }
    }

    fun onPlayerIsPlayingChanged(isPlaying: Boolean) {
        if (playbackState.currentTrack == null) return
        if (playbackState.isPreparing) return
        playbackState = playbackState.copy(isPlaying = isPlaying)
    }

    private var evidenceTrackId: String? = null
    private var evidencePositionMs = 0L
    private var observedPlayedMs = 0L
    private var evidenceTickNs = 0L

    fun onPlayerProgress(positionMs: Long, durationMs: Long) {
        if (playbackState.isPreparing || awaitingPlayerTrackId != null || pendingPlayerCommand is PlayerCommand.LoadTrack) return
        val currentTrack = playbackState.currentTrack ?: return
        val tick = System.nanoTime()
        if (evidenceTrackId != currentTrack.id) {
            evidenceTrackId = currentTrack.id; observedPlayedMs = 0L; evidenceTickNs = tick
            evidencePositionMs = positionMs
        }
        val delta = positionMs - evidencePositionMs
        val elapsed = ((tick - evidenceTickNs) / 1_000_000).coerceAtLeast(0)
        if (playbackState.isPlaying && delta in 1..5_000 && elapsed <= 5_000) observedPlayedMs += minOf(delta, elapsed)
        evidencePositionMs = positionMs; evidenceTickNs = tick
        val normalizedDuration = durationMs.takeIf { it > 0 } ?: currentTrack.durationMs
        if (
            isSuspiciousPlaybackDuration(
                catalogDurationMs = currentTrack.durationMs,
                resolvedDurationMs = normalizedDuration,
            ) && handleSuspiciousShortRadioAudio(
                track = currentTrack,
                actualDurationMs = normalizedDuration,
                catalogDurationMs = currentTrack.durationMs,
            )
        ) {
            return
        }
        logActualPlaybackDuration(currentTrack, normalizedDuration)
        val updatedTrack = if (normalizedDuration != currentTrack.durationMs) {
            currentTrack.copy(durationMs = normalizedDuration)
        } else {
            currentTrack
        }

        val updatedPlaylist = playbackState.playlist.toMutableList().also { playlist ->
            val currentIndex = playbackState.currentIndex
            if (currentIndex in playlist.indices) {
                playlist[currentIndex] = updatedTrack
            }
        }

        playbackState = playbackState.copy(
            currentTrack = updatedTrack,
            playlist = updatedPlaylist,
            currentPositionMs = positionMs.coerceAtLeast(0L),
        )
        if (
            positionMs > 0L &&
            playbackState.isPlaying &&
            !playbackState.isPreparing &&
            pendingPlayerCommand !is PlayerCommand.LoadTrack
        ) {
            recordAiTrackExposure(updatedTrack)
        }

        if (positionMs >= 3_000L && playbackRecoveryTrackId == updatedTrack.id) {
            playbackRecoveryTrackId = null
            playbackRecoveryAttemptCount = 0
        }
    }

    fun onPlayerQueueChanged(
        queue: List<Track>,
        currentIndex: Int,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        playWhenReady: Boolean = isPlaying,
        isPreparing: Boolean = false,
        playbackEnded: Boolean = false,
    ) {
        val reportedId = queue.getOrNull(currentIndex)?.id
        if (isResolvingTrack || playbackErrorRetryJob?.isActive == true) return
        if (awaitingPlayerTrackId != null) {
            if (reportedId != awaitingPlayerTrackId) return
            awaitingPlayerTrackId = null
        }
        val previousTrack = playbackState.currentTrack
        val previousPositionMs = playbackState.currentPositionMs
        val previousDurationMs = previousTrack?.durationMs ?: 0L

        if (queue.isEmpty()) {
            val isRadioQueueBeingPrepared = activePlaybackSource == PlaybackSource.AI &&
                (
                    previousTrack == null ||
                        playbackState.isPreparing ||
                        aiRecommendationState.isLoading ||
                        radioSession?.isLoadingMore == true
                )
            if (isRadioQueueBeingPrepared) return

            lastPlayerEnded = playbackEnded
            if (previousTrack != null) {
                recordAiCompletionIfEligible(
                    track = previousTrack,
                    positionMs = previousPositionMs,
                    durationMs = previousDurationMs,
                )
            }
            playbackState = playbackState.copy(
                isPlaying = false,
                playWhenReady = false,
                isPreparing = false,
                currentPositionMs = positionMs.coerceAtLeast(0L),
            )
            if (activePlaybackSource == PlaybackSource.AI) {
                unwindRadioPlaybackToRegularQueue(
                    track = previousTrack,
                    playWhenReady = false,
                    startPositionMs = previousPositionMs,
                    statusLabel = radioQueueEndedLabel(),
                    isDegraded = aiRecommendationState.isDegraded,
                )
            }
            return
        }

        lastPlayerEnded = playbackEnded
        val normalizedQueue = queue.map(::normalizeTrack)
        val safeIndex = currentIndex.coerceIn(0, normalizedQueue.lastIndex)
        val currentTrack = normalizedQueue[safeIndex]
        val updatedTrack = currentTrack.copy(
            durationMs = durationMs.takeIf { it > 0 } ?: currentTrack.durationMs,
        )
        val updatedQueue = normalizedQueue.toMutableList().also { playlist ->
            playlist[safeIndex] = updatedTrack
        }
        if (previousTrack != null && previousTrack.id != updatedTrack.id) {
            radioDiagnosticLogger.debug(
                "Playback end: track=${previousTrack.id}, title=${previousTrack.title}, " +
                    "position=${previousPositionMs}ms, duration=${previousDurationMs}ms",
            )
            recordAiCompletionIfEligible(
                track = previousTrack,
                positionMs = previousPositionMs,
                durationMs = previousDurationMs,
            )
            lastTasteFeedbackTrackId = null
        }

        playbackState = playbackState.copy(
            currentTrack = updatedTrack,
            audioQuality = playbackState.audioQuality.takeIf { previousTrack?.id == updatedTrack.id },
            playlist = updatedQueue,
            currentIndex = safeIndex,
            currentPositionMs = positionMs.coerceAtLeast(0L),
            isPlaying = isPlaying,
            playWhenReady = playWhenReady,
            isPreparing = isPreparing,
            statusMessage = null,
        )

        if (
            isSuspiciousPlaybackDuration(
                catalogDurationMs = currentTrack.durationMs,
                resolvedDurationMs = durationMs,
            ) && handleSuspiciousShortRadioAudio(
                track = updatedTrack,
                actualDurationMs = durationMs,
                catalogDurationMs = currentTrack.durationMs,
                queue = updatedQueue,
            )
        ) {
            return
        }
        logActualPlaybackDuration(updatedTrack, durationMs)

        if (lyricsState.isVisible && lyricsState.trackId != updatedTrack.id) {
            loadLyricsForTrack(updatedTrack)
        }

        if (
            activePlaybackSource == PlaybackSource.AI &&
            playbackEnded &&
            safeIndex == updatedQueue.lastIndex &&
            playWhenReady &&
            radioSession != null
        ) {
            pendingAdvanceAfterRefill = true
            queueMoreAiRecommendations(force = true, advanceToFirstNewTrack = true)
        } else {
            maybeAutoQueueMoreAiRecommendations()
        }
        maybeEndAiPlaybackIfQueueDrained(
            currentTrack = updatedTrack,
            currentIndex = safeIndex,
            queue = updatedQueue,
            isPlaying = isPlaying,
            playbackEnded = playbackEnded,
        )
    }

    fun onPlayerError(message: String?, reportedTrackId: String? = null) {
        val failedTrack = playbackState.currentTrack ?: return
        if (reportedTrackId != null && reportedTrackId != failedTrack.id) return
        if (isResolvingTrack) return
        playbackErrorRetryJob?.cancel()
        val currentIndex = playbackState.currentIndex
        val resumePosition = playbackState.currentPositionMs
        val shouldResume = playbackState.playWhenReady || playbackState.isPlaying
        radioDiagnosticLogger.debug(
            "Playback error: track=${failedTrack.id}, index=$currentIndex, " +
                "source=$activePlaybackSource, shouldResume=$shouldResume, message=${message.orEmpty()}",
        )
        val clearedCurrentTrack = playbackState.currentTrack?.copy(audioUrl = "")
        val clearedPlaylist = playbackState.playlist.toMutableList().also { playlist ->
            if (currentIndex in playlist.indices) {
                playlist[currentIndex] = playlist[currentIndex].copy(audioUrl = "")
            }
        }
        playbackState = playbackState.copy(
            currentTrack = clearedCurrentTrack,
            playlist = clearedPlaylist,
            isPlaying = false,
            playWhenReady = false,
            isPreparing = false,
            statusMessage = message ?: "播放失败，请换一首歌试试。",
        )

        if (!shouldResume) return

        if (playbackRecoveryTrackId == failedTrack.id) {
            playbackRecoveryAttemptCount += 1
        } else {
            playbackRecoveryTrackId = failedTrack.id
            playbackRecoveryAttemptCount = 1
        }

        if (playbackRecoveryAttemptCount <= MAX_PLAYBACK_RECOVERY_ATTEMPTS) {
            radioDiagnosticLogger.debug("Playback recovery: re-resolving ${failedTrack.id}")
            val retryRequestId = latestPlaybackRequestId
            val retrySource = activePlaybackSource
            playbackState = playbackState.copy(
                playWhenReady = true,
                isPreparing = true,
                statusMessage = "正在重新连接音源...",
            )
            playbackErrorRetryJob = viewModelScope.launch {
                delay(PLAYBACK_ERROR_RETRY_DELAY_MS)
                if (retryRequestId != latestPlaybackRequestId || retrySource != activePlaybackSource) return@launch
                if (playbackState.currentTrack?.id != failedTrack.id) return@launch
                playbackErrorRetryJob = null
                prepareTrackForPlayback(
                    queue = clearedPlaylist,
                    index = currentIndex,
                    playWhenReady = true,
                    startPositionMs = resumePosition,
                    source = retrySource,
                )
            }
            return
        }

        if (
            tryNextPlaybackCandidate(
                queue = clearedPlaylist,
                failedIndex = currentIndex,
                playWhenReady = true,
                source = activePlaybackSource,
            )
        ) {
            radioDiagnosticLogger.debug("Playback recovery: skipped ${failedTrack.id} after retry")
            return
        }

        if (activePlaybackSource == PlaybackSource.AI) {
            playbackState = playbackState.copy(statusMessage = "当前音源不可用，正在寻找下一首...")
            queueMoreAiRecommendations(force = true, advanceToFirstNewTrack = true)
        }
    }

    private fun prepareTrackForPlayback(
        queue: List<Track>,
        index: Int,
        playWhenReady: Boolean,
        startPositionMs: Long = 0L,
        source: PlaybackSource,
    ) {
        if (queue.isEmpty() || index !in queue.indices) return

        playbackResolveJob?.cancel()
        playbackErrorRetryJob?.cancel()
        queuePrefetchJob?.cancel()
        radioRefillRetryJob?.cancel()
        pendingAdvanceAfterRefill = false
        lastPlayerEnded = false
        hasRetriedDrainedRefill = false
        applyPlaybackSource(source)

        val normalizedQueue = queue.map(::normalizeTrack)
        val targetTrack = normalizedQueue[index]
        awaitingPlayerTrackId = targetTrack.id
        playbackState = playbackState.copy(audioQuality = null)
        isResolvingTrack = targetTrack.audioUrl.isBlank()
        radioDiagnosticLogger.debug("Playback request: track=${targetTrack.id}, source=$source")
        val requestId = ++latestPlaybackRequestId
        if (targetTrack.audioUrl.isNotBlank()) {
            commitPlayableQueue(
                queue = normalizedQueue,
                index = index,
                playWhenReady = playWhenReady,
                startPositionMs = startPositionMs,
                source = source,
            )
            prefetchUnresolvedQueue(
                queue = normalizedQueue,
                focusIndex = index,
                requestId = requestId,
                source = source,
            )
            return
        }

        val probeIndices = if (source == PlaybackSource.AI) {
            (index..minOf(normalizedQueue.lastIndex, index + RADIO_PLAYABLE_PROBE_COUNT - 1)).toList()
        } else {
            listOf(index)
        }
        val probeTracks = probeIndices.map(normalizedQueue::get)
        val tracksToResolve = probeTracks.filter { track ->
            track.id.isNotBlank() && track.audioUrl.isBlank()
        }
        playbackState = playbackState.copy(
            currentTrack = targetTrack,
            playlist = normalizedQueue,
            currentIndex = index,
            currentPositionMs = startPositionMs,
            isPlaying = false,
            playWhenReady = playWhenReady,
            isPreparing = true,
            statusMessage = "正在准备播放 ${targetTrack.title}...",
        )

        playbackResolveJob = viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    if (source == PlaybackSource.AI && tracksToResolve.size > 1) {
                        musicLibraryRepository.resolveFirstPlayableWindow(tracksToResolve)
                    } else {
                        musicLibraryRepository.resolvePlayableTracks(tracksToResolve)
                    }
                }
            }.onSuccess { resolvedProbeTracks ->
                if (requestId != latestPlaybackRequestId || source != activePlaybackSource) return@onSuccess
                isResolvingTrack = false
                val queueWithResolvedTracks = mergeResolvedQueue(normalizedQueue, resolvedProbeTracks)
                val playableProbeIndex = probeIndices.firstOrNull { probeIndex ->
                    queueWithResolvedTracks[probeIndex].audioUrl.isNotBlank()
                }
                val playableTrackId = playableProbeIndex?.let { probeIndex ->
                    queueWithResolvedTracks[probeIndex]
                        .takeIf { it.audioUrl.isNotBlank() }
                        ?.id
                }
                val failedTracks = if (playableProbeIndex == null) {
                    tracksToResolve
                } else {
                    tracksToResolve.filter { track ->
                        normalizedQueue.indexOfFirst { it.id == track.id } < playableProbeIndex
                    }
                }
                discardUnplayableRadioTracks(failedTracks, resolvedProbeTracks)
                if (playableTrackId == null) {
                    if (
                        tryNextPlaybackCandidate(
                            queue = normalizedQueue,
                            failedIndex = probeIndices.last(),
                            playWhenReady = playWhenReady,
                            source = source,
                        )
                    ) {
                        return@onSuccess
                    }
                    if (activePlaybackSource == PlaybackSource.AI && radioSession != null) {
                        awaitingPlayerTrackId = null
                        queueMoreAiRecommendations(force = true, advanceToFirstNewTrack = true)
                        return@onSuccess
                    }
                    awaitingPlayerTrackId = null
                    playbackState = playbackState.copy(
                        currentTrack = normalizeTrack(targetTrack),
                        playlist = normalizedQueue,
                        currentIndex = index,
                        currentPositionMs = 0L,
                        isPlaying = false,
                        playWhenReady = false,
                        isPreparing = false,
                        statusMessage = "这首歌当前没有可用音频地址，换一首试试。",
                    )
                    return@onSuccess
                }
                val resolvedPlayableIds = resolvedProbeTracks.asSequence()
                    .filter { it.audioUrl.isNotBlank() }
                    .map(Track::id)
                    .toSet()
                val failedProbeIds = failedTracks.asSequence()
                    .map(Track::id)
                    .filterNot { it in resolvedPlayableIds }
                    .toSet()
                val playableQueue = queueWithResolvedTracks.filterNot { it.id in failedProbeIds }
                val playableIndex = playableQueue.indexOfFirst { it.id == playableTrackId }

                commitPlayableQueue(
                    queue = playableQueue,
                    index = playableIndex,
                    playWhenReady = playWhenReady,
                    startPositionMs = if (playableTrackId == targetTrack.id) startPositionMs else 0L,
                    source = source,
                )
                prefetchUnresolvedQueue(
                    queue = playableQueue,
                    focusIndex = playableIndex,
                    requestId = requestId,
                    source = source,
                )
            }.onFailure {
                if (it is CancellationException) throw it
                if (requestId != latestPlaybackRequestId || source != activePlaybackSource) return@onFailure
                isResolvingTrack = false
                discardUnplayableRadioTracks(tracksToResolve, emptyList())
                if (
                    tryNextPlaybackCandidate(
                        queue = normalizedQueue,
                        failedIndex = probeIndices.last(),
                        playWhenReady = playWhenReady,
                        source = source,
                    )
                ) {
                    return@onFailure
                }
                if (activePlaybackSource == PlaybackSource.AI && radioSession != null) {
                    awaitingPlayerTrackId = null
                    queueMoreAiRecommendations(force = true, advanceToFirstNewTrack = true)
                    return@onFailure
                }
                awaitingPlayerTrackId = null
                playbackState = playbackState.copy(
                    currentTrack = normalizeTrack(targetTrack),
                    playlist = normalizedQueue,
                    currentIndex = index,
                    currentPositionMs = 0L,
                    isPlaying = false,
                    playWhenReady = false,
                    isPreparing = false,
                    statusMessage = it.message ?: "播放准备失败，请稍后重试。",
                )
            }
        }
    }

    private fun prefetchUnresolvedQueue(
        queue: List<Track>,
        focusIndex: Int,
        requestId: Long,
        source: PlaybackSource,
    ) {
        val effectiveQueue = if (source == PlaybackSource.AI) {
            val session = radioSession
            if (session != null) {
                val existingIds = queue.mapTo(hashSetOf()) { it.id }
                val excludedIds = session.playedTrackIds +
                    session.skippedTrackIds +
                    session.unavailableTrackIds +
                    session.discardedTrackIds
                val remainingSessionTracks = session.queuedRecommendations
                    .map { normalizeTrack(it.track) }
                    .filter { track ->
                        track.id.isNotBlank() &&
                            track.id !in existingIds &&
                            track.id !in excludedIds
                    }
                if (remainingSessionTracks.isEmpty()) queue else queue + remainingSessionTracks
            } else {
                queue
            }
        } else {
            queue
        }
        val unresolvedTracks = effectiveQueue.drop(focusIndex + 1).filter { it.id.isNotBlank() && it.audioUrl.isBlank() }
        val hasResolvedOrphans = effectiveQueue.size > queue.size &&
            effectiveQueue.drop(queue.size).any { it.audioUrl.isNotBlank() }
        if (unresolvedTracks.isEmpty()) {
            if (hasResolvedOrphans) {
                publishResolvedQueue(effectiveQueue, requestId, source)
            }
            return
        }
        queuePrefetchJob?.cancel()
        queuePrefetchJob = viewModelScope.launch {
            var resolvedQueue = effectiveQueue
            if (hasResolvedOrphans) {
                publishResolvedQueue(resolvedQueue, requestId, source)
            }
            // Resolve the next song first, then small batches instead of flooding all providers.
            val batches = listOf(unresolvedTracks.take(1)) + unresolvedTracks.drop(1).chunked(3)
            for (batch in batches) {
                delay(750)
                if (requestId != latestPlaybackRequestId || source != activePlaybackSource) return@launch
                val result = runCatching {
                    withContext(Dispatchers.IO) { musicLibraryRepository.resolvePlayableTracks(batch) }
                }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    emptyList()
                }
                if (requestId != latestPlaybackRequestId || source != activePlaybackSource) return@launch
                discardUnplayableRadioTracks(batch, result)
                resolvedQueue = mergeResolvedQueue(resolvedQueue, result)
                publishResolvedQueue(resolvedQueue, requestId, source)
            }
            maybeAutoQueueMoreAiRecommendations()
        }
    }

    private fun discardUnplayableRadioTracks(
        attemptedTracks: List<Track>,
        resolvedTracks: List<Track>,
    ) {
        if (activePlaybackSource != PlaybackSource.AI || attemptedTracks.isEmpty()) return
        val playableTrackIds = resolvedTracks.asSequence()
            .filter { it.audioUrl.isNotBlank() }
            .map(Track::id)
            .toSet()
        val failedTrackIds = attemptedTracks.asSequence()
            .map(Track::id)
            .filter(String::isNotBlank)
            .filterNot { it in playableTrackIds }
            .toSet()
        if (failedTrackIds.isEmpty()) return
        val failedTracks = attemptedTracks.filter { it.id in failedTrackIds }
        viewModelScope.launch(Dispatchers.IO) { radioHistoryStore.recordUnplayable(failedTracks) }

        val session = radioSession ?: return
        val updatedSession = session.copy(
            queuedRecommendations = session.queuedRecommendations.filterNot {
                it.track.id in failedTrackIds
            },
            unavailableTrackIds = session.unavailableTrackIds + failedTrackIds,
        )
        radioSession = updatedSession
        persistRadioRecommendations(updatedSession.queuedRecommendations)
        aiRecommendationState = aiRecommendationState.copy(
            tracks = updatedSession.queuedRecommendations,
        )
        radioDiagnosticLogger.debug(
            "Playback candidates unavailable: ${failedTrackIds.joinToString()}",
        )
    }

    private fun mergeResolvedQueue(
        queue: List<Track>,
        resolvedTracks: List<Track>,
    ): List<Track> {
        val resolvedTrackMap = resolvedTracks
            .filter { track -> track.audioUrl.isNotBlank() }
            .associateBy { track -> track.id }
        if (resolvedTrackMap.isEmpty()) return queue

        return queue.map { track ->
            val resolvedTrack = resolvedTrackMap[track.id] ?: return@map track
            normalizeTrack(
                track.copy(
                    audioUrl = resolvedTrack.audioUrl,
                    durationMs = resolvedTrack.durationMs.takeIf { it > 0L } ?: track.durationMs,
                    album = track.album.ifBlank { resolvedTrack.album },
                    coverUrl = track.coverUrl.ifBlank { resolvedTrack.coverUrl },
                ),
            )
        }
    }

    private fun publishResolvedQueue(
        queue: List<Track>,
        requestId: Long,
        source: PlaybackSource,
    ) {
        if (requestId != latestPlaybackRequestId || source != activePlaybackSource) return
        val currentTrack = playbackState.currentTrack ?: return
        val playable = queue.map(::normalizeTrack).filter { it.audioUrl.isNotBlank() }
        val index = playable.indexOfFirst { it.id == currentTrack.id }
        if (index < 0) return
        val merged = playable.toMutableList().apply { this[index] = currentTrack }
        playbackState = playbackState.copy(playlist = merged, currentIndex = index)
        val head = playerCommandQueue.firstOrNull()
        if (head is PlayerCommand.LoadTrack && head.queue.getOrNull(head.index)?.id == currentTrack.id) {
            // First load has not reached the controller yet; do not replace it with an update.
            playerCommandQueue[0] = head.copy(queue = merged, index = index)
            syncPendingPlayerCommand()
        } else {
            emitPlayerCommand(PlayerCommand.UpdateQueue(nextPlayerCommandId(), merged, currentTrack.id))
        }
        radioDiagnosticLogger.debug("Queue extended without restart: track=${currentTrack.id}, count=${merged.size}")
    }

    private fun tryNextPlaybackCandidate(
        queue: List<Track>,
        failedIndex: Int,
        playWhenReady: Boolean,
        source: PlaybackSource,
    ): Boolean {
        val nextIndex = (failedIndex + 1 until queue.size).firstOrNull() ?: return false
        prepareTrackForPlayback(
            queue = queue,
            index = nextIndex,
            playWhenReady = playWhenReady,
            startPositionMs = 0L,
            source = source,
        )
        return true
    }

    private fun handleSuspiciousShortRadioAudio(
        track: Track,
        actualDurationMs: Long,
        catalogDurationMs: Long,
        queue: List<Track> = playbackState.playlist,
    ): Boolean {
        if (activePlaybackSource != PlaybackSource.AI) return false
        val session = radioSession ?: return false
        if (track.id.isBlank() || track.id in session.skippedTrackIds) return false

        radioDiagnosticLogger.debug(
            "Playback rejected: track=${track.id}, title=${track.title}, " +
                "catalog=${catalogDurationMs}ms, actual=${actualDurationMs}ms, reason=short_audio",
        )
        val updatedSession = session.copy(
            skippedTrackIds = session.skippedTrackIds + track.id,
        )
        radioSession = updatedSession
        aiRecommendationState = aiRecommendationState.copy(
            skippedCount = updatedSession.skippedTrackIds.size,
            statusLabel = "已跳过异常短音源",
        )
        evictRecommendationFromCache(track.id)
        suppressedRadioCompletionTrackId = track.id
        latestCompletedRadioTrackId = latestCompletedRadioTrackId?.takeUnless { it == track.id }

        val failedIndex = queue.indexOfFirst { queuedTrack -> queuedTrack.id == track.id }
            .takeIf { it >= 0 }
            ?: playbackState.currentIndex
        if (
            tryNextPlaybackCandidate(
                queue = queue,
                failedIndex = failedIndex,
                playWhenReady = true,
                source = PlaybackSource.AI,
            )
        ) {
            return true
        }

        queueMoreAiRecommendations(force = true, advanceToFirstNewTrack = true)
        return true
    }

    private fun commitPlayableQueue(
        queue: List<Track>,
        index: Int,
        playWhenReady: Boolean,
        startPositionMs: Long,
        source: PlaybackSource,
    ) {
        if (queue.isEmpty() || index !in queue.indices) {
            awaitingPlayerTrackId = null
            return
        }

        applyPlaybackSource(source)

        val requestedTrackId = queue[index].id
        val playableQueue = queue
            .map(::normalizeTrack)
            .filter { track -> track.audioUrl.isNotBlank() }
        val playableIndex = playableQueue.indexOfFirst { track -> track.id == requestedTrackId }
        if (playableIndex < 0) {
            awaitingPlayerTrackId = null
            return
        }

        val currentTrack = playableQueue[playableIndex]
        awaitingPlayerTrackId = currentTrack.id
        lastPlayerEnded = false
        lastPlaybackExposureTrackId = null
        if (lastDiagnosedPlaybackTrackId != currentTrack.id) {
            radioDiagnosticLogger.debug(
                "Playback start: track=${currentTrack.id}, title=${currentTrack.title}, " +
                    "artist=${currentTrack.artist}, source=$source/${currentTrack.source.name}, " +
                    "catalogDuration=${currentTrack.durationMs}ms, queueIndex=$playableIndex",
            )
            lastDiagnosedPlaybackTrackId = currentTrack.id
            lastDiagnosedDurationKey = null
        }
        playbackState = playbackState.copy(
            currentTrack = currentTrack,
            playlist = playableQueue,
            currentIndex = playableIndex,
            currentPositionMs = startPositionMs,
            isPlaying = playWhenReady,
            playWhenReady = playWhenReady,
            isPreparing = false,
            statusMessage = null,
        )
        if (lyricsState.isVisible) {
            loadLyricsForTrack(currentTrack)
        }
        enrichTrackMetadataForPlayback(currentTrack)
        emitPlayerCommand(
            PlayerCommand.LoadTrack(
                id = nextPlayerCommandId(),
                queue = playableQueue,
                index = playableIndex,
                playWhenReady = playWhenReady,
                startPositionMs = startPositionMs,
                repeatQueue = source == PlaybackSource.REGULAR,
            ),
        )
    }

    private fun logActualPlaybackDuration(track: Track, actualDurationMs: Long) {
        if (actualDurationMs <= 0L) return
        val durationKey = "${track.id}:$actualDurationMs"
        if (lastDiagnosedDurationKey == durationKey) return
        lastDiagnosedDurationKey = durationKey
        radioDiagnosticLogger.debug(
            "Playback duration: track=${track.id}, title=${track.title}, actual=${actualDurationMs}ms",
        )
    }

    private fun enrichTrackMetadataForPlayback(track: Track) {
        val normalizedTrack = normalizeTrack(track)
        if (!needsTrackMetadataEnrichment(normalizedTrack)) return

        val requestId = ++latestTrackMetadataRequestId
        runCatching {
            viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    musicLibraryRepository.resolveTrackMetadata(normalizedTrack)
                }
            }.onSuccess { resolvedTrack ->
                if (requestId != latestTrackMetadataRequestId) return@onSuccess

                val currentTrack = playbackState.currentTrack ?: return@onSuccess
                if (currentTrack.id != normalizedTrack.id) return@onSuccess

                val mergedTrack = normalizeTrack(
                    currentTrack.copy(
                        album = currentTrack.album.ifBlank { resolvedTrack.album },
                        coverUrl = currentTrack.coverUrl.ifBlank { resolvedTrack.coverUrl },
                        durationMs = currentTrack.durationMs.takeIf { it > 0L } ?: resolvedTrack.durationMs,
                    ),
                )
                if (mergedTrack == currentTrack) return@onSuccess

                val updatedPlaylist = playbackState.playlist.toMutableList().also { playlist ->
                    val currentIndex = playbackState.currentIndex
                    if (currentIndex in playlist.indices && playlist[currentIndex].id == currentTrack.id) {
                        playlist[currentIndex] = mergedTrack
                    }
                }

                playbackState = playbackState.copy(
                    currentTrack = mergedTrack,
                    playlist = updatedPlaylist,
                )
            }
            }
        }.getOrElse {
            return
        }
    }

    private fun needsTrackMetadataEnrichment(track: Track): Boolean {
        return track.coverUrl.isBlank() || track.album.isBlank() || track.durationMs <= 0L
    }

    private fun queueMoreAiRecommendations(
        force: Boolean,
        advanceToFirstNewTrack: Boolean = false,
    ) {
        val session = radioSession ?: return
        if (session.isLoadingMore) {
            if (advanceToFirstNewTrack) {
                pendingAdvanceAfterRefill = true
            }
            return
        }

        val currentTrackId = playbackState.currentTrack?.id
        val sessionCurrentIndex = session.queuedRecommendations.indexOfFirst { recommendation ->
            recommendation.track.id == currentTrackId
        }
        val remainingCount = if (sessionCurrentIndex >= 0) {
            session.queuedRecommendations
                .drop(sessionCurrentIndex)
                .count { recommendation ->
                    recommendation.track.id !in session.playedTrackIds &&
                        recommendation.track.id !in session.skippedTrackIds &&
                        recommendation.track.id !in session.unavailableTrackIds
                }
        } else {
            (playbackState.playlist.size - playbackState.currentIndex).coerceAtLeast(0)
        }
        if (!force) {
            if (remainingCount > AI_PREFETCH_THRESHOLD) return
            if (session.nextAutoRetryAtMs > System.currentTimeMillis()) return
            if (session.lastAutoAppendRemainingCount == remainingCount) return
        }

        val config = buildAiServiceConfig()

        val favorites = favoritesState.tracks.map(::normalizeTrack)
        if (favorites.isEmpty()) {
            pendingAdvanceAfterRefill = false
            return
        }

        radioRefillRetryJob?.cancel()
        val sessionId = session.sessionId
        val nextSessionState = session.copy(
            isLoadingMore = true,
            lastAutoAppendRemainingCount = if (force) session.lastAutoAppendRemainingCount else remainingCount,
        )
        val replenishmentSession = nextSessionState.copy(isLoadingMore = false)
        radioSession = nextSessionState
        aiRecommendationState = aiRecommendationState.copy(
            isLoadingMore = true,
            errorMessage = null,
            skippedCount = nextSessionState.skippedTrackIds.size,
        )

        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    radioEngine.replenish(
                        settings = config,
                        favorites = favorites,
                        history = radioHistoryStore.loadSnapshot(),
                        session = replenishmentSession,
                        minimumRequiredAppend = if (advanceToFirstNewTrack) {
                            1
                        } else {
                            RadioReplenishmentEngine.MIN_SAFE_APPEND
                        },
                    )
                }
            }.onSuccess { result ->
                val activeSession = radioSession
                if (
                    activeSession == null ||
                    activeSession.sessionId != sessionId ||
                    activePlaybackSource != PlaybackSource.AI
                ) {
                    return@onSuccess
                }

                radioHistoryStore.recordSeedExposure(result.exposedSeedIds)
                val normalizedAppended = result.appendedRecommendations.map { recommendation ->
                    recommendation.copy(track = normalizeTrack(recommendation.track))
                }
                val mergedPlayedTrackIds = activeSession.playedTrackIds + result.updatedSession.playedTrackIds
                val mergedSkippedTrackIds = activeSession.skippedTrackIds + result.updatedSession.skippedTrackIds
                val mergedUnavailableTrackIds = activeSession.unavailableTrackIds +
                    result.updatedSession.unavailableTrackIds
                val currentTrackIdAtCompletion = playbackState.currentTrack?.id
                val mergedQueue = (activeSession.queuedRecommendations + normalizedAppended)
                    .distinctBy { it.track.id }
                    .filterNot { recommendation ->
                        recommendation.track.id in mergedSkippedTrackIds ||
                            recommendation.track.id in mergedUnavailableTrackIds ||
                            recommendation.track.id in mergedPlayedTrackIds &&
                            recommendation.track.id != currentTrackIdAtCompletion
                    }
                val queuedTrackIds = mergedQueue.mapTo(hashSetOf()) { it.track.id }
                val activeQueueTrackIds = activeSession.queuedRecommendations
                    .mapTo(hashSetOf()) { it.track.id }
                val appendedTracks = normalizedAppended.filter { recommendation ->
                    recommendation.track.id in queuedTrackIds &&
                        recommendation.track.id !in activeQueueTrackIds
                }

                val updatedSession = activeSession.copy(
                    queuedRecommendations = mergedQueue,
                    playedTrackIds = mergedPlayedTrackIds,
                    skippedTrackIds = mergedSkippedTrackIds,
                    unavailableTrackIds = mergedUnavailableTrackIds,
                    favoritedTrackIds = activeSession.favoritedTrackIds +
                        result.updatedSession.favoritedTrackIds,
                    boundaryState = result.updatedSession.boundaryState,
                    statusLabel = result.updatedSession.statusLabel,
                    isLoadingMore = false,
                    lastAutoAppendRemainingCount = -1,
                    nextAutoRetryAtMs = if (appendedTracks.isEmpty()) {
                        System.currentTimeMillis() + RADIO_AUTO_RETRY_DELAY_MS
                    } else {
                        0L
                    },
                    consecutiveLowYieldCount = result.updatedSession.consecutiveLowYieldCount,
                    usedSeedIds = activeSession.usedSeedIds + result.updatedSession.usedSeedIds,
                    recentSeedIds = result.updatedSession.recentSeedIds,
                    intentLabel = result.updatedSession.intentLabel,
                )
                val shouldAdvance = advanceToFirstNewTrack ||
                    pendingAdvanceAfterRefill ||
                    (lastPlayerEnded && playbackState.currentIndex >= playbackState.playlist.lastIndex)
                if (appendedTracks.isEmpty() && shouldAdvance) {
                    if (scheduleDrainedRefillRetryIfEligible(sessionId, updatedSession)) {
                        return@onSuccess
                    }
                }
                pendingAdvanceAfterRefill = false
                hasRetriedDrainedRefill = false
                radioSession = updatedSession
                persistRadioRecommendations(updatedSession.queuedRecommendations)
                aiRecommendationState = aiRecommendationState.copy(
                    isLoadingMore = false,
                    tracks = updatedSession.queuedRecommendations,
                    errorMessage = null,
                    suggestionCount = aiRecommendationState.suggestionCount + result.suggestionCount,
                    skippedCount = updatedSession.skippedTrackIds.size,
                    statusLabel = if (appendedTracks.isEmpty()) {
                        RADIO_DEGRADED_LABEL
                    } else {
                        updatedSession.statusLabel
                    },
                    isDegraded = appendedTracks.isEmpty(),
                )

                if (appendedTracks.isEmpty()) {
                    if (shouldAdvance) {
                        stopRadioPlaybackWithPausedFallbackQueue(
                            statusLabel = RADIO_DEGRADED_LABEL,
                            isDegraded = true,
                        )
                        return@onSuccess
                    }
                    maybeEndAiPlaybackIfQueueDrained(
                        currentTrack = playbackState.currentTrack ?: return@onSuccess,
                        currentIndex = playbackState.currentIndex,
                        queue = playbackState.playlist,
                        isPlaying = playbackState.isPlaying,
                        playbackEnded = lastPlayerEnded,
                    )
                    return@onSuccess
                }

                val currentTrackIdNow = playbackState.currentTrack?.id
                // 换方向后被作废的推荐不能借着补歌回到播放队列。
                val retainedPlaybackQueue = playbackState.playlist
                    .drop(playbackState.currentIndex.coerceAtLeast(0))
                    .filter { it.id in queuedTrackIds || it.id == currentTrackIdNow }
                val updatedQueue = (retainedPlaybackQueue + appendedTracks.map { it.track })
                    .distinctBy(Track::id)
                val targetIndex = if (shouldAdvance) {
                    val firstAppendedTrackId = appendedTracks.firstOrNull()?.track?.id.orEmpty()
                    updatedQueue.indexOfFirst { track -> track.id == firstAppendedTrackId }
                        .takeIf { it >= 0 }
                        ?: playbackState.currentIndex
                } else {
                    val currentTrackId = playbackState.currentTrack?.id
                    updatedQueue.indexOfFirst { it.id == currentTrackId }
                        .takeIf { it >= 0 }
                        ?: 0
                }
                if (shouldAdvance) {
                    prepareTrackForPlayback(updatedQueue, targetIndex, true, source = PlaybackSource.AI)
                } else {
                    publishResolvedQueue(updatedQueue, latestPlaybackRequestId, PlaybackSource.AI)
                    prefetchUnresolvedQueue(updatedQueue, targetIndex, latestPlaybackRequestId, PlaybackSource.AI)
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                val activeSession = radioSession
                if (activeSession?.sessionId != sessionId) return@onFailure

                val needsAdvance = advanceToFirstNewTrack ||
                    pendingAdvanceAfterRefill ||
                    (lastPlayerEnded && playbackState.currentIndex >= playbackState.playlist.lastIndex)
                if (needsAdvance && scheduleDrainedRefillRetryIfEligible(sessionId, activeSession)) {
                    return@onFailure
                }

                pendingAdvanceAfterRefill = false
                hasRetriedDrainedRefill = false
                radioSession = activeSession.copy(
                    isLoadingMore = false,
                    lastAutoAppendRemainingCount = -1,
                    nextAutoRetryAtMs = System.currentTimeMillis() + RADIO_AUTO_RETRY_DELAY_MS,
                )
                aiRecommendationState = aiRecommendationState.copy(
                    isLoadingMore = false,
                    statusLabel = RADIO_DEGRADED_LABEL,
                    isDegraded = true,
                    errorMessage = error.message ?: "探索电台续播失败，请稍后重试。",
                    skippedCount = activeSession.skippedTrackIds.size,
                )
            }
            if (pendingRadioReplan && radioSession?.sessionId == sessionId && radioSession?.isLoadingMore == false) {
                // 补歌期间用户又换了方向：上一批按旧方向挑的歌作废，按最新状态再补一次。
                pendingRadioReplan = false
                val active = radioSession ?: return@launch
                val currentId = playbackState.currentTrack?.id
                val currentIndex = playbackState.playlist.indexOfFirst { it.id == currentId }
                val retained = if (currentIndex >= 0) playbackState.playlist.take(currentIndex + 2) else playbackState.playlist
                val retainedIds = retained.mapTo(hashSetOf()) { it.id }
                radioSession = active.copy(queuedRecommendations = active.queuedRecommendations.filter { it.track.id in retainedIds })
                publishResolvedQueue(retained, latestPlaybackRequestId, PlaybackSource.AI)
                queueMoreAiRecommendations(force = true)
            }
        }
    }

    private fun scheduleDrainedRefillRetryIfEligible(
        sessionId: Long,
        activeSession: RadioSessionState,
    ): Boolean {
        if (hasRetriedDrainedRefill || activePlaybackSource != PlaybackSource.AI) return false
        hasRetriedDrainedRefill = true
        pendingAdvanceAfterRefill = true
        radioSession = activeSession.copy(
            isLoadingMore = false,
            lastAutoAppendRemainingCount = -1,
            nextAutoRetryAtMs = 0L,
        )
        aiRecommendationState = aiRecommendationState.copy(
            isLoadingMore = true,
            errorMessage = null,
            skippedCount = activeSession.skippedTrackIds.size,
        )
        radioRefillRetryJob?.cancel()
        radioRefillRetryJob = viewModelScope.launch {
            delay(RADIO_DRAINED_RETRY_DELAY_MS)
            if (
                activePlaybackSource == PlaybackSource.AI &&
                radioSession?.sessionId == sessionId &&
                pendingAdvanceAfterRefill
            ) {
                queueMoreAiRecommendations(force = true, advanceToFirstNewTrack = true)
            }
        }
        return true
    }

    private fun maybeAutoQueueMoreAiRecommendations(
        force: Boolean = false,
        advanceToFirstNewTrack: Boolean = false,
    ) {
        if (activePlaybackSource != PlaybackSource.AI) return
        queueMoreAiRecommendations(
            force = force,
            advanceToFirstNewTrack = advanceToFirstNewTrack,
        )
    }

    private fun recordCurrentAiTrackSkipped() {
        val currentTrack = playbackState.currentTrack ?: return
        recordCurrentAiTrackFeedback(
            type = classifySkip(
                positionMs = playbackState.currentPositionMs,
                durationMs = currentTrack.durationMs,
            ),
        )
    }

    private fun recordAiTrackExposure(track: Track) {
        val normalizedTrack = normalizeTrack(track)
        val artistKey = normalizedTrack.artist.radioArtistKey()
        if (normalizedTrack.id.isBlank() || artistKey.isBlank()) return

        if (lastPlaybackExposureTrackId == normalizedTrack.id) return
        lastPlaybackExposureTrackId = normalizedTrack.id

        val exposure = RadioExposureEvent(
            trackId = normalizedTrack.id,
            artistKey = artistKey,
            timestampMs = System.currentTimeMillis(),
            stableTrackKey = normalizedTrack.radioStableTrackKey(),
            title = normalizedTrack.title,
            artist = normalizedTrack.artist,
        )

        if (activePlaybackSource != PlaybackSource.AI) {
            // 普通播放也保存到 SQLite 播放流水，同时累计长期口味。
            viewModelScope.launch(Dispatchers.IO) {
                radioHistoryWriteMutex.withLock {
                    radioHistoryStore.recordTasteExposure(exposure)
                }
            }
            return
        }

        val session = radioSession ?: return
        val updatedSession = session.copy(
            playedTrackIds = session.playedTrackIds + normalizedTrack.id,
        )
        radioSession = updatedSession
        persistRadioRecommendations(updatedSession.queuedRecommendations)
        viewModelScope.launch(Dispatchers.IO) {
            radioHistoryWriteMutex.withLock {
                radioHistoryStore.recordExposure(exposure)
            }
        }
    }

    private fun recordCurrentAiTrackDisliked() {
        recordCurrentAiTrackFeedback(RadioFeedbackType.STRONG_NEGATIVE)
    }

    private fun recordCurrentAiTrackFeedback(type: RadioFeedbackType) {
        val currentTrack = playbackState.currentTrack ?: return
        if (currentTrack.id.isBlank()) return

        if (activePlaybackSource != PlaybackSource.AI) {
            // 普通播放的跳过/不喜欢：只写入长期口味，不影响电台会话状态。
            if (lastTasteFeedbackTrackId == currentTrack.id) return
            lastTasteFeedbackTrackId = currentTrack.id
            suppressedTasteCompletionTrackId = currentTrack.id
            recordTasteFeedback(currentTrack, type)
            return
        }

        val session = radioSession ?: return
        if (currentTrack.id in session.skippedTrackIds) return

        recordAiFeedback(
            track = currentTrack,
            type = type,
        )
        val isEarlySkip = type == RadioFeedbackType.STRONG_NEGATIVE ||
            playbackState.currentPositionMs < RadioListeningContextBuilder.EARLY_SKIP_MS
        val artistKey = currentTrack.artist.radioArtistKey()
        val artistSkips = if (isEarlySkip && artistKey.isNotBlank()) {
            session.earlySkipsByArtist + (artistKey to (session.earlySkipsByArtist[artistKey] ?: 0) + 1)
        } else {
            session.earlySkipsByArtist
        }
        val updatedSession = session.copy(
            skippedTrackIds = session.skippedTrackIds + currentTrack.id,
            consecutiveEarlySkips = if (isEarlySkip) session.consecutiveEarlySkips + 1 else 0,
            earlySkipsByArtist = artistSkips,
            rejectedArtistKeys = session.rejectedArtistKeys + artistSkips.filterValues { it >= 2 }.keys,
        )
        radioSession = updatedSession
        aiRecommendationState = aiRecommendationState.copy(
            skippedCount = updatedSession.skippedTrackIds.size,
        )
        evictRecommendationFromCache(currentTrack.id)
        suppressedRadioCompletionTrackId = currentTrack.id
        latestCompletedRadioTrackId = latestCompletedRadioTrackId?.takeUnless { it == currentTrack.id }
    }

    private fun recordAiTrackFavorited(track: Track) {
        val normalizedTrack = normalizeTrack(track)

        if (activePlaybackSource != PlaybackSource.AI) {
            // 普通播放的收藏：写长期口味正向信号。
            recordTasteFeedback(normalizedTrack, RadioFeedbackType.STRONG_POSITIVE)
            return
        }

        val session = radioSession ?: return
        if (!isAiTrackInCurrentSession(normalizedTrack.id)) return
        if (normalizedTrack.id in session.favoritedTrackIds) return

        recordAiFeedback(normalizedTrack, RadioFeedbackType.STRONG_POSITIVE)
        val updatedSession = session.copy(
            favoritedTrackIds = session.favoritedTrackIds + normalizedTrack.id,
            statusLabel = "正在扩圈",
            consecutiveEarlySkips = 0,
        )
        radioSession = updatedSession
        aiRecommendationState = aiRecommendationState.copy(
            statusLabel = updatedSession.statusLabel,
        )
    }

    private fun recordAiCompletionIfEligible(
        track: Track,
        positionMs: Long,
        durationMs: Long,
    ) {
        val normalizedTrack = normalizeTrack(track)
        if (normalizedTrack.id.isBlank()) return

        val feedbackType = classifyCompletion(
            positionMs = positionMs,
            durationMs = durationMs,
        ) ?: return

        if (activePlaybackSource != PlaybackSource.AI) {
            // 普通播放听完：只写长期口味正向信号；跳过过的歌不再补记完成。
            if (suppressedTasteCompletionTrackId == normalizedTrack.id) {
                suppressedTasteCompletionTrackId = null
                return
            }
            recordTasteFeedback(normalizedTrack, feedbackType)
            return
        }

        val session = radioSession ?: return
        if (latestCompletedRadioTrackId == normalizedTrack.id) return
        if (suppressedRadioCompletionTrackId == normalizedTrack.id) {
            suppressedRadioCompletionTrackId = null
            return
        }

        recordAiFeedback(normalizedTrack, feedbackType)
        latestCompletedRadioTrackId = normalizedTrack.id
        radioSession = session.copy(
            playedTrackIds = session.playedTrackIds + normalizedTrack.id,
            consecutiveEarlySkips = 0,
            rejectedArtistKeys = session.rejectedArtistKeys - normalizedTrack.artist.radioArtistKey(),
        )
        evictRecommendationFromCache(normalizedTrack.id)
    }

    private fun recordTasteFeedback(
        track: Track,
        type: RadioFeedbackType,
    ) {
        val normalizedTrack = normalizeTrack(track)
        val artistKey = normalizedTrack.artist.radioArtistKey()
        if (normalizedTrack.id.isBlank() || artistKey.isBlank()) return

        radioDiagnosticLogger.debug(
            "Taste feedback: track=${normalizedTrack.id}, title=${normalizedTrack.title}, " +
                "type=$type, source=$activePlaybackSource",
        )

        radioHistoryStore.recordTasteFeedback(
            RadioFeedbackEvent(
                trackId = normalizedTrack.id,
                artistKey = artistKey,
                type = type,
                timestampMs = System.currentTimeMillis(),
                title = normalizedTrack.title,
                artist = normalizedTrack.artist,
                positionMs = playbackState.currentPositionMs.takeIf { playbackState.currentTrack?.id == normalizedTrack.id },
                durationMs = normalizedTrack.durationMs.takeIf { it > 0 },
                observedPlayedMs = observedPlayedMs.takeIf { evidenceTrackId == normalizedTrack.id },
                origin = if (activePlaybackSource == PlaybackSource.AI) "recommendation" else "ordinary",
            ),
        )
    }

    private fun recordExplicitReplay(track: Track) {
        val normalized = normalizeTrack(track)
        val snapshot = radioHistoryStore.loadSnapshot()
        if (normalized.id !in snapshot.recentTrackIds &&
            snapshot.tasteProfile.tracks.none { it.key == normalized.radioStableTrackKey() }) return
        if (activePlaybackSource == PlaybackSource.AI) recordAiFeedback(normalized, RadioFeedbackType.REPLAY_POSITIVE)
        else recordTasteFeedback(normalized, RadioFeedbackType.REPLAY_POSITIVE)
    }

    private fun maybeRecordAiReplay(targetPositionMs: Long) {
        if (activePlaybackSource != PlaybackSource.AI) return

        val currentTrack = playbackState.currentTrack ?: return
        val normalizedTrack = normalizeTrack(currentTrack)
        if (normalizedTrack.id.isBlank()) return
        if (latestCompletedRadioTrackId != normalizedTrack.id) return
        if (targetPositionMs > RADIO_REPLAY_SEEK_THRESHOLD_MS) return
        if (targetPositionMs >= playbackState.currentPositionMs) return

        recordAiFeedback(normalizedTrack, RadioFeedbackType.REPLAY_POSITIVE)
        latestCompletedRadioTrackId = null
    }

    private fun maybeEndAiPlaybackIfQueueDrained(
        currentTrack: Track,
        currentIndex: Int,
        queue: List<Track>,
        isPlaying: Boolean,
        playbackEnded: Boolean = lastPlayerEnded,
    ) {
        if (activePlaybackSource != PlaybackSource.AI) return
        if (queue.isEmpty()) return
        if (currentIndex != queue.lastIndex) return
        if (isPlaying) return
        if (playbackState.isPreparing) return
        if (pendingAdvanceAfterRefill) return
        if (radioSession?.isLoadingMore == true) return
        if (radioRefillRetryJob?.isActive == true) return
        if (currentTrack.durationMs <= 0L) return
        val isAtEnd = playbackEnded || playbackState.currentPositionMs >= currentTrack.durationMs - 2_000L
        if (!isAtEnd) return

        recordAiCompletionIfEligible(
            track = currentTrack,
            positionMs = playbackState.currentPositionMs,
            durationMs = currentTrack.durationMs,
        )
        if (latestCompletedRadioTrackId != currentTrack.id) return

        unwindRadioPlaybackToRegularQueue(
            track = currentTrack,
            playWhenReady = false,
            startPositionMs = playbackState.currentPositionMs,
            statusLabel = radioQueueEndedLabel(),
            isDegraded = aiRecommendationState.isDegraded,
        )
    }

    private fun recordAiFeedback(
        track: Track,
        type: RadioFeedbackType,
    ) {
        if (activePlaybackSource != PlaybackSource.AI) return

        val normalizedTrack = normalizeTrack(track)
        val artistKey = normalizedTrack.artist.radioArtistKey()
        if (normalizedTrack.id.isBlank() || artistKey.isBlank()) return

        radioDiagnosticLogger.debug(
            "Playback feedback: track=${normalizedTrack.id}, title=${normalizedTrack.title}, " +
                "type=$type, position=${playbackState.currentPositionMs}ms, " +
                "duration=${normalizedTrack.durationMs}ms",
        )

        radioHistoryStore.recordEvent(
            RadioFeedbackEvent(
                trackId = normalizedTrack.id,
                artistKey = artistKey,
                type = type,
                timestampMs = System.currentTimeMillis(),
                title = normalizedTrack.title,
                artist = normalizedTrack.artist,
                positionMs = playbackState.currentPositionMs.takeIf { playbackState.currentTrack?.id == normalizedTrack.id },
                durationMs = normalizedTrack.durationMs.takeIf { it > 0 },
                observedPlayedMs = observedPlayedMs.takeIf { evidenceTrackId == normalizedTrack.id },
                origin = if (activePlaybackSource == PlaybackSource.AI) "recommendation" else "ordinary",
            ),
        )
    }

    private fun isAiTrackInCurrentSession(trackId: String): Boolean {
        if (trackId.isBlank()) return false
        return radioSession?.queuedRecommendations?.any { recommendation ->
            recommendation.track.id == trackId
        } == true
    }

    private fun stopRadioPlayback(
        statusLabel: String? = null,
        isDegraded: Boolean = false,
    ) {
        clearRadioPlaybackState(
            statusLabel = statusLabel,
            isDegraded = isDegraded,
        )
    }

    private fun unwindRadioPlaybackToRegularQueue(
        track: Track?,
        playWhenReady: Boolean,
        startPositionMs: Long,
        statusLabel: String? = null,
        isDegraded: Boolean = false,
    ) {
        track?.let(::normalizeTrack)?.let { currentTrack ->
            prepareTrackForPlayback(
                queue = listOf(currentTrack),
                index = 0,
                playWhenReady = playWhenReady,
                startPositionMs = startPositionMs.coerceAtLeast(0L),
                source = PlaybackSource.REGULAR,
            )
        }

        clearRadioPlaybackState(
            statusLabel = statusLabel,
            isDegraded = isDegraded,
        )
    }

    private fun clearRadioPlaybackState(
        statusLabel: String? = null,
        isDegraded: Boolean = false,
    ) {
        activePlaybackSource = PlaybackSource.REGULAR
        latestAiSessionId += 1L
        radioSession = null
        radioRefillRetryJob?.cancel()
        playRadioAfterCurrentRefresh = false
        pendingRadioReplan = false
        pendingAdvanceAfterRefill = false
        lastPlayerEnded = false
        hasRetriedDrainedRefill = false
        latestCompletedRadioTrackId = null
        suppressedRadioCompletionTrackId = null
        radioSessionStore.setRadioActive(false)
        radioSessionStore.clearRecommendations()
        aiRecommendationState = aiRecommendationState.copy(
            isActive = false,
            isLoading = false,
            isLoadingMore = false,
            tracks = emptyList(),
            skippedCount = 0,
            errorMessage = null,
            statusLabel = statusLabel,
            isDegraded = isDegraded,
        )
    }

    private fun stopRadioPlaybackWithPausedFallbackQueue(
        statusLabel: String? = null,
        isDegraded: Boolean = false,
    ) {
        unwindRadioPlaybackToRegularQueue(
            track = playbackState.currentTrack,
            playWhenReady = false,
            startPositionMs = playbackState.currentPositionMs,
            statusLabel = statusLabel,
            isDegraded = isDegraded,
        )
    }

    private fun radioQueueEndedLabel(): String {
        return if (aiRecommendationState.isDegraded) {
            RADIO_DEGRADED_LABEL
        } else {
            RADIO_ENDED_LABEL
        }
    }

    private fun applyPlaybackSource(source: PlaybackSource) {
        if (source == PlaybackSource.AI) {
            activePlaybackSource = PlaybackSource.AI
            aiRecommendationState = aiRecommendationState.copy(
                isActive = true,
                isLoadingMore = radioSession?.isLoadingMore == true,
                skippedCount = radioSession?.skippedTrackIds?.size ?: aiRecommendationState.skippedCount,
                statusLabel = radioSession?.statusLabel ?: aiRecommendationState.statusLabel,
            )
            return
        }

        activePlaybackSource = PlaybackSource.REGULAR
        clearRadioPlaybackState()
    }

    private fun nextAiSessionId(): Long {
        latestAiSessionId += 1L
        return latestAiSessionId
    }

    private fun normalizeTrack(track: Track): Track {
        val canonicalTrack = track.withCanonicalIdentity()
        val knownTrack = findKnownTrack(canonicalTrack.id)
        val isFavorite = favoritesState.tracks.any { it.id == canonicalTrack.id }

        val coverUrl = canonicalTrack.coverUrl
            .ifBlank { knownTrack?.coverUrl.orEmpty() }
            .optimizedArtworkUrl()

        return canonicalTrack.copy(
            title = canonicalTrack.title.ifBlank { knownTrack?.title.orEmpty() },
            artist = canonicalTrack.artist.ifBlank { knownTrack?.artist.orEmpty() },
            album = canonicalTrack.album.ifBlank { knownTrack?.album.orEmpty() },
            durationMs = canonicalTrack.durationMs.takeIf { it > 0 } ?: knownTrack?.durationMs ?: 0L,
            coverUrl = coverUrl,
            audioUrl = canonicalTrack.audioUrl.ifBlank { knownTrack?.audioUrl.orEmpty() },
            isFavorite = isFavorite,
        )
    }

    private fun findKnownTrack(trackId: String): Track? {
        if (trackId.isBlank()) return null

        val currentTrack = playbackState.currentTrack
        if (currentTrack?.id == trackId) return currentTrack

        return sequenceOf(
            playbackState.playlist.asSequence(),
            searchState.results.asSequence(),
            chartsState.tracks.asSequence(),
            favoritesState.tracks.asSequence(),
            aiRecommendationState.tracks.asSequence().map { it.track },
        ).flatten().firstOrNull { it.id == trackId }
    }

    private fun syncFavoriteFlags() {
        searchState = searchState.copy(
            results = searchState.results.map(::normalizeTrack),
        )

        chartsState = chartsState.copy(
            tracks = chartsState.tracks.map(::normalizeTrack),
        )

        playbackState = playbackState.copy(
            currentTrack = playbackState.currentTrack?.let(::normalizeTrack),
            playlist = playbackState.playlist.map(::normalizeTrack),
        )

        favoritesState = favoritesState.copy(
            tracks = favoritesState.tracks.map(::normalizeTrack),
        )

        aiRecommendationState = aiRecommendationState.copy(
            tracks = aiRecommendationState.tracks.map { recommendation ->
                recommendation.copy(track = normalizeTrack(recommendation.track))
            },
        )

        radioSession = radioSession?.copy(
            queuedRecommendations = radioSession
                ?.queuedRecommendations
                .orEmpty()
                .map { recommendation ->
                    recommendation.copy(track = normalizeTrack(recommendation.track))
                },
        )
    }

    private fun loadStoredAiSettings(isVisible: Boolean = false) {
        val config = aiSettingsStore.loadSettings()
        aiSettingsState = AiSettingsUiState(
            isVisible = isVisible,
            endpoint = config.endpoint,
            model = config.model,
            accessKey = config.accessKey,
            lastFmApiKey = config.lastFmApiKey,
        )
    }

    private fun buildAiServiceConfig(): AiServiceConfig {
        return AiServiceConfig(
            endpoint = aiSettingsState.endpoint.trim(),
            model = aiSettingsState.model.trim(),
            accessKey = aiSettingsState.accessKey.trim(),
            lastFmApiKey = aiSettingsState.lastFmApiKey.trim(),
        )
    }

    private fun clearAiRecommendations(errorMessage: String? = null) {
        radioSessionStore.clearRecommendations()
        aiRecommendationState = AiRecommendationUiState(
            isActive = activePlaybackSource == PlaybackSource.AI,
            errorMessage = errorMessage,
            statusLabel = aiRecommendationState.statusLabel,
            isDegraded = aiRecommendationState.isDegraded,
        )
    }

    private fun restoreCachedAiRecommendations(cached: List<AiRecommendedTrack>) {
        val normalizedTracks = cached.map { recommendation ->
            recommendation.copy(track = normalizeTrack(recommendation.track))
        }
        val queue = normalizedTracks.map { it.track }
        if (queue.isEmpty()) return

        val recentSeedIds = radioHistoryStore.loadRecentSeedIds()
        val session = RadioSessionState(
            sessionId = nextAiSessionId(),
            queuedRecommendations = normalizedTracks,
            usedSeedIds = recentSeedIds.toSet(),
            recentSeedIds = recentSeedIds,
        )
        radioSession = session
        latestCompletedRadioTrackId = null
        suppressedRadioCompletionTrackId = null
        activePlaybackSource = PlaybackSource.AI
        aiRecommendationState = aiRecommendationState.copy(
            isActive = true,
            isLoading = false,
            isLoadingMore = false,
            tracks = normalizedTracks,
            errorMessage = null,
            sourceFavoriteCount = favoritesState.tracks.size,
            statusLabel = session.statusLabel,
            isDegraded = false,
        )

        prepareTrackForPlayback(
            queue = queue,
            index = 0,
            playWhenReady = false,
            source = PlaybackSource.AI,
        )
    }

    private fun persistRadioRecommendations(recommendations: List<AiRecommendedTrack>) {
        val excludedTrackIds = radioSession?.let { session ->
            session.playedTrackIds + session.skippedTrackIds + session.unavailableTrackIds
        }.orEmpty()
        val pending = recommendations.filterNot { it.track.id in excludedTrackIds }
        if (pending.isEmpty()) {
            radioSessionStore.clearRecommendations()
        } else {
            radioSessionStore.saveRecommendations(pending)
        }
    }

    private fun evictRecommendationFromCache(trackId: String) {
        val session = radioSession ?: return
        val excludedTrackIds = session.playedTrackIds +
            session.skippedTrackIds +
            session.unavailableTrackIds +
            trackId
        val remaining = session.queuedRecommendations.filterNot { it.track.id in excludedTrackIds }
        if (remaining.isEmpty()) {
            radioSessionStore.clearRecommendations()
        } else {
            persistRadioRecommendations(remaining)
        }
    }

    private fun mergeSearchResults(
        existing: List<Track>,
        incoming: List<Track>,
    ): List<Track> {
        if (incoming.isEmpty()) return existing

        val seenKeys = existing.map(::searchDedupKey).toMutableSet()
        return buildList(existing.size + incoming.size) {
            addAll(existing)
            incoming.forEach { track ->
                val dedupKey = searchDedupKey(track)
                if (dedupKey.isBlank() || seenKeys.add(dedupKey)) {
                    add(track)
                }
            }
        }
    }

    private fun searchDedupKey(track: Track): String {
        val normalizedTitle = track.title.lowercase().filter { it.isLetterOrDigit() }
        if (normalizedTitle.isBlank()) return track.id

        val normalizedArtist = track.artist
            .split(',', '、', '/', '&')
            .firstOrNull()
            .orEmpty()
            .lowercase()
            .filter { it.isLetterOrDigit() }

        return "$normalizedTitle::$normalizedArtist"
    }

    private fun String.radioArtistKey(): String {
        return split(',', '、', '/', '&')
            .firstOrNull()
            .orEmpty()
            .trim()
            .lowercase()
    }

    private fun loadLyricsForCurrentTrack(force: Boolean = false) {
        val currentTrack = playbackState.currentTrack
        if (currentTrack == null) {
            lyricsState = lyricsState.copy(
                isVisible = true,
                trackId = null,
                isLoading = false,
                credits = emptyList(),
                lines = emptyList(),
                errorMessage = "先选择一首歌再看歌词。",
            )
            return
        }

        loadLyricsForTrack(currentTrack, force)
    }

    private fun loadLyricsForTrack(
        track: Track,
        force: Boolean = false,
    ) {
        val normalizedTrack = track.withCanonicalIdentity()
        if (normalizedTrack.id.isBlank()) {
            lyricsState = lyricsState.copy(
                isVisible = true,
                trackId = null,
                isLoading = false,
                credits = emptyList(),
                lines = emptyList(),
                errorMessage = "当前歌曲没有歌词信息。",
            )
            return
        }

        if (!force) {
            lyricsCache[normalizedTrack.id]?.let { cachedLyrics ->
                lyricsState = lyricsState.copy(
                    isVisible = true,
                    trackId = normalizedTrack.id,
                    isLoading = false,
                    credits = cachedLyrics.credits,
                    lines = cachedLyrics.lines,
                    errorMessage = if (cachedLyrics.lines.isEmpty()) "暂无歌词" else null,
                )
                return
            }
        }

        val requestId = ++latestLyricsRequestId
        lyricsState = lyricsState.copy(
            isVisible = true,
            trackId = normalizedTrack.id,
            isLoading = true,
            credits = emptyList(),
            lines = emptyList(),
            errorMessage = null,
        )

        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    musicLibraryRepository.fetchLyrics(normalizedTrack)
                }
            }.onSuccess { rawLyrics ->
                if (requestId != latestLyricsRequestId) return@onSuccess
                val content = parseLyricsContent(rawLyrics.orEmpty())
                lyricsCache[normalizedTrack.id] = content
                lyricsState = lyricsState.copy(
                    isVisible = true,
                    trackId = normalizedTrack.id,
                    isLoading = false,
                    credits = content.credits,
                    lines = content.lines,
                    errorMessage = if (content.lines.isEmpty()) "暂无歌词" else null,
                )
            }.onFailure {
                if (requestId != latestLyricsRequestId) return@onFailure
                lyricsState = lyricsState.copy(
                    isVisible = true,
                    trackId = normalizedTrack.id,
                    isLoading = false,
                    credits = emptyList(),
                    lines = emptyList(),
                    errorMessage = it.message ?: "歌词加载失败，请稍后重试。",
                )
            }
        }
    }

    private fun parseLyricsContent(rawLyrics: String): LyricsContent {
        if (rawLyrics.isBlank()) return LyricsContent(emptyList(), emptyList())

        val parsedLines = rawLyrics
            .lineSequence()
            .flatMap { rawLine ->
                val text = rawLine.replace(LYRIC_TIMESTAMP_REGEX, "").trim()
                if (text.isBlank()) return@flatMap emptySequence()

                val timestamps = LYRIC_TIMESTAMP_REGEX.findAll(rawLine).toList()
                if (timestamps.isEmpty()) return@flatMap emptySequence()

                timestamps.asSequence().map { match ->
                    LyricLine(
                        timestampMs = parseTimestampMs(match),
                        text = text,
                    )
                }
            }
            .sortedBy { it.timestampMs }
            .toList()

        if (parsedLines.isEmpty()) return LyricsContent(emptyList(), emptyList())

        val credits = mutableListOf<LyricCredit>()
        val lyricLines = mutableListOf<LyricLine>()
        var collectingCredits = true

        parsedLines.forEach { line ->
            val credit = line.toLyricCredit()
            if (collectingCredits && credit != null) {
                credits += credit
            } else {
                collectingCredits = false
                lyricLines += line
            }
        }

        val fallbackLines = if (lyricLines.isEmpty()) {
            parsedLines.filter { it.toLyricCredit() == null }
        } else {
            lyricLines
        }

        return LyricsContent(
            credits = credits.take(4),
            lines = fallbackLines,
        )
    }

    private fun parseTimestampMs(match: MatchResult): Long {
        val minutes = match.groupValues.getOrNull(1)?.toLongOrNull() ?: 0L
        val seconds = match.groupValues.getOrNull(2)?.toLongOrNull() ?: 0L
        val rawFraction = match.groupValues.getOrNull(3).orEmpty()
        val fractionMs = when (rawFraction.length) {
            1 -> rawFraction.toLongOrNull()?.times(100L) ?: 0L
            2 -> rawFraction.toLongOrNull()?.times(10L) ?: 0L
            else -> rawFraction.take(3).toLongOrNull() ?: 0L
        }
        return (minutes * 60_000L) + (seconds * 1_000L) + fractionMs
    }

    private fun LyricLine.toLyricCredit(): LyricCredit? {
        val separatorIndex = text.indexOfAny(charArrayOf(':', '：'))
        if (separatorIndex <= 0 || separatorIndex >= text.lastIndex) return null

        val role = text.substring(0, separatorIndex).trim().replace(" ", "")
        val name = text.substring(separatorIndex + 1).trim()
        if (role !in LYRIC_CREDIT_ROLES || name.isBlank()) return null

        return LyricCredit(
            role = role,
            name = name,
        )
    }

    private fun emitPlayerCommand(command: PlayerCommand) {
        when (command) {
            is PlayerCommand.LoadTrack -> {
                playerCommandQueue.clear()
                playerCommandQueue.addLast(command)
            }
            is PlayerCommand.UpdateQueue -> {
                val existingIndex = playerCommandQueue.indexOfFirst { it is PlayerCommand.UpdateQueue }
                if (existingIndex >= 0) {
                    playerCommandQueue[existingIndex] = command
                } else {
                    playerCommandQueue.addLast(command)
                }
            }
            is PlayerCommand.SetPlayWhenReady,
            is PlayerCommand.SeekTo,
            -> {
                playerCommandQueue.addLast(command)
            }
        }
        syncPendingPlayerCommand()
    }

    private fun syncPendingPlayerCommand() {
        pendingPlayerCommand = playerCommandQueue.firstOrNull()
    }

    private fun nextPlayerCommandId(): Long {
        latestPlayerCommandId += 1L
        return latestPlayerCommandId
    }
}
