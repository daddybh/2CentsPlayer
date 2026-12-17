package com.twocents.player.ui
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.twocents.player.data.AudioQualityInfo
import androidx.media3.session.MediaController
import com.twocents.player.playback.PlaybackService
import com.twocents.player.playback.toMediaItem
import com.twocents.player.playback.toTrack
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
fun BindPlayer(
    viewModel: PlayerViewModel,
) {
    val context = LocalContext.current.applicationContext
    val controllerFuture = remember(context) {
        MediaController.Builder(context, PlaybackService.sessionToken(context)).buildAsync()
    }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    val playbackState = viewModel.playbackState
    val pendingCommand = viewModel.pendingPlayerCommand

    DisposableEffect(controllerFuture) {
        controllerFuture.addListener(
            {
                controller = runCatching { controllerFuture.get() }.getOrNull()
            },
            ContextCompat.getMainExecutor(context),
        )

        onDispose {
            controller = null
            MediaController.releaseFuture(controllerFuture)
        }
    }

    DisposableEffect(controller, viewModel) {
        val player = controller ?: return@DisposableEffect onDispose { }

        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                viewModel.onPlayerIsPlayingChanged(isPlaying)
            }

            override fun onEvents(player: Player, events: Player.Events) {
                syncPlayerState(player, viewModel)
            }

            override fun onPlayerError(error: PlaybackException) {
                // A timeline transition and source failure may arrive before onEvents.
                // Recovery must target the controller's current item, not the previous song.
                syncPlayerState(player, viewModel)
                viewModel.onPlayerError(error.message ?: error.errorCodeName, player.currentMediaItem?.mediaId)
            }
        }

        player.addListener(listener)
        syncPlayerState(player, viewModel)
        // Errors raised while the UI was disconnected are not replayed to new listeners.
        player.playerError?.let { error ->
            viewModel.onPlayerError(error.message ?: error.errorCodeName, player.currentMediaItem?.mediaId)
        }

        onDispose {
            player.removeListener(listener)
        }
    }

    LaunchedEffect(controller, pendingCommand?.id) {
        val player = controller ?: return@LaunchedEffect

        when (val command = pendingCommand) {
            is PlayerCommand.LoadTrack -> {
                val requestedTrackId = command.queue.getOrNull(command.index)?.id
                val playableQueue = command.queue.filter { track -> track.audioUrl.isNotBlank() }
                val playableIndex = playableQueue.indexOfFirst { track -> track.id == requestedTrackId }
                if (playableIndex < 0) {
                    viewModel.onPlayerCommandHandled(command.id)
                    viewModel.onPlayerError("音频地址不可用，正在尝试恢复播放。")
                    return@LaunchedEffect
                }
                player.repeatMode = if (command.repeatQueue) {
                    Player.REPEAT_MODE_ALL
                } else {
                    Player.REPEAT_MODE_OFF
                }
                player.playWhenReady = command.playWhenReady
                player.setMediaItems(
                    playableQueue.map { it.toMediaItem() },
                    playableIndex,
                    command.startPositionMs,
                )
                player.prepare()
                if (command.playWhenReady) {
                    player.play()
                } else {
                    player.pause()
                }
                viewModel.onPlayerCommandHandled(command.id)
            }

            is PlayerCommand.UpdateQueue -> {
                // Prefetch can finish after the user skips: never move playback backwards.
                if (player.currentMediaItem?.mediaId == command.currentTrackId) {
                    val queue = command.queue.filter { it.audioUrl.isNotBlank() }
                    val index = queue.indexOfFirst { it.id == command.currentTrackId }
                    if (index >= 0) {
                        val current = player.currentMediaItemIndex
                        val upcoming = queue.drop(index + 1).map { it.toMediaItem() }
                        val existingUpcoming = (current + 1 until player.mediaItemCount).map {
                            val item = player.getMediaItemAt(it)
                            item.mediaId to item.localConfiguration?.uri?.toString()
                        }
                        val desiredUpcoming = upcoming.map { item ->
                            item.mediaId to item.localConfiguration?.uri?.toString()
                        }
                        if (existingUpcoming != desiredUpcoming) {
                            player.replaceMediaItems(current + 1, player.mediaItemCount, upcoming)
                        }
                        val previous = queue.take(index).map { it.toMediaItem() }
                        val existingPrevious = (0 until current).map {
                            val item = player.getMediaItemAt(it)
                            item.mediaId to item.localConfiguration?.uri?.toString()
                        }
                        val desiredPrevious = previous.map { item ->
                            item.mediaId to item.localConfiguration?.uri?.toString()
                        }
                        if (existingPrevious != desiredPrevious) {
                            player.replaceMediaItems(0, current, previous)
                        }
                    }
                }
                viewModel.onPlayerCommandHandled(command.id)
            }

            is PlayerCommand.SetPlayWhenReady -> {
                player.playWhenReady = command.playWhenReady
                if (command.playWhenReady) {
                    when (player.playbackState) {
                        Player.STATE_IDLE -> player.prepare()
                        Player.STATE_ENDED -> {
                            if (player.hasNextMediaItem()) {
                                player.seekToNextMediaItem()
                            } else {
                                player.seekTo(0L)
                            }
                        }
                    }
                    player.play()
                } else {
                    player.pause()
                }
                viewModel.onPlayerCommandHandled(command.id)
            }

            is PlayerCommand.SeekTo -> {
                player.seekTo(command.positionMs)
                viewModel.onPlayerCommandHandled(command.id)
            }

            null -> Unit
        }
    }

    LaunchedEffect(controller, playbackState.currentTrack?.id, playbackState.isPlaying) {
        val player = controller ?: return@LaunchedEffect

        while (isActive) {
            if (playbackState.currentTrack != null && player.currentMediaItem?.mediaId == playbackState.currentTrack.id) {
                viewModel.onPlayerProgress(
                    positionMs = player.currentPosition,
                    durationMs = player.duration,
                )
            }
            delay(if (playbackState.isPlaying) 500L else 1000L)
        }
    }
}

private fun syncPlayerState(
    player: Player,
    viewModel: PlayerViewModel,
) {
    val queue = buildList(player.mediaItemCount) {
        for (index in 0 until player.mediaItemCount) {
            add(player.getMediaItemAt(index).toTrack())
        }
    }

    val currentIndex = player.currentMediaItemIndex
        .takeIf { it != C.INDEX_UNSET }
        ?.coerceIn(0, (queue.lastIndex).coerceAtLeast(0))
        ?: 0

    viewModel.onPlayerQueueChanged(
        queue = queue,
        currentIndex = currentIndex,
        positionMs = player.currentPosition,
        durationMs = player.duration,
        isPlaying = player.isPlaying,
        playWhenReady = player.playWhenReady,
        isPreparing = player.playbackState == Player.STATE_BUFFERING,
        playbackEnded = player.playbackState == Player.STATE_ENDED,
    )
    viewModel.onAudioQualityChanged(player.currentMediaItem?.mediaId, selectedAudioQuality(player.currentTracks))
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun selectedAudioQuality(tracks: Tracks): AudioQualityInfo? {
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_AUDIO) continue
        for (index in 0 until group.length) {
            if (!group.isTrackSelected(index)) continue
            val format = group.getTrackFormat(index)
            val codec = when (format.sampleMimeType) {
                "audio/flac" -> "FLAC"
                "audio/alac" -> "ALAC"
                "audio/mpeg" -> "MP3"
                "audio/mp4a-latm" -> "AAC"
                "audio/opus" -> "Opus"
                "audio/vorbis" -> "Vorbis"
                "audio/raw" -> "PCM"
                else -> return null
            }
            val bits = when (format.pcmEncoding) {
                C.ENCODING_PCM_8BIT -> 8
                C.ENCODING_PCM_16BIT -> 16
                C.ENCODING_PCM_24BIT -> 24
                C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
                else -> 0
            }
            return AudioQualityInfo(codec, format.averageBitrate.coerceAtLeast(0), format.sampleRate.coerceAtLeast(0), bits)
        }
    }
    return null
}
