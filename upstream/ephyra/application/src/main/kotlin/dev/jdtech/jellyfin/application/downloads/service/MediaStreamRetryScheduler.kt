package dev.jdtech.jellyfin.application.downloads.service

import dev.jdtech.jellyfin.application.downloads.port.DownloadQueueLog
import dev.jdtech.jellyfin.application.downloads.port.Downloader
import dev.jdtech.jellyfin.domain.catalog.model.Item
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Owns the monotonic dispatch throttle and single-flight lifetime of sidecar retry checks.
 * The queue still owns transfer eligibility. No lock spans a callback or a network request.
 */
internal class MediaStreamRetryScheduler(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val downloader: Downloader,
    private val log: DownloadQueueLog,
) {
    private val admission = MediaStreamRetryAdmission()

    fun retainActive(ids: Set<Long>) = admission.retainActive(ids)

    fun schedule(item: Item, id: Long, nowMs: Long, stillRunning: () -> Boolean) {
        if (!admission.reserve(id, nowMs)) return
        scope.launch(io) {
            if (!stillRunning()) return@launch
            try {
                downloader.retryFailedMediaStreams(item, id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn(e, "Failed to retry media streams for ${item.name}")
            }
        }.invokeOnCompletion { admission.complete(id) }
    }
}

/** Atomic ownership and cooldown, independent of coroutine execution and transfer state. */
internal class MediaStreamRetryAdmission(private val intervalMs: Long = 30_000L) {
    private val lastDispatch = mutableMapOf<Long, Long>()
    private val inFlight = mutableSetOf<Long>()

    init { require(intervalMs > 0) }

    @Synchronized
    fun reserve(id: Long, nowMs: Long): Boolean {
        if (id in inFlight) return false
        val previous = lastDispatch[id]
        if (previous != null && nowMs - previous < intervalMs) return false
        inFlight.add(id)
        lastDispatch[id] = nowMs
        return true
    }

    @Synchronized
    fun complete(id: Long) {
        inFlight.remove(id)
    }

    @Synchronized
    fun retainActive(ids: Set<Long>) {
        lastDispatch.keys.retainAll(ids)
        // Removed transfers may still have a suspended request; only completion releases it.
    }
}
