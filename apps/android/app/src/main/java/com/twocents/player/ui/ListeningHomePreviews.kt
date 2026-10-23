package com.twocents.player.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.twocents.player.data.PlaybackState
import com.twocents.player.data.Track
import com.twocents.player.ui.theme.TwoCentsPlayerTheme

private val previewTracks = listOf(
    Track(
        id = "preview-1",
        title = "Summer Sequence",
        artist = "Brendah Murphy",
        album = "Misery Sequence",
        durationMs = 252_000L,
        isFavorite = true,
    ),
    Track(
        id = "preview-2",
        title = "Misty Morning",
        artist = "The Willow Club",
        album = "Slow Rooms",
        durationMs = 218_000L,
        isFavorite = true,
    ),
    Track(
        id = "preview-3",
        title = "After the Rain",
        artist = "Luna Park",
        album = "Soft Focus",
        durationMs = 196_000L,
        isFavorite = true,
    ),
)

@Preview(
    name = "Listening Home · Empty",
    widthDp = 390,
    heightDp = 844,
    showSystemUi = true,
)
@Composable
private fun EmptyListeningHomePreview() {
    TwoCentsPlayerTheme {
        ListeningHomeScreen(
            playbackState = PlaybackState(),
            favoriteTracks = emptyList(),
            isRadioActive = false,
            isRadioLoading = false,
            radioStatusLabel = null,
            radioErrorMessage = null,
            onOpenSearch = {},
            onOpenCharts = {},
            onOpenLibrary = {},
            onOpenSettings = {},
            onToggleRadio = {},
            onSelectFavorite = {},
            onSelectQueueTrack = {},
        )
    }
}

@Preview(
    name = "Listening Home · Playing",
    widthDp = 390,
    heightDp = 844,
    showSystemUi = true,
)
@Composable
private fun PlayingListeningHomePreview() {
    TwoCentsPlayerTheme {
        ListeningHomeScreen(
            playbackState = PlaybackState(
                currentTrack = previewTracks.first(),
                isPlaying = true,
                playWhenReady = true,
                currentPositionMs = 72_000L,
                playlist = previewTracks,
                currentIndex = 0,
            ),
            favoriteTracks = previewTracks,
            isRadioActive = true,
            isRadioLoading = false,
            radioStatusLabel = "正在根据你的反馈调整",
            radioErrorMessage = null,
            onOpenSearch = {},
            onOpenCharts = {},
            onOpenLibrary = {},
            onOpenSettings = {},
            onToggleRadio = {},
            onSelectFavorite = {},
            onSelectQueueTrack = {},
        )
    }
}
