package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.log.port.AppLog
import dev.jdtech.jellyfin.application.playback.port.PlaybackReports
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.rule.Ticks
import dev.jdtech.jellyfin.domain.playback.model.PlayingSnapshot
import dev.jdtech.jellyfin.domain.playback.rule.PlaybackStartGate
import dev.jdtech.jellyfin.domain.playback.rule.ReportedPause
import dev.jdtech.jellyfin.domain.playback.rule.playbackStopReport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * CE (#890): one item transition as [PlaybackReporter.onItemTransition] saw it, handed back to
 * [PlaybackReporter.onTransitionHandled]. [stopJob] is the stop report of the item left.
 */
class ItemTransition internal constructor(val stopJob: Job?, internal val seq: Long)

/**
 * The item the server was told is playing ([snapshot]) with its start report ([startJob], `null`
 * until it is sent): the reporter's state, not a fact of `domain` (step 13 of #970). Handed out by
 * [PlaybackReporter.takePlaying] and [PlaybackReporter.onPlayerReleased], for
 * [PlaybackReporter.reportStopped].
 */
class ReportedItem
internal constructor(val snapshot: PlayingSnapshot, internal val startJob: Job?) {
    val itemId: ItemId
        get() = snapshot.itemId
}

/**
 * CE (#765): sends the start, progress and stop reports of the local player, in the right order. It
 * owns what the server was told ([playing]), the start gate (#601), the order of the progress
 * reports and the pause the server last heard of (#674), and the scope the start and stop reports
 * run in. The player's ViewModel tells it what happened and reads the player for it: this class
 * never touches the player.
 *
 * [reportScope] must outlive the player: a stop report is sent after the player is released, from
 * the ViewModel's `onCleared`. Hilt gives the application's scope.
 *
 * Not thread-safe, like the code it came from: called from the player's listener and the main
 * thread only. The repository calls of the start and stop run on [ioDispatcher].
 *
 * A service of `application` since step 13 of #970 (ADR 0003, P3): it takes the player's streams as
 * [ReportedStream] and logs through [log]. `player/local` provides one per player
 * (`PlaybackReporterModule`).
 *
 * The one sender of playback reports (R25, step 14): Cast sends what its own decider returns
 * through [sendDecidedStart], [sendDecidedProgress] and [sendDecidedStop].
 */
class PlaybackReporter(
    private val reports: PlaybackReports,
    private val playbackEvents: PlaybackEvents,
    private val reportScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val log: AppLog,
) {
    /**
     * What the reporter reads of the player while a progress report waits, and when a start is
     * sent. Main thread only.
     */
    interface ReportedPlayer {
        /** The player's current media item's id, or `null` without a media item. */
        fun currentMediaId(): String?

        /** Whether the stream of [itemId] that plays now is the server's transcode (#599). */
        fun isTranscoded(itemId: ItemId): Boolean

        fun isPlaying(): Boolean

        fun currentPositionMs(): Long
    }

    /** The item the server was told is playing, with its start report. */
    private var playingItem: ReportedItem? = null

    /** The item the server was told is playing; see [PlayingSnapshot]. */
    val playing: PlayingSnapshot?
        get() = playingItem?.snapshot

    /** CE (#601): holds an item's start report until the player has loaded it. */
    private val startGate = PlaybackStartGate<ReportedStream>()

    /**
     * CE (#890): the number of the latest transition or replaced stream. A transition handled after
     * a newer one (a quality switch while the previous item's stop was being sent) owes no start:
     * the newer one owes it, for the stream that plays now.
     */
    private var transitionSeq = 0L
    private var startedTransitionSeq: Long? = null

    /**
     * CE (#890): the stop reports sent and not yet done. A start waits for them, so it reaches the
     * server after the stop of the item left, whichever way it comes (a transition, a ready state,
     * a replaced stream). Main thread only.
     */
    private val stopsInFlight = mutableListOf<Job>()

    /**
     * The player's item for this stream. Every stream goes through here on its way into the player,
     * so this is where its play session becomes the one the reports name (#728).
     */
    fun onStreamQueued(item: ReportedStream) {
        reports.setPlaySession(item.itemId, item.playSessionId, item.transcoded, item.mediaSourceId)
    }

    /** The player's position and duration on [playing]'s item, both known. */
    fun updatePosition(positionMs: Long, durationMs: Long) {
        val current = playingItem ?: return
        playingItem =
            ReportedItem(
                current.snapshot.copy(positionMs = positionMs, durationMs = durationMs),
                current.startJob,
            )
    }

    /** CE (#616): [playing] is left from its closing outro, so its stop reports it finished. */
    fun markFinished() {
        val current = playingItem ?: return
        playingItem = ReportedItem(current.snapshot.copy(finished = true), current.startJob)
    }

    /**
     * The item [playing] is left without a transition to report it (end of the item without
     * advancing, the still-watching prompt). Returns it, for [reportStopped], and clears it.
     */
    fun takePlaying(): ReportedItem? {
        val current = playingItem
        playingItem = null
        return current
    }

    /**
     * The player is released: clear [playing] so a transition fired while releasing cannot report
     * the same item a second time, and drop the start the gate holds. Returns the snapshot to send
     * the stop for once the player is gone.
     */
    fun onPlayerReleased(): ReportedItem? {
        val stopped = playingItem
        playingItem = null
        startGate.clear()
        transitionSeq++
        startedTransitionSeq = null
        return stopped
    }

    /**
     * The player moved to the item [newId] (`null` when it is not an item id). Every item change
     * goes through here, whatever caused it, so this is where the item being left is reported as
     * stopped. The first load (nothing playing yet) reports nothing, and a reload of the same item
     * (quality switch) keeps its snapshot and reports nothing.
     *
     * @return the transition, for [onTransitionHandled], with the stop report of the item left.
     */
    fun onItemTransition(newId: ItemId?): ItemTransition {
        val previous = playingItem
        val stopJob =
            if (previous != null && previous.snapshot.itemId != newId) reportStopped(previous)
            else null
        playingItem =
            when {
                previous != null && previous.snapshot.itemId == newId -> previous
                newId != null -> ReportedItem(PlayingSnapshot(newId, 0L, durationMs = null), null)
                else -> null
            }
        return ItemTransition(stopJob, ++transitionSeq)
    }

    /**
     * The player's transition to [item] is handled, after the previous item's stop. CE (#601): the
     * start waits for the item to load ([PlaybackStartGate]); [ready] is whether it already has.
     * Call it on the main thread: a start sent now reads [player]'s position.
     *
     * CE (#890): [transition] is what [onItemTransition] returned. When a newer transition or a
     * replaced stream came while this one waited for the previous item's stop, [item] is a stream
     * the player no longer plays, and the newer one owes the start: nothing is sent or held for it.
     */
    suspend fun onTransitionHandled(
        item: ReportedStream,
        ready: Boolean,
        player: ReportedPlayer,
        transition: ItemTransition,
    ) {
        if (transition.seq != transitionSeq) {
            log.debug("No playback start for ${item.itemId.asString()}: a newer stream owes it")
            return
        }
        startGate.onTransition(item, ready = ready, current = playing?.itemId == item.itemId)?.let {
            sendPlaybackStart(it, player)
        }
    }

    /**
     * CE (#870): the player's playlist was replaced with new streams of the same items, [item]
     * being the playing item's new stream (a quality or transcode audio switch), and the player
     * reported no transition for it: mpv reports only a change of item. The new stream owes its
     * start as after a transition to the same item, which is what ExoPlayer reports: held until the
     * stream has loaded ([onItemReady]), and nothing when the player is no longer on the item.
     */
    fun onStreamReplaced(item: ReportedStream) {
        // Nothing is owed for an item the player is not on, and the transition it is on keeps
        // its start.
        if (playing?.itemId != item.itemId) return
        // CE (#890): a transition still waiting for the previous item's stop owes nothing now.
        transitionSeq++
        startGate.onTransition(item, ready = false)
    }

    /** CE (#601): the player is ready. Returns the item whose start is due now, or `null`. */
    fun onItemReady(): ReportedStream? = startGate.onReady()

    /**
     * Tell the server that [item] started playing, and record the report on [playing] so that
     * leaving the item sends the stop this start is owed (#461). Until the duration is known the
     * snapshot holds the position playback was asked to start at, so that stop keeps a saved resume
     * position.
     *
     * Sent once the player has loaded the item ([startGate], #601): an item that never opens sends
     * no start, no progress and no stop.
     *
     * The report carries [player]'s position when it is sent (#868): the resume position after a
     * resume, where playback was after a quality switch. Call it on the main thread, which reads
     * [player], as [reportProgress] does.
     *
     * The report runs in [reportScope] so that closing the player does not cut it off halfway;
     * [reportStopped] waits for it (with a time limit) to keep the stop behind it.
     *
     * CE (#890): it first waits for the stop reports still being sent, so the server hears of the
     * item left first, also when the start comes from a ready state or a replaced stream that did
     * not wait for that stop itself. Then it reads the player, and sends nothing for an item the
     * player has left or a stream a switch replaced meanwhile.
     */
    suspend fun sendPlaybackStart(item: ReportedStream, player: ReportedPlayer) {
        // CE (#890): the stops still being sent go first. Waited for here, before the start is
        // recorded on [playing], so no progress report goes out ahead of the start meanwhile; and
        // what follows is checked after the wait.
        val seq = transitionSeq
        stopsInFlight.removeAll { it.isCompleted }
        stopsInFlight.toList().joinAll()
        // A switch replaced the stream while this waited: the new stream owes the start.
        if (seq != transitionSeq) {
            log.debug("No playback start for ${item.itemId.asString()}: a newer stream owes it")
            return
        }
        // The player moved on while the previous item's stop was being sent (Previous or Next
        // pressed while this item was loading). A start now would arrive after the next item's,
        // and nothing would stop it.
        if (playing?.itemId != item.itemId) {
            log.debug("No playback start for ${item.itemId.asString()}: left before it was sent")
            return
        }
        val positionTicks = Ticks.fromMilliseconds(player.currentPositionMs())
        val start =
            reportScope.launch(ioDispatcher) {
                try {
                    reports.postPlaybackStart(item.itemId, positionTicks, item.transcoded)
                } catch (e: Exception) {
                    log.error(e)
                }
            }
        startedTransitionSeq = seq
        playingItem = playingItem?.let {
            if (it.snapshot.durationMs == null) {
                ReportedItem(it.snapshot.copy(positionMs = item.startPositionMs), start)
            } else {
                ReportedItem(it.snapshot, start)
            }
        }
        start.join()
    }

    /**
     * Tell the server (and the local database) that [stopped]'s item stopped playing. With
     * [sendDecidedStop], the only caller of [PlaybackReports.postPlaybackStop] (R25). Before the
     * duration is known the stop is only sent if the start was, and it leaves the local database
     * alone ([playbackStopReport]).
     *
     * Runs in [reportScope] because it must outlive the ViewModel's scope: the player is released
     * from its `onCleared`, and the player can be closed right after an item change. It waits up to
     * [START_REPORT_WAIT_MS] for the item's start report, so the stop reaches the server after it.
     *
     * @return the reporting job, so a caller can wait for it, or `null` if nothing was sent.
     */
    fun reportStopped(stopped: ReportedItem): Job? {
        val (itemId, position, duration, finished) = stopped.snapshot
        val startJob = stopped.startJob
        val report =
            playbackStopReport(
                position,
                duration,
                startSent = startJob != null,
                finished = finished,
            )
        if (report == null) {
            log.debug("No playback stop for ${itemId.asString()}: neither loaded nor started")
            // CE (#846): every way out of an item ends here (item change, release, the
            // still-watching prompt), so this is where the stop that will not come is called off.
            playbackEvents.onLeftWithoutStop()
            return null
        }
        return reportScope
            .launch(ioDispatcher) {
                try {
                    if (startJob != null && !startJob.isCompleted) {
                        withTimeoutOrNull(START_REPORT_WAIT_MS) { startJob.join() }
                            ?: log.warn(
                                null,
                                "Start report for ${itemId.asString()} still running, sending stop anyway",
                            )
                    }
                    // Drain an already admitted progress call before stopping. Like the
                    // start wait, this is bounded: network failure must not hold stop forever.
                    withTimeoutOrNull(START_REPORT_WAIT_MS) {
                        progressReportLock.withLock { true }
                    } ?: log.warn(null, "Progress report still running, sending stop anyway")
                    if (report.playedPercentage == null) {
                        log.debug(
                            "Sending playback stop for ${itemId.asString()} at its start, $position ms",
                        )
                    } else {
                        log.debug(
                            "Sending playback stop for $itemId at $position / $duration ms" +
                                if (finished) ", as finished" else "",
                        )
                    }
                    reports.postPlaybackStop(itemId, report.positionTicks, report.playedPercentage)
                } catch (e: Exception) {
                    log.error(e)
                } finally {
                    playbackEvents.onStopped(itemId)
                }
            }
            .also { stopsInFlight += it }
    }

    /** CE (#674): one progress report at a time; see [newProgressReport]. */
    private val progressReportLock = Mutex()

    /** CE (#674): the number of the latest [newProgressReport] call. Main thread only. */
    private var progressReportSeq = 0L

    /**
     * CE (#674): what the last progress report told the server; guarded by [progressReportLock].
     */
    private val reportedPause = ReportedPause()

    /**
     * CE (#674): a new progress report is asked for. Returns its number for [reportProgress]; a
     * report whose number is no longer the latest by the time it holds the lock is not sent.
     */
    fun newProgressReport(): Long = ++progressReportSeq

    /** CE (#674): the number of the latest progress report, for a report that replaces none. */
    val latestProgressReport: Long
        get() = progressReportSeq

    /**
     * Send progress report [seq], reading [player] when it is sent. With [onlyIfReportedPaused]
     * (playback started), only if the server was last told paused: a resume that had to buffer
     * first was reported as paused, and after any other report this sends nothing, so a stall adds
     * no reports. Call it on the main thread, from the scope of the player's owner.
     */
    suspend fun reportProgress(seq: Long, onlyIfReportedPaused: Boolean, player: ReportedPlayer) {
        // The current item's stop was already reported (end of item without autoplay, or the
        // still-watching prompt). A progress report now would reopen its session on the
        // server and overwrite the position the stop stored, e.g. from onPause while the
        // player closes.
        // CE (#601): nor before the start report, which waits for the item to load. The
        // server marks an item without a runtime played at its first position report, so an
        // item that failed to open was marked played.
        if (playingItem?.startJob == null || startedTransitionSeq != transitionSeq) return
        val streamSeq = transitionSeq
        // CE (#674): a pause right after the start must not reach the server before the start,
        // which would then mark the item playing again. The stop waits the same way. join()
        // returns for a failed or cancelled start too.
        val startJob = playingItem?.startJob
        if (startJob != null && !startJob.isCompleted) {
            withTimeoutOrNull(START_REPORT_WAIT_MS) { startJob.join() }
            if (playingItem?.startJob !== startJob || streamSeq != transitionSeq) return
        }
        val mediaId = player.currentMediaId() ?: return
        if (mediaId.isNotEmpty()) {
            val itemId = mediaId.toItemId()
            // CE (#599): the item as it plays now; a quality switch replaces it in items.
            val transcoded = player.isTranscoded(itemId)
            // CE (#674): a pause and a resume are reported as they happen, so two reports can
            // be in flight at once and reach the server in the wrong order. Send one at a
            // time, skip any that a newer call replaces, and read the state when it is sent.
            progressReportLock.withLock {
                if (seq != progressReportSeq) return@withLock
                // While this report waited for the lock, the item's stop may have been sent
                // (the snapshot is cleared) or another item may have started (a new start
                // report). Posting now would reopen the stopped item's session, or send the
                // new item's position for the old one.
                if (playingItem?.startJob !== startJob || streamSeq != transitionSeq ||
                    startedTransitionSeq != streamSeq || playing?.itemId != itemId ||
                    player.currentMediaId() != mediaId
                ) {
                    return@withLock
                }
                if (onlyIfReportedPaused && !reportedPause.needsReportWhenPlaying()) {
                    return@withLock
                }
                val isPaused = !player.isPlaying()
                try {
                    reports.postPlaybackProgress(
                        itemId,
                        Ticks.fromMilliseconds(player.currentPositionMs()),
                        isPaused,
                        transcoded,
                    )
                    reportedPause.onReported(isPaused)
                } catch (e: Exception) {
                    log.error(e)
                }
            }
        }
    }

    /*
     * Step 14 of #970: the reports of a player that decides them itself. Cast's decider
     * (`CastPlaybackReporter`) has a gate of its own, the receiver plays the current item and no
     * load is pending, and takes the stop's position and percentage from the shared rule
     * ([playbackStopReport], with the percentage clamped). These send what it decided, at once and
     * in the caller's coroutine, and let a failure through to the caller. They read and change none
     * of the state above, and send no [PlaybackEvents]: Cast sends none (ADR 0003, Q6).
     */

    /** Tell the server that [itemId] started playing, with no position (Cast's start, Q6). */
    suspend fun sendDecidedStart(itemId: ItemId, transcoded: Boolean) {
        reports.postPlaybackStart(itemId, positionTicks = null, transcoded = transcoded)
    }

    /** Tell the server where [itemId] is, and whether it is paused. */
    suspend fun sendDecidedProgress(
        itemId: ItemId,
        positionMs: Long,
        isPaused: Boolean,
        transcoded: Boolean,
    ) {
        reports.postPlaybackProgress(
            itemId,
            Ticks.fromMilliseconds(positionMs),
            isPaused,
            transcoded,
        )
    }

    /**
     * Tell the server (and the local database) that [itemId] stopped at [positionMs], with the
     * [playedPercentage] the caller took from [playbackStopReport].
     */
    suspend fun sendDecidedStop(itemId: ItemId, positionMs: Long, playedPercentage: Int?) {
        reports.postPlaybackStop(itemId, Ticks.fromMilliseconds(positionMs), playedPercentage)
    }
}

/**
 * How long a stop report waits for its item's start report before it is sent anyway (#461), so a
 * start that hangs (no network) cannot hold back the stop.
 */
internal const val START_REPORT_WAIT_MS = 5_000L
