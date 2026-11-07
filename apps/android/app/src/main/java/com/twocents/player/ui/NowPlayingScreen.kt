package com.twocents.player.ui

import android.animation.ValueAnimator
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Subject
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.twocents.player.data.PlaybackState
import com.twocents.player.data.Track
import com.twocents.player.ui.theme.AccentCoral
import com.twocents.player.ui.theme.AccentGold
import com.twocents.player.ui.theme.AccentMint
import com.twocents.player.ui.theme.AccentSky
import com.twocents.player.ui.theme.DeepOceanBackground
import com.twocents.player.ui.theme.MidnightBackground
import com.twocents.player.ui.theme.SurfaceElevated
import com.twocents.player.ui.theme.TextMuted
import com.twocents.player.ui.theme.TextPrimary
import com.twocents.player.ui.theme.TextSecondary
import com.twocents.player.ui.theme.TextTertiary

@Composable
internal fun NowPlayingOverlay(
    visible: Boolean,
    playbackState: PlaybackState,
    isFavorite: Boolean,
    isRadioActive: Boolean,
    isRadioLoading: Boolean,
    hasFavorites: Boolean,
    recommendationReason: String?,
    isCovered: Boolean,
    onClose: () -> Unit,
    onSeek: (Long) -> Unit,
    onPlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleRadio: () -> Unit,
    onOpenLyrics: () -> Unit,
    onDislikeRecommendation: () -> Unit,
    onOpenArtist: (String) -> Unit,
) {
    val motionEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    AnimatedVisibility(
        visible = visible && playbackState.currentTrack != null,
        enter = if (motionEnabled) {
            slideInVertically(
                animationSpec = tween(360, easing = FastOutSlowInEasing),
                initialOffsetY = { it },
            ) + fadeIn(tween(220))
        } else {
            EnterTransition.None
        },
        exit = if (motionEnabled) {
            slideOutVertically(
                animationSpec = tween(300, easing = FastOutSlowInEasing),
                targetOffsetY = { it },
            ) + fadeOut(tween(180))
        } else {
            ExitTransition.None
        },
    ) {
        playbackState.currentTrack?.let { track ->
            NowPlayingScreen(
                track = track,
                playbackState = playbackState,
                isFavorite = isFavorite,
                isRadioActive = isRadioActive,
                isRadioLoading = isRadioLoading,
                hasFavorites = hasFavorites,
                recommendationReason = recommendationReason,
                backHandlerEnabled = visible && !isCovered,
                semanticsVisible = visible && !isCovered,
                onClose = onClose,
                onSeek = onSeek,
                onPlayPause = onPlayPause,
                onSkipNext = onSkipNext,
                onSkipPrevious = onSkipPrevious,
                onToggleFavorite = onToggleFavorite,
                onToggleRadio = onToggleRadio,
                onOpenLyrics = onOpenLyrics,
                onDislikeRecommendation = onDislikeRecommendation,
                onOpenArtist = onOpenArtist,
            )
        }
    }
}

@Composable
private fun NowPlayingScreen(
    track: Track,
    playbackState: PlaybackState,
    isFavorite: Boolean,
    isRadioActive: Boolean,
    isRadioLoading: Boolean,
    hasFavorites: Boolean,
    recommendationReason: String?,
    backHandlerEnabled: Boolean,
    semanticsVisible: Boolean,
    onClose: () -> Unit,
    onSeek: (Long) -> Unit,
    onPlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleRadio: () -> Unit,
    onOpenLyrics: () -> Unit,
    onDislikeRecommendation: () -> Unit,
    onOpenArtist: (String) -> Unit,
) {
    BackHandler(enabled = backHandlerEnabled, onBack = onClose)

    val actualDuration = track.durationMs.coerceAtLeast(0L)
    val playbackProgress = if (actualDuration > 0L) {
        (playbackState.currentPositionMs.toFloat() / actualDuration).coerceIn(0f, 1f)
    } else {
        0f
    }
    var isSeeking by remember(track.id) { mutableStateOf(false) }
    var seekProgress by remember(track.id) { mutableFloatStateOf(playbackProgress) }
    val shownProgress = if (isSeeking) seekProgress else playbackProgress

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        SurfaceElevated,
                        DeepOceanBackground,
                        MidnightBackground,
                    ),
                ),
            )
            .then(
                if (semanticsVisible) {
                    Modifier.semantics { paneTitle = "正在播放" }
                } else {
                    Modifier.clearAndSetSemantics { }
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .size(420.dp)
                .align(Alignment.TopCenter)
                .blur(96.dp)
                .background(
                    Brush.radialGradient(
                        listOf(AccentSky.copy(alpha = 0.26f), Color.Transparent),
                    ),
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 22.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            run {
                Row(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayerCircleButton(
                        icon = Icons.Default.KeyboardArrowDown,
                        contentDescription = "收起正在播放",
                        onClick = onClose,
                    )
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "正在播放",
                            style = MaterialTheme.typography.labelLarge,
                            color = TextPrimary,
                        )
                        Text(
                            text = queuePositionLabel(
                                playbackState.currentIndex,
                                playbackState.playlist.size,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextTertiary,
                        )
                    }
                    PlayerCircleButton(
                        icon = if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        contentDescription = if (isFavorite) "取消收藏" else "收藏歌曲",
                        tint = if (isFavorite) AccentCoral else TextSecondary,
                        onClick = onToggleFavorite,
                    )
                }
            }

            BoxWithConstraints(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                val artworkSize = minOf(maxWidth, maxHeight, 360.dp)
                Artwork(
                    coverUrl = track.coverUrl,
                    contentDescription = "${track.title} 封面",
                    modifier = Modifier.size(artworkSize)
                        .shadow(16.dp, RoundedCornerShape(24.dp)),
                    cornerRadius = 24.dp,
                )
            }

            run {
                Column(
                    modifier = Modifier
                        .widthIn(max = 620.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = track.title,
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                        color = TextPrimary,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    LazyRow(horizontalArrangement = Arrangement.Center) {
                        track.artist.split(",", "，", " / ").map { it.trim() }
                            .filter { it.isNotEmpty() }.forEach { artistName ->
                                item {
                                    Text(
                                        text = artistName,
                                        modifier = Modifier.clickable(role = Role.Button) { onOpenArtist(artistName) }
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = AccentMint,
                                        maxLines = 1,
                                    )
                                }
                            }
                    }
                    if (track.album.isNotBlank()) {
                        Text(
                            text = track.album,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextTertiary,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            run {
                Text(
                    text = playbackState.audioQuality?.summary
                        ?: if (playbackState.isPreparing) "正在识别音质…" else "音质信息暂不可用",
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "实际音质：${playbackState.audioQuality?.summary ?: "暂未识别"}" },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (playbackState.audioQuality != null) AccentMint else TextTertiary,
                    textAlign = TextAlign.Center,
                )
            }

            run {
                Column(
                    modifier = Modifier
                        .widthIn(max = 620.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Slider(
                        value = shownProgress,
                        onValueChange = {
                            isSeeking = true
                            seekProgress = it
                        },
                        onValueChangeFinished = {
                            onSeek((seekProgress * actualDuration).toLong())
                            isSeeking = false
                        },
                        enabled = actualDuration > 0L,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics {
                                contentDescription = "播放进度 ${formatListeningTime((shownProgress * actualDuration).toLong())}，共 ${formatListeningTime(actualDuration)}"
                            },
                        colors = SliderDefaults.colors(
                            thumbColor = AccentMint,
                            activeTrackColor = AccentMint,
                            inactiveTrackColor = Color.White.copy(alpha = 0.12f),
                        ),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = formatListeningTime((shownProgress * actualDuration).toLong()),
                            style = MaterialTheme.typography.labelSmall,
                            color = TextTertiary,
                        )
                        Text(
                            text = formatListeningTime(actualDuration),
                            style = MaterialTheme.typography.labelSmall,
                            color = TextTertiary,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PlayerTransportButton(
                            icon = Icons.Default.SkipPrevious,
                            contentDescription = "上一首",
                            onClick = onSkipPrevious,
                        )
                        Surface(
                            modifier = Modifier.size(64.dp),
                            shape = CircleShape,
                            color = AccentMint,
                            shadowElevation = 16.dp,
                        ) {
                            IconButton(
                                modifier = Modifier.semantics {
                                    contentDescription = when {
                                        playbackState.isPreparing -> "正在准备播放"
                                        playbackState.isPlaying -> "暂停"
                                        else -> "播放"
                                    }
                                },
                                onClick = onPlayPause,
                            ) {
                                if (playbackState.isPreparing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(26.dp),
                                        strokeWidth = 3.dp,
                                        color = MidnightBackground,
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (playbackState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = MidnightBackground,
                                        modifier = Modifier.size(34.dp),
                                    )
                                }
                            }
                        }
                        PlayerTransportButton(
                            icon = Icons.Default.SkipNext,
                            contentDescription = "下一首",
                            onClick = onSkipNext,
                        )
                    }
                }
            }

            run {
                NowPlayingActions(
                    isRadioActive = isRadioActive,
                    isRadioLoading = isRadioLoading,
                    hasFavorites = hasFavorites,
                    onOpenLyrics = onOpenLyrics,
                    onToggleRadio = onToggleRadio,
                    modifier = Modifier.widthIn(max = 620.dp),
                )
            }

            playbackState.statusMessage?.let { message ->
                run {
                    Text(
                        text = message,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 620.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color = AccentGold,
                        textAlign = TextAlign.Center,
                    )
                }
            }

        }
    }
}

@Composable
private fun NowPlayingActions(
    isRadioActive: Boolean,
    isRadioLoading: Boolean,
    hasFavorites: Boolean,
    onOpenLyrics: () -> Unit,
    onToggleRadio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stacked = false
    val radioLabel = when {
        isRadioLoading -> "正在准备"
        isRadioActive -> "结束电台"
        else -> "探索电台"
    }

    if (stacked) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PlayerActionCard(
                icon = Icons.AutoMirrored.Filled.Subject,
                label = "查看歌词",
                supportingText = "跟随当前进度",
                onClick = onOpenLyrics,
                modifier = Modifier.fillMaxWidth(),
            )
            PlayerActionCard(
                icon = if (isRadioActive) Icons.Default.Pause else Icons.Default.Radio,
                label = radioLabel,
                supportingText = if (hasFavorites) "根据喜欢继续" else "需要先收藏",
                enabled = !isRadioLoading,
                onClick = onToggleRadio,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PlayerActionCard(
                icon = Icons.AutoMirrored.Filled.Subject,
                label = "查看歌词",
                supportingText = "跟随当前进度",
                onClick = onOpenLyrics,
                modifier = Modifier.weight(1f),
            )
            PlayerActionCard(
                icon = if (isRadioActive) Icons.Default.Pause else Icons.Default.Radio,
                label = radioLabel,
                supportingText = if (hasFavorites) "根据喜欢继续" else "需要先收藏",
                enabled = !isRadioLoading,
                onClick = onToggleRadio,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun RecommendationNote(
    reason: String,
    onDislike: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = AccentSky.copy(alpha = 0.09f),
        border = BorderStroke(1.dp, AccentSky.copy(alpha = 0.18f)),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 12.dp, end = 6.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = null,
                tint = AccentSky,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "为什么推荐这首",
                    style = MaterialTheme.typography.labelMedium,
                    color = AccentSky,
                )
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = "减少类似",
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClick = onDislike)
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
            )
        }
    }
}

@Composable
private fun PlayerCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color = TextSecondary,
) {
    Surface(
        modifier = Modifier.size(48.dp),
        shape = CircleShape,
        color = Color.White.copy(alpha = 0.07f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
    ) {
        IconButton(onClick = onClick) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
            )
        }
    }
}

@Composable
private fun PlayerTransportButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    IconButton(
        modifier = Modifier.size(56.dp),
        onClick = onClick,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = TextPrimary,
            modifier = Modifier.size(29.dp),
        )
    }
}

@Composable
private fun PlayerActionCard(
    icon: ImageVector,
    label: String,
    supportingText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Surface(
        modifier = modifier.height(64.dp),
        shape = RoundedCornerShape(20.dp),
        color = Color.White.copy(alpha = if (enabled) 0.06f else 0.035f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) AccentMint else TextMuted,
                modifier = Modifier.size(22.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (enabled) TextPrimary else TextMuted,
                )
                Text(
                    text = supportingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextTertiary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun queuePositionLabel(currentIndex: Int, queueSize: Int): String {
    if (queueSize <= 0) return "单曲"
    return "队列 ${currentIndex.coerceAtLeast(0) + 1} / $queueSize"
}
