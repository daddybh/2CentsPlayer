package com.twocents.player.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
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
import com.twocents.player.ui.theme.SurfacePrimary
import com.twocents.player.ui.theme.SurfaceSecondary
import com.twocents.player.ui.theme.TextPrimary
import com.twocents.player.ui.theme.TextSecondary
import com.twocents.player.ui.theme.TextTertiary

@Composable
internal fun ListeningHomeScreen(
    playbackState: PlaybackState,
    favoriteTracks: List<Track>,
    isRadioActive: Boolean,
    isRadioLoading: Boolean,
    radioStatusLabel: String?,
    radioErrorMessage: String?,
    onOpenSearch: () -> Unit,
    onOpenCharts: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleRadio: () -> Unit,
    onSelectFavorite: (Track) -> Unit,
    onSelectQueueTrack: (Int) -> Unit,
    modifier: Modifier = Modifier,
    radioSteerLabel: String? = null,
    onSelectSteer: (String?) -> Unit = {},
    onCustomSteer: (String) -> Unit = {},
) {
    val upcoming = remember(playbackState.playlist, playbackState.currentIndex, isRadioActive) {
        upcomingTracks(
            playlist = playbackState.playlist,
            currentIndex = playbackState.currentIndex,
            wrapsAtEnd = !isRadioActive,
        )
    }
    val favoritePreview = remember(favoriteTracks) { favoriteTracks.take(10) }
    val upcomingPreview = remember(upcoming) { upcoming.take(4) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MidnightBackground,
                        DeepOceanBackground,
                        MidnightBackground,
                    ),
                ),
            ),
    ) {
        HomeAmbientBackdrop(isPlaying = playbackState.isPlaying)

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 20.dp,
                    top = 18.dp,
                    end = 20.dp,
                    bottom = 14.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
            item(key = "home-header") {
                HomeHeader(
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.widthIn(max = 720.dp),
                )
            }

            item(key = "home-search") {
                SearchEntry(
                    onClick = onOpenSearch,
                    modifier = Modifier.widthIn(max = 720.dp),
                )
            }

            item(key = "home-radio") {
                ListeningSessionCard(
                    isActive = isRadioActive,
                    isLoading = isRadioLoading,
                    hasFavorites = favoriteTracks.isNotEmpty(),
                    statusLabel = radioStatusLabel,
                    errorMessage = radioErrorMessage,
                    onClick = onToggleRadio,
                    modifier = Modifier.widthIn(max = 720.dp),
                )
            }

            if (favoriteTracks.isNotEmpty()) {
                item(key = "home-steer") {
                    RadioSteerChips(
                        selectedLabel = radioSteerLabel,
                        onSelect = onSelectSteer,
                        onCustom = onCustomSteer,
                        modifier = Modifier.widthIn(max = 720.dp),
                    )
                }
            }

            item(key = "home-shortcuts") {
                DiscoveryShortcuts(
                    favoriteCount = favoriteTracks.size,
                    onOpenCharts = onOpenCharts,
                    onOpenLibrary = onOpenLibrary,
                    modifier = Modifier.widthIn(max = 720.dp),
                )
            }

            item(key = "home-favorites-heading") {
                SectionHeading(
                    eyebrow = "为你保留",
                    title = "喜欢的声音",
                    actionLabel = if (favoriteTracks.isEmpty()) null else "查看全部",
                    onAction = onOpenLibrary,
                    modifier = Modifier.widthIn(max = 720.dp),
                )
            }

            item(key = "home-favorites") {
                if (favoriteTracks.isEmpty()) {
                    EmptyFavoritesCard(
                        onOpenSearch = onOpenSearch,
                        modifier = Modifier.widthIn(max = 720.dp),
                    )
                } else {
                    FavoriteCarousel(
                        tracks = favoritePreview,
                        onSelectTrack = onSelectFavorite,
                        modifier = Modifier.widthIn(max = 720.dp),
                    )
                }
            }

            if (upcoming.isNotEmpty()) {
                item(key = "home-queue-heading") {
                    SectionHeading(
                        eyebrow = "不中断的节奏",
                        title = "接下来播放",
                        modifier = Modifier.widthIn(max = 720.dp),
                    )
                }

                items(
                    items = upcomingPreview,
                    key = { (index, track) -> "queue-$index-${track.id}" },
                ) { (index, track) ->
                    QueuePreviewRow(
                        track = track,
                        queueIndex = index,
                        onClick = { onSelectQueueTrack(index) },
                        modifier = Modifier.widthIn(max = 720.dp),
                    )
                }
            }
            }
    }
}

@Composable
private fun HomeAmbientBackdrop(isPlaying: Boolean) {
    val strength = if (isPlaying) 0.22f else 0.13f
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .size(340.dp)
                .align(Alignment.TopEnd)
                .blur(100.dp)
                .background(
                    Brush.radialGradient(
                        listOf(AccentSky.copy(alpha = strength), Color.Transparent),
                    ),
                ),
        )
        Box(
            modifier = Modifier
                .size(300.dp)
                .align(Alignment.CenterStart)
                .blur(110.dp)
                .background(
                    Brush.radialGradient(
                        listOf(AccentCoral.copy(alpha = strength * 0.48f), Color.Transparent),
                    ),
                ),
        )
    }
}

@Composable
private fun HomeHeader(
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(AccentMint),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "2¢",
                        style = MaterialTheme.typography.titleMedium,
                        color = MidnightBackground,
                        fontWeight = FontWeight.Black,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "2CENTS",
                        style = MaterialTheme.typography.labelLarge,
                        color = AccentMint,
                    )
                    Text(
                        text = "你的私人声场",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextTertiary,
                    )
                }
            }

            Surface(
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                color = SurfaceSecondary.copy(alpha = 0.82f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
            ) {
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "打开推荐设置",
                        tint = TextSecondary,
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "今天，想听点什么？",
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.displayMedium,
                color = TextPrimary,
            )
            Text(
                text = "从一首熟悉的歌，走到下一次心动。",
                style = MaterialTheme.typography.bodyLarge,
                color = TextSecondary,
            )
        }
    }
}

@Composable
private fun SearchEntry(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp),
        shape = RoundedCornerShape(20.dp),
        color = Color.White.copy(alpha = 0.07f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.09f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    role = Role.Button,
                    onClickLabel = "搜索歌曲、歌手或专辑",
                    onClick = onClick,
                )
                .padding(horizontal = 18.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = AccentSky,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = "搜索歌名、歌手或专辑",
                style = MaterialTheme.typography.bodyLarge,
                color = TextTertiary,
            )
        }
    }
}

@Composable
private fun ListeningSessionCard(
    isActive: Boolean,
    isLoading: Boolean,
    hasFavorites: Boolean,
    statusLabel: String?,
    errorMessage: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = when {
        isLoading -> "正在调出你的声场"
        isActive -> "这一站，只为你播放"
        !hasFavorites -> "先留下几首喜欢的歌"
        errorMessage != null -> "换一条路，再出发"
        else -> "从喜欢出发，继续探索"
    }
    val supportingText = when {
        isLoading -> statusLabel ?: "正在挑选第一首歌"
        isActive -> statusLabel ?: "会根据收藏和跳过持续调整"
        !hasFavorites -> "收藏会成为你的第一组推荐线索"
        errorMessage != null -> errorMessage
        else -> "让探索电台接管接下来的播放"
    }
    val action = when {
        isLoading -> "准备中"
        isActive -> "结束电台"
        !hasFavorites -> "去找音乐"
        errorMessage != null -> "重新尝试"
        else -> "开始播放"
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 220.dp)
            .semantics {
                liveRegion = LiveRegionMode.Polite
                stateDescription = when {
                    isLoading -> "正在准备"
                    isActive -> "播放中"
                    errorMessage != null -> "需要重试"
                    else -> "未开始"
                }
            },
        shape = RoundedCornerShape(32.dp),
        color = Color.Transparent,
        border = BorderStroke(1.dp, AccentSky.copy(alpha = 0.23f)),
        shadowElevation = 14.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(
                            SurfaceElevated,
                            SurfaceSecondary,
                            AccentCoral.copy(alpha = 0.28f),
                        ),
                    ),
                )
                .clickable(
                    enabled = !isLoading,
                    role = Role.Button,
                    onClickLabel = action,
                    onClick = onClick,
                )
                .padding(24.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(190.dp)
                    .align(Alignment.CenterEnd)
                    .blur(12.dp)
                    .background(
                        Brush.radialGradient(
                            listOf(
                                AccentSky.copy(alpha = 0.32f),
                                Color.Transparent,
                            ),
                        ),
                    ),
            )

            Column(
                modifier = Modifier.fillMaxWidth(0.76f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (isActive) Icons.Default.GraphicEq else Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = AccentMint,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (isActive) "探索电台播放中" else "你的探索电台",
                        style = MaterialTheme.typography.labelLarge,
                        color = AccentMint,
                    )
                }

                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = supportingText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isActive) Color.White.copy(alpha = 0.08f) else AccentMint,
                    border = if (isActive) {
                        BorderStroke(1.dp, Color.White.copy(alpha = 0.12f))
                    } else {
                        null
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 15.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = if (isActive) TextPrimary else MidnightBackground,
                            )
                        } else {
                            Icon(
                                imageVector = if (isActive) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = if (isActive) TextPrimary else MidnightBackground,
                            )
                        }
                        Text(
                            text = action,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isActive) TextPrimary else MidnightBackground,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscoveryShortcuts(
    favoriteCount: Int,
    onOpenCharts: () -> Unit,
    onOpenLibrary: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val useStackedLayout = LocalDensity.current.fontScale >= 1.5f
    if (useStackedLayout) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ShortcutCard(
                icon = Icons.Default.Leaderboard,
                title = "发现榜单",
                supportingText = "热门与全球趋势",
                accent = AccentGold,
                onClick = onOpenCharts,
                modifier = Modifier.fillMaxWidth(),
            )
            ShortcutCard(
                icon = Icons.Default.Favorite,
                title = "我的收藏",
                supportingText = "$favoriteCount 首已收藏",
                accent = AccentCoral,
                onClick = onOpenLibrary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ShortcutCard(
                icon = Icons.Default.Leaderboard,
                title = "发现榜单",
                supportingText = "热门与全球趋势",
                accent = AccentGold,
                onClick = onOpenCharts,
                modifier = Modifier.weight(1f),
            )
            ShortcutCard(
                icon = Icons.Default.Favorite,
                title = "我的收藏",
                supportingText = "$favoriteCount 首已收藏",
                accent = AccentCoral,
                onClick = onOpenLibrary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ShortcutCard(
    icon: ImageVector,
    title: String,
    supportingText: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.heightIn(min = 126.dp),
        shape = RoundedCornerShape(24.dp),
        color = SurfacePrimary.copy(alpha = 0.9f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clickable(role = Role.Button, onClick = onClick)
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(21.dp),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary,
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

@Composable
private fun SectionHeading(
    eyebrow: String,
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = eyebrow,
                style = MaterialTheme.typography.labelMedium,
                color = AccentSky,
            )
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                color = TextPrimary,
            )
        }
        if (actionLabel != null && onAction != null) {
            Text(
                text = actionLabel,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium,
                color = AccentMint,
            )
        }
    }
}

@Composable
private fun EmptyFavoritesCard(
    onOpenSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = SurfacePrimary.copy(alpha = 0.84f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onOpenSearch)
                .padding(18.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(AccentCoral.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.FavoriteBorder,
                    contentDescription = null,
                    tint = AccentCoral,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "这里还在等第一首歌",
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary,
                )
                Text(
                    text = "去搜索并点亮红心，推荐会从这里开始。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
            }
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = AccentMint,
            )
        }
    }
}

@Composable
private fun FavoriteCarousel(
    tracks: List<Track>,
    onSelectTrack: (Track) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(end = 20.dp),
    ) {
        items(tracks, key = { it.id }) { track ->
            FavoriteArtworkCard(
                track = track,
                onClick = { onSelectTrack(track) },
            )
        }
    }
}

@Composable
private fun FavoriteArtworkCard(
    track: Track,
    onClick: () -> Unit,
) {
    val cardWidth = if (LocalDensity.current.fontScale >= 1.5f) 196.dp else 148.dp
    Column(
        modifier = Modifier
            .width(cardWidth)
            .clip(RoundedCornerShape(20.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = "播放 ${track.title}",
                onClick = onClick,
            )
            .padding(bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Artwork(
            coverUrl = track.coverUrl,
            contentDescription = null,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            cornerRadius = 22.dp,
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
    }
}

@Composable
private fun QueuePreviewRow(
    track: Track,
    queueIndex: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = "播放 ${track.title}",
                onClick = onClick,
            )
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(
            coverUrl = track.coverUrl,
            contentDescription = null,
            modifier = Modifier.size(54.dp),
            cornerRadius = 16.dp,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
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
        Text(
            text = formatListeningTime(track.durationMs),
            style = MaterialTheme.typography.labelSmall,
            color = TextTertiary,
        )
    }
}

private fun upcomingTracks(
    playlist: List<Track>,
    currentIndex: Int,
    wrapsAtEnd: Boolean,
): List<Pair<Int, Track>> {
    if (playlist.size <= 1) return emptyList()
    val safeIndex = currentIndex.coerceIn(0, playlist.lastIndex)
    val forward = ((safeIndex + 1)..playlist.lastIndex).map { index ->
        index to playlist[index]
    }
    if (!wrapsAtEnd) return forward

    val wrapped = (0 until safeIndex).map { index -> index to playlist[index] }
    return forward + wrapped
}
