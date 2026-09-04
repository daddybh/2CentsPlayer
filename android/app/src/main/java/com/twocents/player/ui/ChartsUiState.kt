package com.twocents.player.ui

import com.twocents.player.data.MusicChart
import com.twocents.player.data.MusicChartCategory
import com.twocents.player.data.Track

data class ChartsUiState(
    val isVisible: Boolean = false,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val charts: List<MusicChart> = emptyList(),
    val selectedCategory: MusicChartCategory = MusicChartCategory.ALL,
    val selectedChart: MusicChart? = null,
    val isLoadingTracks: Boolean = false,
    val tracks: List<Track> = emptyList(),
    val errorMessage: String? = null,
    val tracksErrorMessage: String? = null,
    val lastSyncedAtMillis: Long? = null,
)
