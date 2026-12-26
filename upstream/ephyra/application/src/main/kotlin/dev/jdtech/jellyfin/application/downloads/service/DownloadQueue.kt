package dev.jdtech.jellyfin.application.downloads.service

import dev.jdtech.jellyfin.application.catalog.service.DataChangeEvents
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.downloads.port.DownloadEntry
import dev.jdtech.jellyfin.application.downloads.port.DownloadFailureNotice
import dev.jdtech.jellyfin.application.downloads.port.DownloadPump
import dev.jdtech.jellyfin.application.downloads.port.DownloadQueueLog
import dev.jdtech.jellyfin.application.downloads.port.DownloadQueuePort
import dev.jdtech.jellyfin.application.downloads.port.DownloadQueueTexts
import dev.jdtech.jellyfin.application.downloads.port.DownloadSettings
import dev.jdtech.jellyfin.application.downloads.port.DownloadSources
import dev.jdtech.jellyfin.application.downloads.port.DownloadStart
import dev.jdtech.jellyfin.application.downloads.port.DownloadText
import dev.jdtech.jellyfin.application.downloads.port.Downloader
import dev.jdtech.jellyfin.application.downloads.port.EngineStatus
import dev.jdtech.jellyfin.application.server.port.ServerAvailability
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.Playable
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.downloads.model.DownloadEffect
import dev.jdtech.jellyfin.domain.downloads.model.DownloadEvent
import dev.jdtech.jellyfin.domain.downloads.model.DownloadFailure
import dev.jdtech.jellyfin.domain.downloads.model.DownloadFiles
import dev.jdtech.jellyfin.domain.downloads.model.DownloadStage
import dev.jdtech.jellyfin.domain.downloads.model.TransferProgress
import dev.jdtech.jellyfin.domain.downloads.rule.Transition
import dev.jdtech.jellyfin.domain.downloads.rule.estimateCappedDownloadSize
import dev.jdtech.jellyfin.domain.downloads.rule.mayStart
import dev.jdtech.jellyfin.domain.downloads.rule.nextDownloads
import dev.jdtech.jellyfin.domain.downloads.rule.on
import dev.jdtech.jellyfin.domain.downloads.rule.retryBackoffMs
import dev.jdtech.jellyfin.domain.downloads.rule.withFacts
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * CE (#560): whether [entries] hold anything the queue still has to do: a download that is running
 * or paused, or one that waits for a free slot, its retry or the network. The pump runs for as long
 * as this holds, and the download service runs for as long as the pump does.
 */
internal fun hasDownloadWork(entries: List<DownloadQueue.Entry>): Boolean = entries.any {
    it.isDownloadWork()
}

internal fun DownloadQueue.Entry.isDownloadWork(): Boolean = stage.isWork

/** The events sent to every entry, which apply to some stages only: not worth a log line. */
private val DownloadEvent.isBroadcast: Boolean
    get() =
        this is DownloadEvent.NetworkChanged ||
            this == DownloadEvent.ServerConfirmed ||
            this is DownloadEvent.ServerConfirmedDuringPoll ||
            this == DownloadEvent.ClearFinished

/**
 * Central download scheduler. Holds a list of queued/active downloads, respects the user's
 * max-concurrent-downloads setting, and drives Downloader.downloadItem() as slots open up. Single
 * source of truth for download state across the app.
 *
 * #970, ADR 0003, step 3: what happens to one download is decided by the state machine of `domain`
 * (`DownloadStage?.on`), and the queue carries out its effects. The queue still chooses what starts
 * next, when it polls and which slots are free. Since step 7 each [Entry] holds the download's
 * stage, and the screens read the view of it ([queueEntries], `DownloadQueueStages.kt`).
 *
 * Step 6: a service of `application`, pure Kotlin. What it needs from Android is behind ports that
 * `downloads` implements: the service that keeps the app alive ([pump]), the notice of a failure
 * ([failureNotice]), the words for a failure ([texts]) and the log. The choice of what starts next
 * is a rule of `domain` ([nextDownloads]). `DownloaderModule` builds it as a singleton.
 */
class DownloadQueue(
    private val downloader: Downloader,
    private val settings: DownloadSettings,
    private val downloadSources: DownloadSources,
    private val pump: DownloadPump,
    private val failureNotice: DownloadFailureNotice,
    // CE (#901): the words, made from core's resources in `downloads`.
    private val texts: DownloadQueueTexts,
    private val log: DownloadQueueLog = DownloadQueueLog.NONE,
    private val dataChanges: DataChangeEvents = DataChangeEvents(),
    private val connectivity: NetworkConnectivity = AlwaysOnline,
    // CE (#912): a download that failed for want of the server goes on when the server is back.
    private val serverAvailability: ServerAvailability = ServerAvailability.NONE,
    // #970, step 4: injected, so the tests run in virtual time; `DownloaderModule` passes the real
    // ones. Wall time for what is stored or compared with stored times (`addedAt`, `retryAt`); a
    // monotonic clock (ns) for the #912 guard, where only the order counts.
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = System::nanoTime,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + io),
) : DownloadQueuePort {
    /**
     * One download in the queue: its [stage] (#970, ADR 0003 step 7), with what the stage does not
     * hold. The quality, the Smart Downloads mark, the retries, the network wait (#530), the
     * attempt being started (#1003) and the return of the server (#912) are in the stage.
     */
    data class Entry(
        val item: Item,
        val stage: DownloadStage,
        /** The words of a Failed [stage]'s reason, made when it failed; null otherwise. */
        val failure: DownloadText? = null,
        /** #1109: the partial download a start resumes, kept while the entry is queued. */
        val resumeDownloadId: Long? = null,
        /**
         * 0..100, as the screens show it. This and the numbers below are the engine's last report,
         * kept between stages (`toEntry`).
         */
        val progress: Int = 0,
        /** Bytes downloaded so far, -1 if unknown. */
        val bytesDownloaded: Long = -1L,
        /** Total bytes, -1 if unknown. */
        val totalBytes: Long = -1L,
        /**
         * True when [totalBytes] is an estimate rather than a figure from the download engine —
         * happens for transcodes, whose length is not known up front so we fall back to the item's
         * original file size.
         */
        val totalBytesEstimated: Boolean = false,
        /** True when the server is transcoding this download (e.g. Dolby Vision). */
        val isTranscode: Boolean = false,
        /** Moving-average bytes/sec, or 0 if not computed yet. */
        val bytesPerSecond: Long = 0L,
    ) {
        val id: ItemId
            get() = stage.facts.itemId

        /** The engine's id of the transfer, or null while queued or when it failed to start. */
        val downloadId: Long?
            get() = stage.transferOrNull?.downloadId
    }

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    private val _queueEntries = MutableStateFlow<List<DownloadEntry>>(emptyList())
    override val queueEntries: StateFlow<List<DownloadEntry>> = _queueEntries.asStateFlow()

    private fun setEntries(entries: List<Entry>) {
        _entries.value = entries
        _queueEntries.value = entries.map { it.toDownloadEntry() }
    }

    /**
     * CE (#560): true from the moment the pump is started until it finds no work left. Both ends
     * are decided under the mutex, so this is the one place that says whether the download service
     * is needed; the service follows it instead of counting entries by itself.
     */
    private val _pumpActive = MutableStateFlow(false)
    val pumpActive: StateFlow<Boolean> = _pumpActive.asStateFlow()

    private val mutex = Mutex()
    // Serializes pending_downloads writes/deletes and reconciles them against _entries (#1002,
    // #1003).
    // Lock ordering: never acquire pendingRowMutex while holding mutex.
    private val pendingRowMutex = Mutex()

    init {
        scope.launch(io) {
            serverAvailability.serverConfirmed.collect {
                lastServerConfirmedAt = monotonicClock()
                retryAfterServerReturned()
            }
        }
    }

    /**
     * CE (#912): when the server was last confirmed, so a confirmation that arrives while the pump
     * is publishing an engine failure still counts for that failure ([pump] checks it).
     */
    @Volatile private var lastServerConfirmedAt = 0L

    // Refreshed at most every MEDIA_STREAM_RETRY_INTERVAL_MS (monotonic), keyed by downloadId, by a
    // fire-and-forget check so the tight progress-polling loop below is never blocked on
    // a network call.
    private val lastMediaStreamRetryCheck = ConcurrentHashMap<Long, Long>()
    // Retain ownership until the dispatched coroutine actually completes, even across polls.
    private val mediaStreamRetriesInFlight = ConcurrentHashMap.newKeySet<Long>()
    private var pumpJob: Job? = null
    private val nextStartAttemptId = AtomicLong(0L)

    /** Previous bytes + monotonic (ms) sample per downloadId, for speed calc. */
    private val lastSamples = mutableMapOf<Long, Pair<Long, Long>>()

    override suspend fun enqueue(
        item: Item,
        maxBitrate: Int?,
        smartQueued: Boolean,
        sourceId: MediaSourceId?,
    ) {
        var effects = emptyList<DownloadEffect>()
        mutex.withLock {
            // A live entry of the item first: a restore can also have kept an ended one.
            val existing =
                _entries.value.firstOrNull { it.id == item.id && it.isDownloadWork() }
                    ?: _entries.value.firstOrNull { it.id == item.id }
            val stage = existing?.stage
            val event = DownloadEvent.Enqueue(item.id, maxBitrate, smartQueued, sourceId)
            val transition = decide(item.id, stage, event, wallClock())
            effects = transition.effects
            val next = transition.stage
            if (next == null || next == stage) return@withLock
            if (existing != null && DownloadEffect.ClearSmartQueued in effects) {
                // Row 3: the user takes over a download Smart Downloads queued.
                setEntries(
                    _entries.value.map {
                        if (it === existing) next.toEntry(item, previous = existing) else it
                    },
                )
            } else {
                // Rows 1 and 2: a new entry, which replaces a failed or finished one.
                val entry = next.toEntry(item, previous = null)
                setEntries(sort(_entries.value.filter { it.id != item.id } + entry))
            }
        }
        if (DownloadEffect.SavePendingRow in effects) syncPendingRow(item.id)
        if (DownloadEffect.ClearSmartQueued in effects) claimSmartQueued(item.id)
        ensurePump()
    }

    private suspend fun claimSmartQueued(itemId: ItemId) {
        try {
            downloadSources.clearSmartQueued(itemId)
        } catch (e: Exception) {
            log.error(e, "Failed to mark download ${itemId.asString()} as user-started")
        }
    }

    /**
     * Re-attaches an in-flight download started in a previous app session. No-op if the item is
     * already tracked.
     */
    override suspend fun restore(item: Item, downloadId: Long) {
        mutex.withLock {
            val existing = _entries.value.firstOrNull { it.id == item.id }
            val stage = existing?.stage
            // Row 33: a live download is left alone; a failed or finished one is replaced, so the
            // UI shows the download in flight instead of the old end.
            val event = DownloadEvent.Reattached(item.id, downloadId)
            val next = decide(item.id, stage, event, wallClock()).stage
            if (next == null || next == stage) return@withLock
            val entry = next.toEntry(item, previous = null)
            setEntries(sort(_entries.value.filter { it.id != item.id } + entry))
        }
        ensurePump()
    }

    /**
     * Recovers the queue on app startup. Partial downloads re-enter as [DownloadStage.Queued] so
     * the pump resumes them via Range. They sort before restored pending rows, which keep their
     * original addedAt timestamps.
     */
    suspend fun restoreAll() {
        // CE (#573): subtitles of finished downloads that older builds left as `.download`.
        try {
            downloader.finalizeFinishedMediaStreams()
        } catch (e: Exception) {
            log.error(e, "Failed to finalize the subtitles of finished downloads")
        }
        val active =
            try {
                downloader.getActiveDownloads()
            } catch (e: Exception) {
                log.error(e, "Failed to query active downloads for restore")
                emptyList()
            }
        val pending =
            try {
                downloader.getPendingDownloads()
            } catch (e: Exception) {
                log.error(e, "Failed to query pending downloads for restore")
                emptyList()
            }
        if (active.isEmpty() && pending.isEmpty()) return
        mutex.withLock {
            val known = _entries.value.associate { it.id to it.stage }
            val now = wallClock()
            val oldestPendingAt = minOf(now, pending.minOfOrNull { it.addedAt } ?: now)
            val partialAddedAt = oldestPendingAt.coerceAtLeast(Long.MIN_VALUE + 1) - 1
            // Row 29: restored active partials re-enter as Queued, so the pump drives the resume
            // through downloadItem (which detects the existing source row and does Range resume).
            // Each is decided against the queue as it was before the restore.
            val addedActive = active.mapNotNull { restored ->
                val item = restored.item
                val stage = known[item.id]
                val event =
                    DownloadEvent.RestoredPartial(
                        item.id,
                        restored.maxBitrate,
                        restored.smartQueued,
                        addedAt = partialAddedAt,
                    )
                decide(item.id, stage, event, now)
                    .stage
                    ?.takeIf { it != stage }
                    ?.toEntry(item, previous = null)
                    ?.copy(resumeDownloadId = restored.downloadId)
            }
            // Row 30: a pending row of an item restored above, or already queued, is skipped.
            val activeStages = addedActive.associate { it.id to it.stage }
            val addedPending = pending.mapNotNull { restored ->
                val item = restored.item
                val stage = known[item.id] ?: activeStages[item.id]
                decide(item.id, stage, restored.restoredEvent(), now)
                    .stage
                    ?.takeIf { it != stage }
                    ?.toEntry(item, previous = null)
            }
            val added = addedActive + addedPending
            if (added.isEmpty()) return@withLock
            setEntries(sort(_entries.value + added))
        }
        ensurePump()
    }

    override suspend fun enqueueAll(items: List<Item>, maxBitrate: Int?) {
        val persistedItems = mutableListOf<Item>()
        // Already queued by Smart Downloads; the user asking for them makes them theirs.
        val claimedIds = mutableSetOf<ItemId>()
        mutex.withLock {
            val before = _entries.value
            val byId = before.groupBy { it.id }
            val base = wallClock()
            val claimed = IdentityHashMap<Entry, Entry>()
            val newEntries = mutableListOf<Entry>()
            // Each item is decided against every entry of it before the call (rows 1 to 4): a
            // restore can hold two for one item, and each live one is claimed by itself. New ones
            // are one millisecond apart, so they keep the order they were given in.
            for (item in items) {
                val event = DownloadEvent.Enqueue(item.id, maxBitrate, smartQueued = false)
                val entries = byId[item.id].orEmpty()
                val live = entries.filter { it.isDownloadWork() }
                if (live.isEmpty()) {
                    val stage = entries.lastOrNull()?.stage
                    val next = decide(item.id, stage, event, base + newEntries.size).stage
                    if (next != null && next != stage) newEntries.add(next.toEntry(item, null))
                    continue
                }
                for (entry in live) {
                    val transition = decide(item.id, entry.stage, event, base)
                    if (DownloadEffect.ClearSmartQueued !in transition.effects) continue
                    claimed[entry] = transition.stage!!.toEntry(entry.item, previous = entry)
                }
                // The claim is the item's: its ended entries lose the mark too, as its rows do.
                if (entries.none { it.stage.facts.smartQueued }) continue
                claimedIds.add(item.id)
                entries
                    .filter { it.stage.facts.smartQueued && !it.isDownloadWork() }
                    .forEach {
                        val facts = it.stage.facts.copy(smartQueued = false)
                        claimed[it] = it.copy(stage = it.stage.withFacts(facts))
                    }
            }
            if (claimed.isNotEmpty()) {
                setEntries(_entries.value.map { claimed[it] ?: it })
            }
            if (newEntries.isEmpty()) return@withLock
            val newIds = newEntries.map { it.id }.toSet()
            val kept = _entries.value.filter { it.id !in newIds }
            setEntries(sort(kept + newEntries))
            persistedItems.addAll(newEntries.map { it.item })
        }
        for (item in persistedItems) {
            syncPendingRow(item.id)
        }
        claimedIds.forEach { claimSmartQueued(it) }
        ensurePump()
    }

    /**
     * Cancels a download that has not finished (its partial file and rows go too) or drops a
     * completed entry.
     */
    override fun remove(id: ItemId) {
        scope.launch(io) {
            var target: Entry? = null
            var effects = emptyList<DownloadEffect>()
            mutex.withLock {
                target = _entries.value.firstOrNull { it.id == id }
                // Rows 26 to 28: the pending row goes in any case.
                effects = decide(id, target?.stage, DownloadEvent.Remove, wallClock()).effects
                if (target != null) setEntries(_entries.value.filter { it.id != id })
            }
            if (DownloadEffect.DeletePendingRow in effects) syncPendingRow(id)
            val removed = target
            val cancel = effects.filterIsInstance<DownloadEffect.CancelUnfinished>().firstOrNull()
            if (removed != null && cancel != null) {
                for (dlId in unfinishedDownloadIds(removed, cancel.downloadId)) {
                    try {
                        downloader.cancelDownload(removed.item, dlId)
                    } catch (e: Exception) {
                        log.error(e, "Failed to cancel download for ${removed.item.name}")
                    }
                }
            }
            ensurePump()
        }
    }

    /**
     * The downloads to cancel for [entry]: [downloadId], and the others it left. Not only a running
     * or paused one: a download waiting for its auto-retry, a failed one and one restored at start
     * have no download id of their own but keep their source row and partial file, which would
     * bring them back at the next start (#426). Their ids are on the source rows.
     */
    private suspend fun unfinishedDownloadIds(entry: Entry, downloadId: Long?): List<Long> {
        val fromRows =
            try {
                downloadSources
                    .sources(entry.id)
                    .filter { DownloadFiles.isPartial(it.path) }
                    .mapNotNull { it.downloadId }
            } catch (e: Exception) {
                log.error(e, "Failed to read the source rows of ${entry.item.name}")
                emptyList()
            }
        return (listOfNotNull(downloadId) + fromRows).distinct()
    }

    /** Re-queues a failed entry. */
    override fun retry(id: ItemId) {
        scope.launch(io) { requeueFailed(DownloadEvent.Retry) { it.id == id } }
    }

    /** Resumes downloads at their original queue position when the server returns (#912, #1124). */
    private suspend fun retryAfterServerReturned(
        event: DownloadEvent = DownloadEvent.ServerConfirmed,
    ) {
        if (requeueFailed(event)) {
            log.info("Server reachable again: resuming the downloads that failed without it")
        }
    }

    /**
     * Sends [event] (Retry, or the server's return) to the entries that match, and puts the Failed
     * ones it applies to back to Pending (rows 22 to 25). True when there were any.
     */
    private suspend fun requeueFailed(
        event: DownloadEvent,
        matches: (Entry) -> Boolean = { true },
    ): Boolean {
        val retried = mutableListOf<ItemId>()
        mutex.withLock {
            val now = wallClock()
            setEntries(
                sort(
                    _entries.value.map { entry ->
                        if (!matches(entry)) return@map entry
                        val stage = entry.stage
                        val next = decide(entry.id, stage, event, now).stage
                        if (next == null || next == stage) {
                            entry
                        } else {
                            retried.add(entry.id)
                            next.toEntry(entry.item, previous = entry)
                        }
                    },
                ),
            )
        }
        for (id in retried) {
            syncPendingRow(id)
        }
        if (retried.isNotEmpty()) ensurePump()
        return retried.isNotEmpty()
    }

    /** Removes all Completed entries from the queue view. */
    fun clearCompleted() {
        scope.launch(io) {
            mutex.withLock {
                val now = wallClock()
                // Row 28: a finished download leaves the list; its files stay.
                setEntries(
                    _entries.value.filter {
                        decide(it.id, it.stage, DownloadEvent.ClearFinished, now).stage != null
                    },
                )
            }
        }
    }

    /**
     * True when the item has a Dolby Vision video stream. Those downloads are transcoded
     * server-side (so they play offline), which makes their final size unknown while in flight.
     */
    private fun Item.hasDolbyVision(): Boolean =
        (this as? Playable)?.sources?.any { source ->
            source.mediaStreams.any { it.videoDoViTitle != null }
        } == true

    private fun sort(entries: List<Entry>): List<Entry> {
        fun priority(stage: DownloadStage): Int =
            when (stage) {
                is DownloadStage.Running -> 0
                is DownloadStage.Paused -> 0
                // Never stored: the poll stores what the finalize came to.
                is DownloadStage.Finalizing -> 0
                is DownloadStage.Queued -> 1
                is DownloadStage.Failed -> 2
                is DownloadStage.Finished -> 3
            }
        return entries.sortedWith(
            compareBy(
                { priority(it.stage) },
                { it.stage.transferOrNull?.startedAt ?: it.stage.facts.addedAt },
                { it.stage.facts.addedAt },
            ),
        )
    }

    private suspend fun ensurePump() {
        mutex.withLock {
            if (pumpJob?.isActive == true) return
            // Keep the app process alive while we have work to pump. The service
            // stops itself once the pump is no longer active.
            _pumpActive.value = true
            pump.start()
            pumpJob =
                scope.launch(io) {
                    try {
                        pump()
                    } catch (e: Exception) {
                        log.error(e, "DownloadQueue pump crashed")
                        // Nothing pumps any more: let the service go. The next ensurePump()
                        // starts both again.
                        _pumpActive.value = false
                    }
                }
        }
    }

    /**
     * What one poll did to a download: the entry before it, with the engine's numbers, the engine's
     * [event] and the transition it led to.
     */
    private class Polled(
        val before: Entry,
        val event: DownloadEvent,
        val stage: DownloadStage,
        val effects: List<DownloadEffect>,
    )

    private suspend fun pump() {
        while (true) {
            // 1. Poll active downloads and transition completed/failed. Paused entries
            //    keep their engine task active, so poll them too so we can
            //    flip back to Downloading when the engine resumes (e.g. wifi reconnects).
            val active =
                _entries.value.filter {
                    it.stage is DownloadStage.Running || it.stage is DownloadStage.Paused
                }
            // Prune speed samples for download ids no longer active (removed,
            // completed, or failed).
            if (lastSamples.isNotEmpty() || lastMediaStreamRetryCheck.isNotEmpty()) {
                val activeDlIds = active.mapNotNull { it.downloadId }.toSet()
                lastSamples.keys.retainAll(activeDlIds)
                lastMediaStreamRetryCheck.keys.retainAll(activeDlIds)
            }
            if (active.isNotEmpty()) {
                val now = wallClock()
                val dlIds = active.mapNotNull { it.downloadId }
                val polledAt = monotonicClock()
                val sampleAtMs = polledAt / 1_000_000L
                val snapshots = downloader.getProgress(dlIds)
                // By download, not by item: a restore can leave two entries of one item (#1106).
                val polled = linkedMapOf<Long, Polled>()
                for (entry in active) {
                    val dlId = entry.downloadId ?: continue
                    val snapshot = snapshots[dlId] ?: NO_TASK
                    // A server-side transcode (e.g. a Dolby Vision download) streams
                    // output of unknown length, so the engine reports totalBytes=-1.
                    // Fall back to the item's original file size as an estimate, so the
                    // UI can show an approximate %/ETA instead of a frozen 0%.
                    val originalSize =
                        (entry.item as? Playable)?.sources?.maxOfOrNull { it.size } ?: 0L
                    // A quality-capped transcode is far smaller than the original, so
                    // estimate it from the cap instead (never above the original size).
                    val cappedSize =
                        entry.stage.facts.maxBitrate?.let {
                            estimateCappedDownloadSize(entry.item.runtimeTicks, it)
                        } ?: 0L
                    val estimatedSize =
                        when {
                            cappedSize <= 0L -> originalSize
                            originalSize <= 0L -> cappedSize
                            else -> minOf(cappedSize, originalSize)
                        }
                    val estimating =
                        snapshot.totalBytes <= 0L &&
                            estimatedSize > 0L &&
                            snapshot.bytesDownloaded in 0 until estimatedSize
                    val effectiveTotal = if (estimating) estimatedSize else snapshot.totalBytes
                    // External subtitle/media-stream downloads have no retry/backoff of
                    // their own (unlike this entry's video downloadId, tracked above) — a
                    // transient failure otherwise permanently drops that subtitle track
                    // with no recovery. Throttled and fire-and-forget so this network call
                    // never blocks the poll loop; only while genuinely downloading, not
                    // paused/offline.
                    if (entry.stage is DownloadStage.Running && snapshot.status == EngineStatus.RUNNING) {
                        val lastCheck = lastMediaStreamRetryCheck[dlId]
                        if ((lastCheck == null || sampleAtMs - lastCheck >= MEDIA_STREAM_RETRY_INTERVAL_MS) &&
                            mediaStreamRetriesInFlight.add(dlId)
                        ) {
                            lastMediaStreamRetryCheck[dlId] = sampleAtMs
                            val item = entry.item
                            scope.launch(io) {
                                // A removal or stage transition may have occurred since the poll.
                                if (_entries.value.none {
                                        it.id == entry.id && it.downloadId == dlId && it.stage is DownloadStage.Running
                                    }) return@launch
                                try {
                                    downloader.retryFailedMediaStreams(item, dlId)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    log.warn(e, "Failed to retry media streams for ${item.name}")
                                }
                            }.invokeOnCompletion { mediaStreamRetriesInFlight.remove(dlId) }
                        }
                    }
                    val newProgress =
                        if (estimating) {
                            // Cap at 99: the estimate may undershoot, and we only want
                            // to show 100% once the download has genuinely completed.
                            (snapshot.bytesDownloaded * 100 / estimatedSize).toInt().coerceIn(0, 99)
                        } else {
                            snapshot.progress.coerceAtLeast(0).coerceAtMost(100)
                        }
                    val speedSample =
                        nextDownloadSpeed(
                            prevSample = lastSamples[dlId],
                            currentBytes = snapshot.bytesDownloaded,
                            nowMs = sampleAtMs,
                            previousSpeed = entry.bytesPerSecond,
                        )
                    val speed = speedSample.bytesPerSecond
                    if (speedSample.advanced) {
                        lastSamples[dlId] = snapshot.bytesDownloaded to sampleAtMs
                    }
                    // Rows 12 to 16 and 19 to 21: what the engine reported.
                    val stage = entry.stage
                    val reported =
                        TransferProgress(
                            percent = newProgress,
                            bytesDownloaded = snapshot.bytesDownloaded,
                            totalBytes = effectiveTotal,
                            totalBytesEstimated = estimating,
                            bytesPerSecond = speed,
                        )
                    val event = engineEvent(dlId, snapshots[dlId], reported)
                    val transition = decide(entry.id, stage, event, now)
                    val next = transition.stage ?: continue
                    val bytesChanged =
                        snapshot.bytesDownloaded != entry.bytesDownloaded ||
                            effectiveTotal != entry.totalBytes ||
                            estimating != entry.totalBytesEstimated
                    val speedChanged = isSignificantSpeedChange(entry.bytesPerSecond, speed)
                    if (
                        next::class != stage::class ||
                            newProgress != entry.progress ||
                            bytesChanged ||
                            speedChanged
                    ) {
                        val before =
                            entry.copy(
                                bytesDownloaded = snapshot.bytesDownloaded,
                                totalBytes = effectiveTotal,
                                totalBytesEstimated = estimating,
                            )
                        polled[dlId] = Polled(before, event, next, transition.effects)
                    }
                }
                if (polled.isNotEmpty()) {
                    // Finalize completed downloads (rename .download → final, update
                    // DB path) BEFORE pushing the new state to observers. The
                    // DownloadsViewModel reacts to busy→idle by reloading the
                    // library — if we push first, that reload races the rename
                    // and the library tab comes up empty.
                    for ((id, done) in polled.entries.toList()) {
                        val finalize =
                            done.effects.filterIsInstance<DownloadEffect.Finalize>().firstOrNull()
                                ?: continue
                        val finalized =
                            try {
                                downloader.finalizeDownload(finalize.downloadId)
                            } catch (e: Exception) {
                                log.error(e, "finalizeDownload threw for ${done.before.item.name}")
                                false
                            }
                        if (!finalized) {
                            // CE (#848), row 18: the transfer is done but the file is not where
                            // the item is played from, so it is not completed. The downloader keeps
                            // the finished `.download` file and its row: Retry finalizes it again.
                            log.error(
                                null,
                                "Failed to finalize ${done.before.item.name} (id=${finalize.downloadId})",
                            )
                        }
                        val event =
                            if (finalized) DownloadEvent.Finalized(finalize.downloadId)
                            else DownloadEvent.FinalizeFailed(finalize.downloadId)
                        val outcome = decide(done.before.id, done.stage, event, now)
                        val stage = outcome.stage ?: continue
                        polled[id] = Polled(done.before, done.event, stage, outcome.effects)
                    }
                    // Row 19: the retry waits from now, after the finalize above, so a slow
                    // finalize does not eat into the backoff.
                    val afterFinalize = wallClock()
                    for ((id, done) in polled.entries.toList()) {
                        if (done.stage !is DownloadStage.Queued) continue
                        val retry =
                            decide(done.before.id, done.before.stage, done.event, afterFinalize)
                        polled[id] =
                            Polled(done.before, done.event, retry.stage ?: continue, retry.effects)
                    }
                    val updates = mutableMapOf<Long?, Entry>()
                    val autoRetried = mutableListOf<ItemId>()
                    val exhausted = mutableListOf<Entry>()
                    for ((id, done) in polled) {
                        val stage = done.stage
                        // A failed download keeps its partial .download file and source row so
                        // the next attempt (auto-retry or manual retry) can resume from where it
                        // left off via Range. Only the speed sample goes.
                        if (stage is DownloadStage.Queued || stage is DownloadStage.Failed) {
                            done.before.downloadId?.let { lastSamples.remove(it) }
                        }
                        // CE (#560), row 19: a retry goes straight to waiting for it, in the same
                        // update as everything else. Published as Failed first, a queue with
                        // nothing else in flight looked finished in between.
                        if (stage is DownloadStage.Queued) {
                            autoRetried.add(done.before.id)
                            log.info(
                                "Auto-retry #${stage.facts.retryCount} for ${done.before.item.name} in ${retryBackoffMs(done.before.stage.facts.retryCount) / 1000}s",
                            )
                        }
                        if (DownloadEffect.NotifyFailure in done.effects) exhausted.add(done.before)
                        updates[id] =
                            stage.toEntry(
                                done.before.item,
                                previous = done.before,
                                failure =
                                    (stage as? DownloadStage.Failed)?.reason?.let(::failureText),
                                fromEngine = true,
                            )
                    }
                    val updated = { e: Entry ->
                        updates[e.downloadId]?.takeIf { it.id == e.id } ?: e
                    }
                    mutex.withLock { setEntries(sort(_entries.value.map(updated))) }
                    autoRetried.forEach { syncPendingRow(it) }
                    // CE (#912), row 22: the server was confirmed while these failures were being
                    // decided: that confirmation found them still running, so it is applied now.
                    if (exhausted.isNotEmpty()) {
                        val confirmedAt = lastServerConfirmedAt.takeIf { it != 0L }
                        retryAfterServerReturned(
                            DownloadEvent.ServerConfirmedDuringPoll(polledAt, confirmedAt),
                        )
                    }
                    // A finished download changes what the screens show (#251).
                    if (polled.values.any { DownloadEffect.PublishDataChange in it.effects }) {
                        dataChanges.onChanged()
                    }
                    // Notify for the failures that stay failed.
                    exhausted.forEach { failureNotice.notifyFailed(it.item) }
                    for (done in polled.values) {
                        if (done.stage is DownloadStage.Finished) {
                            done.before.downloadId?.let { lastSamples.remove(it) }
                        }
                    }
                }
            }

            // 2. Fill free slots from Pending queue. Without a network nothing can start: the
            //    pending entries wait for it instead of failing (#530).
            val online = connectivity.isOnline()
            markWaitingForNetwork(waiting = !online)
            val maxConcurrent = settings.maxConcurrentDownloads
            // The choice is the rule of `domain`: a running or paused download holds its slot.
            val pending =
                nextDownloads(_entries.value, { it.stage }, wallClock(), maxConcurrent, online)
            for (entry in pending) startDownload(entry)

            // 3. Decide whether to keep pumping (under mutex to avoid starvation race
            //    with enqueue calling ensurePump between our check and our nulling of
            //    pumpJob).
            val shouldExit = mutex.withLock {
                if (!hasDownloadWork(_entries.value)) {
                    pumpJob = null
                    _pumpActive.value = false
                    true
                } else {
                    false
                }
            }
            if (shouldExit) return
            delay(pollIntervalMs(_entries.value.count { it.stage is DownloadStage.Running }))
        }
    }

    /**
     * The machine's event for what the engine reported for [downloadId]; null [snapshot]: no task.
     */
    private fun engineEvent(
        downloadId: Long,
        snapshot: Downloader.Progress?,
        reported: TransferProgress,
    ): DownloadEvent =
        when (snapshot?.status) {
            // Row 15: the engine has no task for it.
            null -> DownloadEvent.EngineLost(downloadId)
            EngineStatus.PENDING,
            EngineStatus.RUNNING -> DownloadEvent.EngineRunning(downloadId, reported)
            EngineStatus.PAUSED -> DownloadEvent.EnginePaused(downloadId, reported)
            EngineStatus.SUCCEEDED -> DownloadEvent.EngineSucceeded(downloadId, reported)
            EngineStatus.FAILED ->
                DownloadEvent.EngineFailed(downloadId, snapshot.httpStatus, reported)
        }

    private suspend fun startDownload(entry: Entry) {
        val attemptId = nextStartAttemptId.incrementAndGet()
        val activeEntry = mutex.withLock {
            // Row 5: the slot and the network were checked by the pump. The entry it chose, or one
            // of
            // its item that may start now: not a sibling still in its backoff (#1106).
            val now = wallClock()
            val current =
                _entries.value.firstOrNull { it === entry }
                    ?: _entries.value.firstOrNull { it.id == entry.id && it.mayStart(now) }
                    ?: return
            val stage = current.stage
            val start = DownloadEvent.Start(attemptId)
            val next = decide(current.id, stage, start, now).stage
            if (next == null || next == stage) return
            val marked = next.toEntry(current.item, previous = current)
            setEntries(_entries.value.map { if (it === current) marked else it })
            marked
        }
        val storageIndex = settings.downloadStorageIndex?.toIntOrNull() ?: 0
        // A Dolby Vision item (with the setting on) or a quality-capped download may
        // be transcoded server-side, which makes the download's length unknown up
        // front — flag it so the UI can say so.
        val facts = activeEntry.stage.facts
        val guess =
            facts.maxBitrate != null ||
                (settings.downloadTranscodeDolbyVision && activeEntry.item.hasDolbyVision())
        val start =
            try {
                downloader.downloadItem(
                    item = activeEntry.item,
                    storageIndex = storageIndex,
                    maxBitrate = facts.maxBitrate,
                    smartQueued = facts.smartQueued,
                    resumeDownloadId = activeEntry.resumeDownloadId,
                    sourceId = facts.sourceId,
                )
            } catch (e: Exception) {
                log.error(e, "downloadItem threw for ${activeEntry.item.name}")
                // A generic text: the exception's own message could show URLs or a stack.
                DownloadStart.Failed(DownloadFailure.DownloadingError)
            }

        // Rows 6 to 10. A start that failed because the network went away is not a failure of the
        // download: it waits for the network as the queue does and is not counted as a retry
        // (#530). A failure while online stays Failed, with Retry, and goes on when the server is
        // back (#912).
        val event =
            when (start) {
                is DownloadStart.Started ->
                    DownloadEvent.Started(attemptId, start.downloadId, start.transcoded ?: guess)
                is DownloadStart.Failed ->
                    DownloadEvent.StartFailed(attemptId, start.reason, connectivity.isOnline())
            }
        val errorText = (start as? DownloadStart.Failed)?.let { failureText(it.reason) }
        var effects = emptyList<DownloadEffect>()
        mutex.withLock {
            val current =
                _entries.value.firstOrNull {
                    it.id == activeEntry.id &&
                        (it.stage as? DownloadStage.Queued)?.startAttemptId == attemptId
                }
            val stage = current?.stage
            val transition = decide(activeEntry.id, stage, event, wallClock())
            effects = transition.effects
            val next = transition.stage
            if (current == null || next == null || next == stage) return@withLock
            val updated = next.toEntry(current.item, previous = current, failure = errorText)
            setEntries(sort(_entries.value.map { if (it === current) updated else it }))
        }
        // CE (#1002): the pending row goes only once the downloader has written (or resumed) a
        // source row; a start that waits for the network saves it again. If the process dies
        // between the two writes, restoreAll() skips any pending row whose item already has an
        // active download.
        if (
            DownloadEffect.DeletePendingRow in effects || DownloadEffect.SavePendingRow in effects
        ) {
            syncPendingRow(activeEntry.id)
        }
        // Rows 7 and 8 (#1003): the entry was removed while the download started, maybe queued
        // again since. The engine task belongs to no live attempt, so it is cancelled instead of
        // attached to a newer entry.
        for (orphan in effects.filterIsInstance<DownloadEffect.CancelDownload>()) {
            try {
                downloader.cancelDownload(activeEntry.item, orphan.downloadId)
            } catch (e: Exception) {
                log.error(e, "Failed to clean up orphaned download ${activeEntry.item.name}")
            }
        }
    }

    /** Waiting, not being started, and past its retry time: the rule of `domain`. */
    private fun Entry.mayStart(now: Long): Boolean = stage.mayStart(now)

    /**
     * Whether the `pending_downloads` row of a download with this entry is kept: while it is
     * queued, and while it failed waiting for the server (#1002, row 10).
     */
    private fun Entry.needsPendingRow(): Boolean =
        when (val current = stage) {
            is DownloadStage.Queued -> true
            is DownloadStage.Failed -> current.resumesWhenServerReturns
            else -> false
        }

    /**
     * Reconciles the pending row for [id] with the current queue entry. [pendingRowMutex] prevents
     * concurrent enqueue, remove and start completions from leaving stale rows (#1002, #1003).
     */
    private suspend fun syncPendingRow(id: ItemId) {
        pendingRowMutex.withLock {
            val entry = mutex.withLock { _entries.value.firstOrNull { it.id == id } }
            if (entry != null && entry.needsPendingRow()) {
                var saved = false
                try {
                    val facts = entry.stage.facts
                    downloader.savePendingDownload(Downloader.PendingDownload(entry.item, facts))
                    saved = true
                } catch (e: Exception) {
                    log.error(e, "Failed to persist pending download ${entry.item.name}")
                }
                if (saved) {
                    val dropped = mutex.withLock {
                        _entries.value.none { it.id == id && it.needsPendingRow() }
                    }
                    if (dropped) {
                        try {
                            downloader.removePendingDownload(id)
                        } catch (e: Exception) {
                            log.error(e, "Failed to drop stale pending row for ${entry.item.name}")
                        }
                    }
                }
            } else {
                try {
                    downloader.removePendingDownload(id)
                } catch (e: Exception) {
                    log.error(e, "Failed to drop persisted pending row for ${id.asString()}")
                }
            }
        }
    }

    /**
     * The machine's transition for [event] at [stage], for the download of item [id]. A pair the
     * table does not name changes nothing and is logged, except for the events sent to every entry,
     * which apply to some stages only.
     */
    private fun decide(
        id: ItemId,
        stage: DownloadStage?,
        event: DownloadEvent,
        now: Long,
    ): Transition {
        val transition = stage.on(event, now)
        if (!transition.legal && !event.isBroadcast) {
            log.warn(
                null,
                "Download ${id.asString()}: $event does not apply to ${stage?.javaClass?.simpleName}",
            )
        }
        return transition
    }

    /** The text of a failure: of a start (row 10) or one the poll decided (rows 18, 20, 21). */
    private fun failureText(reason: DownloadFailure): DownloadText = texts.failureText(reason)

    /** Marks the Pending entries as waiting for the network, or clears the mark (#530). */
    private suspend fun markWaitingForNetwork(waiting: Boolean) {
        fun stale(entry: Entry) =
            (entry.stage as? DownloadStage.Queued)?.let { it.waitingForNetwork != waiting } == true
        if (_entries.value.none(::stale)) return
        mutex.withLock {
            val now = wallClock()
            // Row 11: only a queued download follows the network.
            val event = DownloadEvent.NetworkChanged(online = !waiting)
            setEntries(
                _entries.value.map { entry ->
                    val stage = entry.stage
                    val next = decide(entry.id, stage, event, now).stage
                    if (next == null || next == stage) entry
                    else next.toEntry(entry.item, previous = entry)
                },
            )
        }
    }

    /** For a queue built by hand, as the tests do: connectivity is not part of what they test. */
    private object AlwaysOnline : NetworkConnectivity {
        override fun isOnline() = true

        override fun isMetered() = false

        override fun isRoaming() = false
    }

    companion object {
        /** Minimum gap between checks for failed external subtitle/media-stream downloads. */
        private const val MEDIA_STREAM_RETRY_INTERVAL_MS = 30_000L

        /** What the engine reports for a download it has no task for (row 15). */
        private val NO_TASK = Downloader.Progress(EngineStatus.FAILED, 0, -1L, -1L)

        /** A 4xx the machine takes as permanent, and a 5xx it does not (#383). */
        private const val PERMANENT_STATUS = 404
        private const val TRANSIENT_STATUS = 503

        /**
         * CE (#560, #912), rows 19 to 21: what a download the engine [failed] becomes, as the
         * machine decides it: with retries left it waits for the next, else it stays failed, and
         * goes on when the server is back if it had no reason. [permanent] (#383) stands for a 4xx,
         * a failure with a text for another status. [failed] is a Failed entry that failed in a
         * transfer. Kept for the tests; the pump asks the machine.
         */
        internal fun afterFailure(failed: Entry, permanent: Boolean, now: Long): Entry {
            val stage = failed.stage as DownloadStage.Failed
            val httpStatus =
                when {
                    permanent -> PERMANENT_STATUS
                    failed.failure != null -> TRANSIENT_STATUS
                    else -> null
                }
            val transfer = stage.transfer!!
            val running = DownloadStage.Running(stage.facts, transfer)
            val event =
                DownloadEvent.EngineFailed(transfer.downloadId, httpStatus, transfer.progress)
            return when (val next = running.on(event, now).stage) {
                is DownloadStage.Failed ->
                    failed.copy(
                        stage =
                            stage.copy(resumesWhenServerReturns = next.resumesWhenServerReturns),
                    )
                else -> next!!.toEntry(failed.item, previous = failed)
            }
        }
    }
}
