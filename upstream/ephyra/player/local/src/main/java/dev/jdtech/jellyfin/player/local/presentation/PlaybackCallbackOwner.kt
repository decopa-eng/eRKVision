package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup

/**
 * One callback registration per active player, on its application thread.
 * Fence a retired registration before removing it; a queued callback must not be
 * interpreted against the replacement player's state. This forwards the ten
 * Player.Listener methods implemented by PlayerViewModel; keep that set in sync.
 * Work already launched by a valid callback needs its own load-generation checks.
 */
internal class PlaybackCallbackOwner(private val target: Player.Listener) {
    private var binding: Binding? = null
    private var closed = false

    fun bind(player: Player): Boolean {
        if (closed) return false
        val previous = binding
        if (previous?.player === player && previous.active) return true
        detach()
        val next = Binding(player, target)
        binding = next
        // Keep an inactive registration for cleanup if adding throws after registration.
        player.addListener(next)
        next.active = true
        return true
    }

    /** Install a fenced replacement registration before any view/session ownership moves. */
    fun prepareReplacement(expected: Player, replacement: Player): Boolean {
        val old = binding ?: return false
        if (closed || !old.active || old.player !== expected || expected === replacement) return false
        detach()
        val next = Binding(replacement, target)
        binding = next
        replacement.addListener(next)
        return true
    }

    /** Pure application-thread activation; no player calls and no synchronous event delivery. */
    fun activatePrepared(replacement: Player): Boolean {
        val next = binding ?: return false
        if (closed || next.active || next.player !== replacement) return false
        next.active = true
        return true
    }

    fun close() {
        closed = true
        detach()
    }

    private fun detach() {
        val old = binding ?: return
        old.active = false
        // Retain cleanup ownership on failure, and do not admit another player.
        old.player.removeListener(old)
        binding = null
    }

    private class Binding(val player: Player, private val target: Player.Listener) : Player.Listener {
        var active = false

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (active) target.onMediaItemTransition(mediaItem, reason)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (active) target.onPlayWhenReadyChanged(playWhenReady, reason)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (active) target.onPlayerError(error)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (active) target.onTimelineChanged(timeline, reason)
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (active) target.onPlaybackStateChanged(state)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (active) target.onVideoSizeChanged(videoSize)
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (active) target.onTracksChanged(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
            if (active) target.onCues(cueGroup)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (active) target.onIsPlayingChanged(isPlaying)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (active) target.onPositionDiscontinuity(oldPosition, newPosition, reason)
        }
    }
}
