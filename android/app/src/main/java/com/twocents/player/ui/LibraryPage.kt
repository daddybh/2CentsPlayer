package com.twocents.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.twocents.player.data.Track
import com.twocents.player.ui.theme.AccentMint
import com.twocents.player.ui.theme.SurfaceSecondary
import com.twocents.player.ui.theme.TextMuted
import com.twocents.player.ui.theme.TextPrimary
import com.twocents.player.ui.theme.TextSecondary
import com.twocents.player.ui.theme.TextTertiary

@Composable
internal fun LibraryPage(
    state: FavoritesUiState,
    currentTrackId: String?,
    onNavigateBack: () -> Unit,
    onPlayAll: () -> Unit,
    onShufflePlay: () -> Unit,
    onFindMusic: () -> Unit,
    onSelectTrack: (Track) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    modifier: Modifier = Modifier,
    backHandlerEnabled: Boolean = true,
) {
    BackHandler(enabled = backHandlerEnabled, onBack = onNavigateBack)
    val useStackedActions = LocalDensity.current.fontScale >= 1.5f

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回首页",
                    tint = TextSecondary,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "我的音乐库",
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${state.tracks.size} 首喜欢的歌 · 你的推荐从这里生长",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextTertiary,
                )
            }
        }

        if (useStackedActions) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LibraryAction(
                    icon = Icons.Default.PlayArrow,
                    label = "播放全部",
                    enabled = state.tracks.isNotEmpty(),
                    onClick = onPlayAll,
                    modifier = Modifier.fillMaxWidth(),
                )
                LibraryAction(
                    icon = Icons.Default.Shuffle,
                    label = "随机播放",
                    enabled = state.tracks.isNotEmpty(),
                    onClick = onShufflePlay,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LibraryAction(
                    icon = Icons.Default.PlayArrow,
                    label = "播放全部",
                    enabled = state.tracks.isNotEmpty(),
                    onClick = onPlayAll,
                    modifier = Modifier.weight(1f),
                )
                LibraryAction(
                    icon = Icons.Default.Shuffle,
                    label = "随机播放",
                    enabled = state.tracks.isNotEmpty(),
                    onClick = onShufflePlay,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (state.tracks.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = SurfaceSecondary.copy(alpha = 0.66f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "收藏还是空的",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary,
                    )
                    Text(
                        text = "找到喜欢的歌并点亮红心，它会留在这里，也会成为探索电台的线索。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                    LibraryAction(
                        icon = Icons.Default.Search,
                        label = "去找音乐",
                        onClick = onFindMusic,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(state.tracks, key = { it.id }) { favorite ->
                    SearchResultCard(
                        track = favorite,
                        isCurrentTrack = favorite.id == currentTrackId,
                        onClick = { onSelectTrack(favorite) },
                        onToggleFavorite = { onToggleFavorite(favorite) },
                    )
                }
            }
        }
    }
}

@Composable
private fun LibraryAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = if (enabled) AccentMint else SurfaceSecondary.copy(alpha = 0.5f),
        border = if (enabled) null else BorderStroke(1.dp, Color.White.copy(alpha = 0.06f)),
    ) {
        Row(
            modifier = Modifier
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 14.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) com.twocents.player.ui.theme.MidnightBackground else TextMuted,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.size(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (enabled) com.twocents.player.ui.theme.MidnightBackground else TextMuted,
            )
        }
    }
}
