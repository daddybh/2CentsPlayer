package com.twocents.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.twocents.player.data.MusicChart
import com.twocents.player.data.MusicArtist
import com.twocents.player.data.MusicChartCategory
import com.twocents.player.data.Track
import com.twocents.player.ui.theme.AccentCoral
import com.twocents.player.ui.theme.AccentGold
import com.twocents.player.ui.theme.AccentMint
import com.twocents.player.ui.theme.AccentSky
import com.twocents.player.ui.theme.FavoriteRed
import com.twocents.player.ui.theme.MidnightBackground
import com.twocents.player.ui.theme.SurfaceElevated
import com.twocents.player.ui.theme.SurfacePrimary
import com.twocents.player.ui.theme.SurfaceSecondary
import com.twocents.player.ui.theme.TextPrimary
import com.twocents.player.ui.theme.TextSecondary
import com.twocents.player.ui.theme.TextTertiary

private val ChartsPanelShape = RoundedCornerShape(28.dp)
private val ChartsCardShape = RoundedCornerShape(24.dp)
private val ChartsPillShape = RoundedCornerShape(999.dp)

@Composable
fun ChartsPage(
    state: ChartsUiState,
    currentTrackId: String?,
    onNavigateBack: () -> Unit,
    onRefresh: () -> Unit,
    onCategorySelected: (MusicChartCategory) -> Unit,
    onChartSelected: (MusicChart) -> Unit,
    onArtistSelected: (MusicArtist) -> Unit,
    onDiscoverArtistsSelected: (Boolean) -> Unit,
    onRetryChartTracks: () -> Unit,
    onPlayAll: () -> Unit,
    onSelectTrack: (Track) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    modifier: Modifier = Modifier,
    backHandlerEnabled: Boolean = true,
) {
    BackHandler(enabled = backHandlerEnabled, onBack = onNavigateBack)

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ChartsTopBar(
            isShowingDetail = state.selectedChart != null || state.selectedArtist != null,
            isArtistDetail = state.selectedArtist != null,
            isRefreshing = if (state.showArtists) state.isLoadingArtists else state.isRefreshing,
            onNavigateBack = onNavigateBack,
            onRefresh = onRefresh,
        )

        if (state.selectedChart == null && state.selectedArtist == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(false to "榜单", true to "歌手").forEach { (artists, label) ->
                    TextButton(onClick = { onDiscoverArtistsSelected(artists) }) {
                        Text(label, color = if (state.showArtists == artists) AccentMint else TextSecondary,
                            style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
            if (state.showArtists) {
                ArtistsCatalog(state, onRefresh, onArtistSelected, Modifier.weight(1f))
            } else {
                ChartsCatalog(
                    state = state,
                    onRefresh = onRefresh,
                    onCategorySelected = onCategorySelected,
                    onChartSelected = onChartSelected,
                    modifier = Modifier.weight(1f),
                )
            }
        } else if (state.selectedArtist != null) {
            ArtistDetail(state, currentTrackId, onRetryChartTracks, onPlayAll, onSelectTrack, onToggleFavorite, Modifier.weight(1f))
        } else {
            ChartDetail(
                state = state,
                currentTrackId = currentTrackId,
                onRetry = onRetryChartTracks,
                onPlayAll = onPlayAll,
                onSelectTrack = onSelectTrack,
                onToggleFavorite = onToggleFavorite,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ChartsTopBar(
    isShowingDetail: Boolean,
    isArtistDetail: Boolean,
    isRefreshing: Boolean,
    onNavigateBack: () -> Unit,
    onRefresh: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onNavigateBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = if (isShowingDetail) "返回发现列表" else "返回听音室",
                tint = TextSecondary,
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (isArtistDetail) "歌手详情" else if (isShowingDetail) "榜单详情" else "发现",
                style = MaterialTheme.typography.titleLarge,
                color = TextPrimary,
            )
            Text(
                text = "网易云在线数据",
                style = MaterialTheme.typography.bodySmall,
                color = TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (!isShowingDetail) {
            Surface(
                modifier = Modifier.size(44.dp),
                shape = CircleShape,
                color = SurfaceSecondary.copy(alpha = 0.74f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
            ) {
                IconButton(
                    onClick = onRefresh,
                    enabled = !isRefreshing,
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = AccentMint,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "刷新发现列表",
                            tint = TextPrimary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChartsCatalog(
    state: ChartsUiState,
    onRefresh: () -> Unit,
    onCategorySelected: (MusicChartCategory) -> Unit,
    onChartSelected: (MusicChart) -> Unit,
    modifier: Modifier = Modifier,
) {
    val visibleCharts = state.charts.filter { chart ->
        state.selectedCategory == MusicChartCategory.ALL || chart.category == state.selectedCategory
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(end = 12.dp),
        ) {
            items(MusicChartCategory.entries, key = { it.name }) { category ->
                ChartCategoryPill(
                    category = category,
                    isSelected = category == state.selectedCategory,
                    count = if (category == MusicChartCategory.ALL) {
                        state.charts.size
                    } else {
                        state.charts.count { it.category == category }
                    },
                    onClick = { onCategorySelected(category) },
                )
            }
        }

        when {
            state.isLoading && state.charts.isEmpty() -> {
                ChartsMessageCard(
                    icon = Icons.Default.Leaderboard,
                    title = "正在同步榜单",
                    body = "正在从线上获取最新榜单和热门歌曲。",
                    showProgress = true,
                )
            }

            state.errorMessage != null && state.charts.isEmpty() -> {
                ChartsMessageCard(
                    icon = Icons.Default.Refresh,
                    title = "榜单加载失败",
                    body = state.errorMessage,
                    actionLabel = "重新加载",
                    onAction = onRefresh,
                )
            }

            visibleCharts.isEmpty() -> {
                ChartsMessageCard(
                    icon = Icons.Default.MusicNote,
                    title = "这个分类暂时没有榜单",
                    body = "切换到其他分类看看。",
                )
            }

            else -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${state.selectedCategory.label}榜单",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary,
                        )
                        Text(
                            text = "${visibleCharts.size} 个 · 已在线同步",
                            style = MaterialTheme.typography.labelMedium,
                            color = AccentMint,
                        )
                    }
                    state.errorMessage?.let { message ->
                        Text(
                            text = "刷新失败，正在显示上次结果：$message",
                            style = MaterialTheme.typography.bodySmall,
                            color = AccentCoral,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    items(visibleCharts, key = { it.id }) { chart ->
                        MusicChartCard(
                            chart = chart,
                            onClick = { onChartSelected(chart) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChartCategoryPill(
    category: MusicChartCategory,
    isSelected: Boolean,
    count: Int,
    onClick: () -> Unit,
) {
    Surface(
        shape = ChartsPillShape,
        color = if (isSelected) AccentMint else SurfaceSecondary.copy(alpha = 0.62f),
        border = BorderStroke(
            1.dp,
            if (isSelected) AccentMint else Color.White.copy(alpha = 0.08f),
        ),
    ) {
        Row(
            modifier = Modifier
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isSelected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = MidnightBackground,
                    modifier = Modifier.size(15.dp),
                )
            }
            Text(
                text = "${category.label} $count",
                style = MaterialTheme.typography.labelMedium,
                color = if (isSelected) MidnightBackground else TextSecondary,
            )
        }
    }
}

@Composable
private fun MusicChartCard(
    chart: MusicChart,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ChartsCardShape,
        color = Color.Transparent,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f)),
    ) {
        Row(
            modifier = Modifier
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            SurfaceSecondary.copy(alpha = 0.90f),
                            SurfacePrimary.copy(alpha = 0.96f),
                        ),
                    ),
                )
                .clickable(onClick = onClick)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChartArtwork(
                coverUrl = chart.coverUrl,
                contentDescription = "${chart.name}封面",
                modifier = Modifier.size(82.dp),
            )

            Spacer(modifier = Modifier.width(14.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = chart.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = chart.category.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = AccentGold,
                    )
                    Text(
                        text = "·",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextTertiary,
                    )
                    Text(
                        text = chart.updateFrequency,
                        style = MaterialTheme.typography.labelSmall,
                        color = AccentMint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                chart.previewTracks.take(2).forEachIndexed { index, track ->
                    Text(
                        text = "${index + 1}. ${track.title} · ${track.artist}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (chart.previewTracks.isEmpty()) {
                    Text(
                        text = "${chart.trackCount} 首歌曲",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextTertiary,
                    )
                }
            }

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = TextTertiary,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun ChartDetail(
    state: ChartsUiState,
    currentTrackId: String?,
    onRetry: () -> Unit,
    onPlayAll: () -> Unit,
    onSelectTrack: (Track) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    modifier: Modifier = Modifier,
) {
    val chart = state.selectedChart ?: return

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 8.dp),
    ) {
        item(key = "chart-hero-${chart.id}") {
            ChartHero(
                chart = chart,
                loadedTrackCount = state.tracks.size,
                isLoading = state.isLoadingTracks,
                canPlay = state.tracks.isNotEmpty(),
                onPlayAll = onPlayAll,
            )
        }

        when {
            state.isLoadingTracks && state.tracks.isEmpty() -> {
                item(key = "chart-detail-loading") {
                    ChartsMessageCard(
                        icon = Icons.Default.MusicNote,
                        title = "正在加载歌曲",
                        body = "正在获取 ${chart.name} 的最新曲目。",
                        showProgress = true,
                    )
                }
            }

            state.tracksErrorMessage != null && state.tracks.isEmpty() -> {
                item(key = "chart-detail-error") {
                    ChartsMessageCard(
                        icon = Icons.Default.Refresh,
                        title = "歌曲加载失败",
                        body = state.tracksErrorMessage,
                        actionLabel = "重试",
                        onAction = onRetry,
                    )
                }
            }

            state.tracks.isEmpty() -> {
                item(key = "chart-detail-empty") {
                    ChartsMessageCard(
                        icon = Icons.Default.MusicNote,
                        title = "榜单暂无歌曲",
                        body = "这个榜单可能正在更新，请稍后刷新。",
                    )
                }
            }

            else -> {
                item(key = "chart-tracks-title") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp, bottom = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "上榜歌曲",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary,
                        )
                        Text(
                            text = "点击任意歌曲开始播放",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextTertiary,
                        )
                    }
                }
                itemsIndexed(
                    items = state.tracks,
                    key = { _, track -> track.id },
                ) { index, track ->
                    ChartTrackRow(
                        rank = index + 1,
                        track = track,
                        isCurrentTrack = track.id == currentTrackId,
                        onClick = { onSelectTrack(track) },
                        onToggleFavorite = { onToggleFavorite(track) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChartHero(
    chart: MusicChart,
    loadedTrackCount: Int,
    isLoading: Boolean,
    canPlay: Boolean,
    onPlayAll: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ChartsPanelShape,
        color = Color.Transparent,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
    ) {
        Column(
            modifier = Modifier
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            SurfaceElevated.copy(alpha = 0.78f),
                            SurfaceSecondary.copy(alpha = 0.88f),
                            SurfacePrimary,
                        ),
                    ),
                )
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChartArtwork(
                    coverUrl = chart.coverUrl,
                    contentDescription = "${chart.name}封面",
                    modifier = Modifier.size(116.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = chart.name,
                        style = MaterialTheme.typography.headlineMedium,
                        color = TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Schedule,
                            contentDescription = null,
                            tint = AccentMint,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = chart.updateFrequency,
                            style = MaterialTheme.typography.labelMedium,
                            color = AccentMint,
                        )
                    }
                    Text(
                        text = when {
                            isLoading -> "正在同步最新曲目…"
                            loadedTrackCount > 0 -> "已载入前 $loadedTrackCount 首"
                            else -> "共 ${chart.trackCount} 首"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = TextTertiary,
                    )
                }
            }

            if (chart.description.isNotBlank()) {
                Text(
                    text = chart.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = if (canPlay) AccentMint else SurfaceSecondary,
            ) {
                Row(
                    modifier = Modifier
                        .clickable(enabled = canPlay, onClick = onPlayAll)
                        .padding(horizontal = 18.dp, vertical = 13.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isLoading && !canPlay) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = TextTertiary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = if (canPlay) MidnightBackground else TextTertiary,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (isLoading && !canPlay) "加载中" else "播放这个榜单",
                        style = MaterialTheme.typography.titleSmall,
                        color = if (canPlay) MidnightBackground else TextTertiary,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChartTrackRow(
    rank: Int,
    track: Track,
    isCurrentTrack: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (isCurrentTrack) {
                    Brush.horizontalGradient(
                        listOf(AccentMint.copy(alpha = 0.20f), AccentSky.copy(alpha = 0.08f)),
                    )
                } else {
                    Brush.horizontalGradient(
                        listOf(SurfaceSecondary.copy(alpha = 0.72f), SurfacePrimary.copy(alpha = 0.84f)),
                    )
                },
            )
            .border(
                1.dp,
                if (isCurrentTrack) AccentMint.copy(alpha = 0.32f) else Color.White.copy(alpha = 0.06f),
                shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = rank.toString().padStart(2, '0'),
            style = MaterialTheme.typography.titleSmall,
            color = when (rank) {
                1 -> AccentGold
                2 -> AccentSky
                3 -> AccentCoral
                else -> TextTertiary
            },
            modifier = Modifier.width(28.dp),
        )
        ChartArtwork(
            coverUrl = track.coverUrl,
            contentDescription = null,
            modifier = Modifier.size(50.dp),
            cornerRadius = 15,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.titleSmall,
                color = if (isCurrentTrack) AccentMint else TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = track.artist,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (track.durationMs > 0L) {
                Text(
                    text = formatChartTrackDuration(track.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextTertiary,
                )
            }
        }
        IconButton(
            onClick = onToggleFavorite,
            modifier = Modifier.size(44.dp),
        ) {
            Icon(
                imageVector = if (track.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                contentDescription = if (track.isFavorite) "取消收藏 ${track.title}" else "收藏 ${track.title}",
                tint = if (track.isFavorite) FavoriteRed else TextSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun ChartArtwork(
    coverUrl: String,
    contentDescription: String?,
    modifier: Modifier,
    cornerRadius: Int = 20,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius.dp))
            .background(
                Brush.linearGradient(
                    listOf(AccentSky.copy(alpha = 0.88f), AccentMint.copy(alpha = 0.88f)),
                ),
            ),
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
                imageVector = Icons.Default.Leaderboard,
                contentDescription = contentDescription,
                tint = MidnightBackground,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

@Composable
private fun ChartsMessageCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    showProgress: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ChartsCardShape,
        color = SurfaceSecondary.copy(alpha = 0.70f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f)),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = AccentMint,
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = AccentMint,
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = TextPrimary,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
            if (actionLabel != null && onAction != null) {
                Surface(
                    shape = ChartsPillShape,
                    color = AccentMint,
                ) {
                    Text(
                        text = actionLabel,
                        modifier = Modifier
                            .clickable(onClick = onAction)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MidnightBackground,
                    )
                }
            }
        }
    }
}

private fun formatChartTrackDuration(durationMs: Long): String {
    val totalSeconds = durationMs.coerceAtLeast(0L) / 1_000L
    return "%d:%02d".format(totalSeconds / 60L, totalSeconds % 60L)
}

@Composable
private fun ArtistsCatalog(
    state: ChartsUiState,
    onRefresh: () -> Unit,
    onArtistSelected: (MusicArtist) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("热门歌手", style = MaterialTheme.typography.titleLarge, color = TextPrimary)
                Text("按受欢迎程度排序 · 网易云热门前 100 位", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        }
        if (state.isLoadingArtists) item {
            ChartsMessageCard(Icons.Default.MusicNote, "正在载入歌手", "正在同步热门歌手排名。", showProgress = true)
        }
        state.artistsError?.let { error -> item {
            ChartsMessageCard(Icons.Default.Refresh, "歌手列表加载失败", error, actionLabel = "重试", onAction = onRefresh)
        } }
        if (!state.isLoadingArtists && state.artistsError == null && state.artists.isEmpty()) item {
            ChartsMessageCard(Icons.Default.MusicNote, "暂无歌手", "点击刷新后再试试。", actionLabel = "刷新", onAction = onRefresh)
        }
        items(state.artists, key = { it.id }) { artist ->
            Surface(shape = ChartsCardShape, color = SurfaceSecondary) {
                Row(Modifier.fillMaxWidth().clickable { onArtistSelected(artist) }.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(artist.rank.toString().padStart(2, '0'), color = if (artist.rank <= 3) AccentMint else TextTertiary,
                        style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(30.dp))
                    ChartArtwork(artist.coverUrl, null, Modifier.size(60.dp), cornerRadius = 30)
                    Text(artist.name, color = TextPrimary, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = TextTertiary)
                }
            }
        }
    }
}

@Composable
private fun ArtistDetail(
    state: ChartsUiState,
    currentTrackId: String?,
    onRetry: () -> Unit,
    onPlayAll: () -> Unit,
    onSelectTrack: (Track) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    modifier: Modifier = Modifier,
) {
    val artist = state.selectedArtist ?: return
    LazyColumn(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                ChartArtwork(artist.coverUrl, null, Modifier.size(100.dp), cornerRadius = 50)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(artist.name, style = MaterialTheme.typography.headlineMedium, color = TextPrimary)
                    Text(if (artist.rank > 0) "热门歌手第 ${artist.rank} 位 · 网易云" else "歌手 · 网易云", color = AccentMint, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("热门歌曲", color = TextPrimary, style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onPlayAll, enabled = state.tracks.isNotEmpty()) { Text("播放全部") }
            }
        }
        if (state.isLoadingTracks) item {
            ChartsMessageCard(Icons.Default.MusicNote, "正在载入歌曲", "正在获取歌手热门歌曲。", showProgress = true)
        }
        state.tracksErrorMessage?.let { error -> item {
            ChartsMessageCard(Icons.Default.Refresh, "歌曲加载失败", error, actionLabel = "重试", onAction = onRetry)
        } }
        itemsIndexed(state.tracks, key = { _, track -> track.id }) { index, track ->
            ChartTrackRow(index + 1, track, track.id == currentTrackId, { onSelectTrack(track) }, { onToggleFavorite(track) })
        }
    }
}
