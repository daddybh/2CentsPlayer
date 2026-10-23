package com.twocents.player.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.twocents.player.data.PlaybackState
import com.twocents.player.data.Track
import com.twocents.player.ui.theme.AccentCoral
import com.twocents.player.ui.theme.AccentMint
import com.twocents.player.ui.theme.AccentSky
import com.twocents.player.ui.theme.MidnightBackground
import com.twocents.player.ui.theme.SurfaceElevated
import com.twocents.player.ui.theme.SurfacePrimary
import com.twocents.player.ui.theme.TextPrimary
import com.twocents.player.ui.theme.TextSecondary
import com.twocents.player.ui.theme.TextTertiary

internal enum class PlayerDestination(
    val label: String,
    val icon: ImageVector,
) {
    HOME("首页", Icons.Default.Home),
    DISCOVER("发现", Icons.Default.Explore),
    SEARCH("搜索", Icons.Default.Search),
    LIBRARY("音乐库", Icons.Default.LibraryMusic),
}

@Composable
internal fun PlayerBottomDock(
    playbackState: PlaybackState,
    selectedDestination: PlayerDestination,
    onOpenHome: () -> Unit,
    onOpenCharts: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onPlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .widthIn(max = 760.dp)
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        playbackState.currentTrack?.let { track ->
            PersistentMiniPlayer(
                track = track,
                currentPositionMs = playbackState.currentPositionMs,
                isPlaying = playbackState.isPlaying,
                isPreparing = playbackState.isPreparing,
                onOpen = onOpenNowPlaying,
                onPlayPause = onPlayPause,
                onSkipNext = onSkipNext,
            )
        }

        PlayerNavigationBar(
            selectedDestination = selectedDestination,
            onOpenHome = onOpenHome,
            onOpenCharts = onOpenCharts,
            onOpenSearch = onOpenSearch,
            onOpenLibrary = onOpenLibrary,
        )
    }
}

@Composable
internal fun PersistentMiniPlayer(
    track: Track,
    currentPositionMs: Long,
    isPlaying: Boolean,
    isPreparing: Boolean,
    onOpen: () -> Unit,
    onPlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress = if (track.durationMs > 0L) {
        (currentPositionMs.toFloat() / track.durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .shadow(18.dp, RoundedCornerShape(24.dp)),
        shape = RoundedCornerShape(24.dp),
        color = SurfaceElevated.copy(alpha = 0.97f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.11f)),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color.White.copy(alpha = 0.08f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .fillMaxHeight()
                        .background(AccentMint),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "展开正在播放",
                        onClick = onOpen,
                    )
                    .padding(start = 10.dp, top = 9.dp, end = 4.dp, bottom = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(
                    coverUrl = track.coverUrl,
                    contentDescription = null,
                    modifier = Modifier.size(52.dp),
                    cornerRadius = 15.dp,
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(
                    modifier = Modifier
                        .size(48.dp)
                        .semantics {
                            contentDescription = when {
                                isPreparing -> "正在准备播放"
                                isPlaying -> "暂停"
                                else -> "播放"
                            }
                        },
                    onClick = onPlayPause,
                ) {
                    if (isPreparing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = AccentMint,
                        )
                    } else {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = TextPrimary,
                        )
                    }
                }
                IconButton(
                    modifier = Modifier.size(48.dp),
                    onClick = onSkipNext,
                ) {
                    Icon(
                        imageVector = Icons.Default.SkipNext,
                        contentDescription = "下一首",
                        tint = TextSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerNavigationBar(
    selectedDestination: PlayerDestination,
    onOpenHome: () -> Unit,
    onOpenCharts: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenLibrary: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp),
        shape = RoundedCornerShape(26.dp),
        color = SurfacePrimary.copy(alpha = 0.98f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
        shadowElevation = 18.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlayerDestination.entries.forEach { destination ->
                val selected = destination == selectedDestination
                val onClick = when (destination) {
                    PlayerDestination.HOME -> onOpenHome
                    PlayerDestination.DISCOVER -> onOpenCharts
                    PlayerDestination.SEARCH -> onOpenSearch
                    PlayerDestination.LIBRARY -> onOpenLibrary
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .sizeIn(minHeight = 52.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (selected) AccentMint.copy(alpha = 0.12f) else Color.Transparent)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = onClick,
                        )
                        .padding(horizontal = 4.dp, vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = destination.icon,
                        contentDescription = null,
                        tint = if (selected) AccentMint else TextTertiary,
                        modifier = Modifier.size(21.dp),
                    )
                    Text(
                        text = destination.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) AccentMint else TextTertiary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun Artwork(
    coverUrl: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    cornerRadius: Dp,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(
                Brush.linearGradient(
                    listOf(
                        AccentSky.copy(alpha = 0.92f),
                        AccentCoral.copy(alpha = 0.78f),
                        AccentMint.copy(alpha = 0.72f),
                    ),
                ),
            )
            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(cornerRadius)),
        contentAlignment = Alignment.Center,
    ) {
        if (coverUrl.isNotBlank()) {
            AsyncImage(
                model = coverUrl,
                contentDescription = contentDescription,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Icon(
                imageVector = Icons.Default.MusicNote,
                contentDescription = contentDescription,
                tint = MidnightBackground.copy(alpha = 0.78f),
                modifier = Modifier.fillMaxSize(0.28f),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.16f)),
                    ),
                ),
        )
    }
}

internal fun formatListeningTime(milliseconds: Long): String {
    val totalSeconds = milliseconds.coerceAtLeast(0L) / 1_000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%d:%02d".format(minutes, seconds)
}
