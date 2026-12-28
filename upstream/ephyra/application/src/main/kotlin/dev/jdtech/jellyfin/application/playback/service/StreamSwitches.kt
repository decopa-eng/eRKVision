package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.playback.model.QualityNetwork
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * CE (#726): the quality switches and the audio switches of a transcode. Each asks the server for
 * new streams for the whole queue ([rebuildQueue]) and swaps them in, so a second switch can start
 * while the first still waits on the server.
 *
 * One switch runs at a time: a new one cancels the one in flight and asks for streams with both
 * choices, so the latest choice wins for quality and for audio, whatever order the server answers
 * in. A pick of audio that has not reached the player yet ([pendingAudio]) is passed on to the
 * switch that cancels it; each request is made with the latest cap ([wantedBitrate]). A switch that
 * fails shows the cap of the streams that play again ([playingBitrate]) and undoes what the picks
 * of that switch stored ([undoStores]), each in the setting it was stored in, not by storing the
 * cap that plays: the setting is the one of the network in use when the pick was made (CE #837),
 * and the streams that play may have been asked for on the other network. A cancelled switch (a
 * newer one, or the player closing) changes nothing.
 *
 * CE (#837): when the player moves on to an item whose stream was asked for on the other network
 * ([itemPlays]), [followBitrate] asks for the queue again under the cap of the network in use now,
 * without storing it: it is the setting already. A pick it cancels stays stored. [playingAt] tells
 * the switches the cap an item plays at.
 *
 * #970 (step 18): a service of `application`. The player's items are [T] (the local player's
 * `PlayerItem`); making one with new streams, and the reload that swaps them in, stay the player's
 * ([Host]). Cast's audio switch does not use it: it reloads one item on the receiver, not the
 * queue, and stores no cap (ADR 0003, "What PR 18 found").
 *
 * Main thread only, like the player: [scope] must run its coroutines there.
 */
class StreamSwitches<T>(
    private val scope: CoroutineScope,
    /** The cap per network: where a pick is stored, and the setting an item is compared with. */
    private val resolvePlayback: ResolvePlayback,
    /** The cap the streams that play were requested with: the setting when the player opened. */
    playingBitrate: Int,
    private val host: Host<T>,
) {
    interface Host<T> {
        /** The id of [item]. */
        fun idOf(item: T): ItemId

        /** The player's queue, in its order. */
        fun queue(): List<T>

        /** The item that plays and its audio track, as [recreate] takes them. */
        fun playing(): Playing

        /** Forgets an item that left the queue while it got new streams ([rebuildQueue]). */
        fun forget(itemId: ItemId)

        /**
         * [item] with new streams, under the cap [bitrate] (0 = original). [pickedAudio] is the
         * audio stream picked for it, [playingAudio] the track it plays now, each only for the item
         * it is for.
         */
        suspend fun recreate(
            item: T,
            bitrate: Int,
            playingAudio: StoredChoice?,
            pickedAudio: Int?,
        ): T

        /** Shows [bitrate] as the quality that plays. */
        fun showBitrate(bitrate: Int)

        /** Swaps [rebuilt] in, the queue with new streams. Called without suspending after it. */
        fun swapIn(rebuilt: List<T>)

        /** The switch failed: the streams that play keep playing. */
        fun failed(error: Exception)
    }

    /** The item that plays when a switch starts, and its audio track (null: unnamed or none). */
    data class Playing(val itemId: ItemId?, val audio: StoredChoice?)

    /** An audio stream picked for [itemId] that is not in the player yet. */
    private class AudioPick(
        val itemId: ItemId,
        val streamIndex: Int,
        /** Waits for what the pick needs first (the series' choice to be saved). */
        val before: suspend () -> Unit,
    )

    private var playingBitrate = playingBitrate
    private var wantedBitrate = playingBitrate
    /** CE (#837): how to undo what the picks of the switch on its way stored, oldest first. */
    private val undoStores = mutableListOf<() -> Unit>()
    private var pendingAudio: AudioPick? = null
    private var job: Job? = null
    private var queueGeneration = 0L
    private var closed = false
    /** CE (#837): the item [itemPlays] looked at last. */
    private var itemLookedAt: ItemId? = null

    /**
     * Switches to [bitrate], 0 for the original quality. CE (#837): the pick is the quality of the
     * network in use when it is made, and stored as that network's setting.
     */
    fun selectBitrate(bitrate: Int) {
        if (closed) return
        val network = resolvePlayback.qualityNetwork()
        if (bitrate == wantedBitrate) {
            // CE (#837): no new streams, but the pick is stored: the network in use may have
            // another setting than the one the streams were asked for on. It belongs to the
            // switch on its way, if there is one.
            val undo = storeBitrate(network, bitrate)
            if (job?.isActive == true) undoStores += undo
            return
        }
        wantedBitrate = bitrate
        host.showBitrate(bitrate)
        undoStores += storeBitrate(network, bitrate)
        restart()
    }

    /**
     * Stores [bitrate] as the setting of [network], and returns how to put back what it replaced.
     */
    private fun storeBitrate(network: QualityNetwork, bitrate: Int): () -> Unit {
        val before = resolvePlayback.storedMaxBitrate(network)
        resolvePlayback.storeMaxBitrate(network, bitrate)
        return { resolvePlayback.storeMaxBitrate(network, before) }
    }

    /**
     * CE (#837): the player moved on to [itemId], whose stream was asked for under [streamCap]
     * (null: a download, which has no cap to follow). Its stream was asked for earlier (the next
     * item is queued when the one before it starts), so when the network changed since, the queue
     * is asked for again under the setting of the network in use now, like a quality switch. A
     * network change during an item leaves that item as it plays, also when its stream is reloaded
     * (ExoPlayer reports a reload as a transition to the same item, mpv reports none).
     *
     * Returns the cap the queue is asked for again under, or null when it is not.
     */
    fun itemPlays(itemId: ItemId, streamCap: Int?): Int? {
        if (closed) return null
        if (itemId == itemLookedAt) return null
        itemLookedAt = itemId
        val cap = streamCap ?: return null
        val now = resolvePlayback.maxBitrateSetting()
        if (cap == now) {
            // Asked for under this network already: the quality shown is the one it plays at.
            playingAt(cap)
            return null
        }
        followBitrate(now)
        return now
    }

    /**
     * CE (#837): asks for the queue again under [bitrate], the setting of the network in use now,
     * because the item that plays was asked for under another cap. Nothing is stored, not even when
     * it fails.
     */
    internal fun followBitrate(bitrate: Int) {
        if (closed) return
        // That switch is on its way already.
        if (bitrate == wantedBitrate && job?.isActive == true) return
        // A pick this cancels stays stored: it was the user's choice for its network.
        undoStores.clear()
        wantedBitrate = bitrate
        host.showBitrate(bitrate)
        restart()
    }

    /**
     * CE (#837): the item that plays was asked for under [bitrate] and needs no new streams (it was
     * queued after a network change): a failed switch goes back to it, and the quality shown
     * follows it unless a switch is on its way, which decides that.
     */
    internal fun playingAt(bitrate: Int) {
        if (closed) return
        playingBitrate = bitrate
        if (job?.isActive == true || wantedBitrate == bitrate) return
        wantedBitrate = bitrate
        host.showBitrate(bitrate)
    }

    /**
     * Switches [itemId], which plays the audio stream [playingIndex], to the stream [streamIndex].
     * [before] runs in the switch before the streams are requested.
     */
    fun selectAudio(
        itemId: ItemId,
        streamIndex: Int,
        playingIndex: Int?,
        before: suspend () -> Unit = {},
    ) {
        if (closed) return
        val pending = pendingAudio?.takeIf { it.itemId == itemId }
        // Back to the track that plays: only a pick on its way has to be undone.
        if (streamIndex == playingIndex && pending == null) return
        pendingAudio = AudioPick(itemId, streamIndex, before)
        restart()
    }

    /**
     * An admitted initial load or explicit queue jump replaces navigation ownership.
     * Retire the previous stream requests and their item-specific audio picks. Explicit
     * quality preferences already stored by the user remain stored for the new queue.
     * Call on the application thread before publishing the replacement playlist.
     */
    fun onQueueReplaced(streamCap: Int?) {
        if (closed) return
        queueGeneration++
        val old = job
        job = null
        pendingAudio = null
        undoStores.clear()
        itemLookedAt = null
        playingBitrate = streamCap ?: resolvePlayback.maxBitrateSetting()
        wantedBitrate = playingBitrate
        old?.cancel()
        host.showBitrate(playingBitrate)
    }

    /** Retire all pending work before the owning player is released, even if its scope lives on. */
    fun close() {
        if (closed) return
        closed = true
        queueGeneration++
        val old = job
        job = null
        pendingAudio = null
        undoStores.clear()
        itemLookedAt = null
        old?.cancel()
    }

    private fun restart() {
        if (closed) return
        job?.cancel()
        val bitrate = wantedBitrate
        val audio = pendingAudio
        val playing = host.playing()
        val generation = queueGeneration
        job = scope.launch {
            val rebuilt =
                try {
                    audio?.before?.invoke()
                    ensureActive()
                    rebuildQueue(host::queue, host::idOf, { id ->
                        // A retired rebuild must not remove reservations from a new queue.
                        if (generation == queueGeneration) host.forget(id)
                    }) { item ->
                        val itemId = host.idOf(item)
                        host.recreate(
                            item,
                            bitrate = bitrate,
                            playingAudio = playing.audio.takeIf { itemId == playing.itemId },
                            pickedAudio = audio?.streamIndex?.takeIf { itemId == audio.itemId },
                        )
                    }
                } catch (e: CancellationException) {
                    // A newer switch took over, or the player closed: it owns the setting.
                    throw e
                } catch (e: Exception) {
                    // A request that failed after the cancel is the cancelled switch's too.
                    ensureActive()
                    if (generation != queueGeneration) return@launch
                    pendingAudio = null
                    if (wantedBitrate != playingBitrate) {
                        wantedBitrate = playingBitrate
                        host.showBitrate(playingBitrate)
                    }
                    undoStores.asReversed().forEach { it() }
                    undoStores.clear()
                    host.failed(e)
                    return@launch
                }
            // The last stream may come in after the cancel.
            ensureActive()
            if (generation != queueGeneration) return@launch
            host.swapIn(rebuilt)
            if (generation != queueGeneration) return@launch
            playingBitrate = bitrate
            pendingAudio = null
            undoStores.clear()
        }
    }
}
