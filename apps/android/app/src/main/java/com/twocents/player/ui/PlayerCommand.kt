package com.twocents.player.ui

import com.twocents.player.data.Track

sealed interface PlayerCommand {
    val id: Long

    data class LoadTrack(
        override val id: Long,
        val queue: List<Track>,
        val index: Int,
        val playWhenReady: Boolean,
        val startPositionMs: Long = 0L,
        val repeatQueue: Boolean = true,
    ) : PlayerCommand

    /** Update upcoming items without reopening the stream that is already playing. */
    data class UpdateQueue(
        override val id: Long,
        val queue: List<Track>,
        val currentTrackId: String,
    ) : PlayerCommand

    data class SetPlayWhenReady(
        override val id: Long,
        val playWhenReady: Boolean,
    ) : PlayerCommand

    data class SeekTo(
        override val id: Long,
        val positionMs: Long,
    ) : PlayerCommand
}
