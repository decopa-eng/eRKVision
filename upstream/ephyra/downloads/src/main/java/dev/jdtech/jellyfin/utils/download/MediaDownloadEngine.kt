package dev.jdtech.jellyfin.utils.download

import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.downloads.port.EngineStatus
import dev.jdtech.jellyfin.di.DownloadHttpClient
import dev.jdtech.jellyfin.domain.downloads.rule.shouldPauseTransfer
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import timber.log.Timber

// Pure helpers (file-top-level so they are unit-testable) ----------------------
// The network rule, shouldPauseTransfer, is in domain (ADR 0003 step 8).

/** Plan returned by [resolveResumePlan] describing where to seek and what the total size is. */
internal data class ResumePlan(
    val startByte: Long,
    val totalBytes: Long,
    /** True when the file is already complete; the caller should treat it as SUCCESSFUL. */
    val complete: Boolean,
)

/**
 * Maps an HTTP response code to a resume plan.
 *
 * - 206 Partial Content: resume at [existingLength]; total derived from Content-Range header or as
 *   existingLength+contentLength.
 * - 200 OK: server ignored the Range header (e.g. transcode/DV case) - truncate and restart.
 * - 416 Range Not Satisfiable: file is already complete.
 * - Other codes: caller is expected to throw before calling; this is a defensive path.
 */
internal fun resolveResumePlan(
    code: Int,
    existingLength: Long,
    contentLength: Long,
    contentRangeTotal: Long,
): ResumePlan =
    when (code) {
        206 -> {
            val total =
                if (contentRangeTotal > 0) {
                    contentRangeTotal
                } else if (contentLength >= 0) {
                    existingLength + contentLength
                } else {
                    -1L
                }
            ResumePlan(startByte = existingLength, totalBytes = total, complete = false)
        }
        200 -> ResumePlan(startByte = 0L, totalBytes = contentLength, complete = false)
        416 -> ResumePlan(startByte = existingLength, totalBytes = existingLength, complete = true)
        else -> ResumePlan(startByte = 0L, totalBytes = contentLength, complete = false)
    }

/**
 * Parses the numeric total from a Content-Range response header.
 *
 * - "bytes 200-1023/1024" returns 1024
 * - wildcard total ("bytes 0-0/&#42;") or null or malformed returns -1
 */
internal fun parseContentRangeTotal(header: String?): Long {
    if (header == null) return -1L
    // Format: bytes <start>-<end>/<total>  or  bytes <start>-<end>/asterisk
    val slashIndex = header.lastIndexOf('/')
    if (slashIndex < 0) return -1L
    val totalStr = header.substring(slashIndex + 1).trim()
    if (totalStr == "*") return -1L
    return totalStr.toLongOrNull() ?: -1L
}

/**
 * The server answered with an HTTP error. Not a lost connection, so it must not be treated as one
 * (#383): the engine fails at once and keeps [code] for the queue to show.
 */
internal class HttpStatusException(val code: Int, id: Long) :
    IOException("HTTP $code for download id=$id")

// A resume must describe a single, bounded byte range. Unknown totals cannot prove completion.
private data class DeclaredRange(val start: Long, val length: Long, val total: Long)

private fun declaredRange(header: String?): DeclaredRange? {
    val match = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        .matchEntire(header?.trim().orEmpty()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    val total = match.groupValues[3].toLongOrNull() ?: return null
    if (start > end || end >= total) return null
    return DeclaredRange(start, end - start + 1, total)
}

private fun unsatisfiedTotal(header: String?): Long? =
    Regex("bytes \\*/([0-9]+)", RegexOption.IGNORE_CASE)
        .matchEntire(header?.trim().orEmpty())?.groupValues?.get(1)?.toLongOrNull()

// Private exception used for mid-transfer pause ---------------------------------

private class PausedMidTransfer : Exception()

/**
 * CE (#850): the answer to a resume is from another file than the partial one. The partial is
 * truncated and the transfer starts over at byte 0.
 */
private class RestartTransfer : Exception()

// Engine ------------------------------------------------------------------------

/**
 * Singleton OkHttp-backed download engine. Manages a registry of in-flight (and terminal) download
 * tasks keyed by Long id. Each task runs in the engine's own [CoroutineScope].
 *
 * Thread-safety: the registry is a [ConcurrentHashMap]. Individual task state fields are
 *
 * @Volatile and written only by the task's own coroutine. Reads from outside are
 *   eventually-consistent snapshots, acceptable for progress polling.
 */
@Singleton
class MediaDownloadEngine
@Inject
constructor(
    @DownloadHttpClient private val client: OkHttpClient,
    private val connectivity: NetworkConnectivity,
    private val validators: ResumeValidatorStore = InMemoryResumeValidatorStore(),
) {
    // Public API types ---------------------------------------------------------

    data class Snapshot(
        val status: EngineStatus,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        /** The HTTP status the server failed the download with, or null. */
        val httpStatus: Int? = null,
    )

    data class Request(
        val id: Long,
        val url: String,
        val destFile: File,
        val allowMetered: Boolean,
        val allowRoaming: Boolean,
        /**
         * False when [url] is a live server-side transcode. Two consequences: no Range header is
         * ever sent (the server cannot serve a byte offset of a transcode without silently
         * re-encoding from zero first, which stalls the response past any timeout — restarting from
         * byte 0 is faster and predictable), and a much longer read timeout is used (the encoder
         * may legitimately pause the stream while it works or throttles).
         */
        val resumable: Boolean = true,
    )

    // Engine internals ---------------------------------------------------------

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Client for non-resumable (transcoded) transfers: same pool/dispatcher as [client], but with a
     * read timeout generous enough to sit through server-side encoder pauses (Jellyfin throttles or
     * briefly stalls live transcodes).
     */
    private val transcodeClient by lazy {
        client.newBuilder().readTimeout(5, TimeUnit.MINUTES).build()
    }

    /** Per-task mutable state held in the registry. */
    private inner class TaskState(val request: Request) {
        @Volatile var status: EngineStatus = EngineStatus.PENDING
        @Volatile var bytesDownloaded: Long = 0L
        @Volatile var totalBytes: Long = -1L
        @Volatile var httpStatus: Int? = null
        var job: Job? = null

        /**
         * The in-flight OkHttp call. Held so [cancel] can interrupt the blocking `source.read()`
         * immediately — `job.cancel()` alone cannot, since the transfer loop has no suspension
         * points while reading. Without this a cancelled download keeps writing for up to the read
         * timeout, racing the file delete in deleteItem.
         */
        @Volatile var call: okhttp3.Call? = null
    }

    private val registry = ConcurrentHashMap<Long, TaskState>()

    // Public methods -----------------------------------------------------------

    /**
     * Start or resume the transfer for [request.id].
     *
     * Idempotent while the task is ACTIVE (PENDING / RUNNING / PAUSED). If the existing task is
     * TERMINAL (SUCCEEDED / FAILED) or absent, (re)starts, picking up from the partial file on
     * disk.
     */
    fun start(request: Request) {
        startTracked(request)
    }

    /** Internal completion handle for the exact generation, not a later task with the same ID. */
    @Synchronized
    internal fun startTracked(request: Request): Job {
        val existing = registry[request.id]
        if (existing != null) {
            val status = existing.status
            if (
                status == EngineStatus.PENDING ||
                    status == EngineStatus.RUNNING ||
                    status == EngineStatus.PAUSED
            ) {
                // Already active -- idempotent no-op.
                return checkNotNull(existing.job)
            }
            // Terminal: cancel/clear old call + job before replacing.
            existing.call?.cancel()
            existing.job?.cancel()
        }

        val state = TaskState(request)
        registry[request.id] = state
        return scope.launch { runTask(state) }.also { state.job = it }
    }

    /**
     * Abort the in-flight transfer for [id] and remove it from the registry. Does NOT delete the
     * partial file on disk. Safe to call on an unknown or terminal id.
     * Waits for an already admitted local file mutation, never for a network read.
     *
     * `@Synchronized` (same monitor as [startTracked] and the call-publish block in [httpTransfer]) so a
     * cancel cannot interleave with task construction: it always observes a fully assigned `job`,
     * and either sees the published `call` (and cancels it) or removes the task before
     * [httpTransfer] publishes the call (which then bails before `execute()`).
     */
    @Synchronized
    fun cancel(id: Long) {
        val state = registry[id] ?: return
        // Interrupt blocking HTTP before waiting for any local file mutation to finish.
        state.call?.cancel()
        state.job?.cancel()
        synchronized(state) {
            // Removal and validator cleanup share the mutation monitor. A replacement
            // cannot start until cancel returns, and stale writes cannot pass this boundary.
            registry.remove(id)
            validators.put(state.request.destFile, null)
        }
    }

    /** Returns a point-in-time [Snapshot] for [id], or null if the engine has no record. */
    fun snapshot(id: Long): Snapshot? {
        val state = registry[id] ?: return null
        return Snapshot(
            status = state.status,
            bytesDownloaded = state.bytesDownloaded,
            totalBytes = state.totalBytes,
            httpStatus = state.httpStatus,
        )
    }

    /** Returns snapshots for all [ids] that the engine has records for. Missing ids are absent. */
    fun snapshots(ids: List<Long>): Map<Long, Snapshot> {
        return ids.mapNotNull { id -> snapshot(id)?.let { id to it } }.toMap()
    }

    /** Returns the ids of all tasks currently in the registry (active and terminal). */
    fun liveTaskIds(): Set<Long> = registry.keys.toSet()

    /**
     * Returns the absolute paths of all destination files for tasks currently in the registry. Used
     * as a race-guard in orphan sweeps: any path in this set must not be deleted even if it is not
     * in the DB yet.
     */
    fun liveTaskPaths(): Set<String> =
        registry.values.map { it.request.destFile.absolutePath }.toSet()

    // A reused numeric ID is not proof that this coroutine still owns the transfer.
    private fun requireCurrentTask(state: TaskState) {
        if (registry[state.request.id] !== state) {
            throw CancellationException("Download ${state.request.id} is no longer current")
        }
    }

    // Protect only local mutations; never hold this monitor during a network read.
    // cancel() takes the same monitor before removing the generation and clearing its validator.
    private fun <T> withCurrentFile(state: TaskState, block: () -> T): T = synchronized(state) {
        requireCurrentTask(state)
        block()
    }

    // Transfer loop ------------------------------------------------------------

    /** True when the current network state means the transfer for [req] must wait. */
    private fun pausedForNetwork(req: Request): Boolean =
        shouldPauseTransfer(
            isOnline = connectivity.isOnline(),
            isMetered = connectivity.isMetered(),
            isRoaming = connectivity.isRoaming(),
            allowMetered = req.allowMetered,
            allowRoaming = req.allowRoaming,
        )

    private suspend fun runTask(state: TaskState) {
        state.status = EngineStatus.PENDING
        val req = state.request

        while (true) {
            requireCurrentTask(state)
            if (pausedForNetwork(req)) {
                state.status = EngineStatus.PAUSED
                delay(2_000)
                continue
            }

            state.status = EngineStatus.RUNNING
            try {
                httpTransfer(state)
                state.status = EngineStatus.SUCCEEDED
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: PausedMidTransfer) {
                // Network became metered/roaming mid-transfer; loop back to top to re-evaluate.
                continue
            } catch (e: RestartTransfer) {
                Timber.i("Download id=${req.id}: the server's file changed; starting over")
                continue
            } catch (e: HttpStatusException) {
                // The server answered, so the network is fine: fail now with the status instead
                // of showing "Waiting for network" (#383). The queue decides whether to retry.
                Timber.w(e, "Server refused download id=${req.id}")
                state.httpStatus = e.code
                state.status = EngineStatus.FAILED
                return
            } catch (e: IOException) {
                // Connectivity dropping (or turning metered/roaming-disallowed) under an
                // active read surfaces here as an IOException before any mid-transfer
                // checkpoint is hit. That is NOT a real failure — DownloadManager used to
                // auto-pause on network loss. Pause and loop so we hold (alive) until the
                // network returns, then resume from the partial via Range, instead of dying
                // and falling to the queue's slow 30s/2m/10m backoff retry.
                if (pausedForNetwork(req)) {
                    Timber.i(
                        "Download id=${req.id} interrupted by connectivity loss; pausing to resume",
                    )
                    continue
                }
                // The socket error can race ahead of ConnectivityManager updating its state,
                // so isOnline() may still report true for a moment after Wi-Fi drops. Give it
                // a brief grace window and re-check before treating this as a real failure.
                state.status = EngineStatus.PAUSED
                delay(1_500)
                if (pausedForNetwork(req)) {
                    Timber.i("Download id=${req.id} paused after connectivity dropped; will resume")
                    continue
                }
                Timber.w(e, "Download failed for id=${req.id}; partial file kept for resume")
                state.status = EngineStatus.FAILED
                return
            } catch (e: Exception) {
                Timber.e(e, "Unexpected download error for id=${req.id}")
                state.status = EngineStatus.FAILED
                return
            }
        }
    }

    /**
     * Executes the actual HTTP byte transfer for [state]. Throws [PausedMidTransfer] if the network
     * becomes restricted mid-stream (caller loops back). Throws [IOException] on HTTP error or I/O
     * failure. On exception the partial file is left on disk for future resume.
     */
    @Throws(IOException::class, PausedMidTransfer::class)
    private fun httpTransfer(state: TaskState) {
        val req = state.request
        val existingLen = if (req.destFile.exists()) req.destFile.length() else 0L
        val resuming = existingLen > 0L && req.resumable
        val stored = if (resuming) validators.get(req.destFile) else null

        val httpRequest =
            okhttp3.Request.Builder()
                .url(req.url)
                .apply {
                    if (resuming) {
                        header("Range", "bytes=$existingLen-")
                        // CE (#850): a server whose file changed answers 200 with the whole new
                        // file instead of a 206 that would append to the old bytes.
                        stored?.ifRange?.let { header("If-Range", it) }
                    }
                }
                .build()

        // Transcoded streams pause while the server encodes; the regular read
        // timeout would misread those pauses as a dead connection.
        val effectiveClient = if (req.resumable) client else transcodeClient
        val call = effectiveClient.newCall(httpRequest)
        // Publish the call atomically against cancel() (same monitor). If cancel() already
        // removed this task, bail before the blocking execute() — otherwise execute() would
        // run an uninterruptible network transfer to completion as an orphan. If we publish
        // first, a later cancel() sees the call and cancels it.
        synchronized(this) {
            requireCurrentTask(state)
            state.call = call
        }
        val response = call.execute()
        try {
            requireCurrentTask(state)
            val code = response.code
            val rangeHeader = response.header("Content-Range")
            val body = response.body
            val contentLength = body.contentLength()

            when (code) {
                200,
                206,
                416 -> Unit // handled below
                else -> throw HttpStatusException(code, req.id)
            }

            val range = if (code == 206) {
                if (!resuming) throw IOException("Unsolicited partial download response")
                declaredRange(rangeHeader) ?: throw IOException("Invalid partial download range")
            } else null
            val contentRangeTotal = when (code) {
                206 -> requireNotNull(range).total
                416 -> {
                    if (!resuming) throw IOException("Unsolicited unsatisfied download range")
                    unsatisfiedTotal(rangeHeader) ?: throw IOException("Missing unsatisfied range length")
                }
                else -> -1L
            }
            if (code == 416 && contentRangeTotal == 0L) {
                throw IOException("Empty remote download")
            }
            val responseValidator = ifRangeValidatorOf(response)
            if (code == 206 || code == 416) {
                val matches =
                    resumeMatches(
                        code = code,
                        existingLength = existingLen,
                        stored = stored,
                        responseValidator = responseValidator,
                        contentRangeStart = range?.start ?: -1L,
                        contentRangeTotal = contentRangeTotal,
                    )
                if (!matches || (code == 416 && contentRangeTotal != existingLen)) {
                    // A server or proxy that ignores If-Range, or a file that changed in a way
                    // only the length shows: these bytes do not continue the partial file.
                    withCurrentFile(state) {
                        RandomAccessFile(req.destFile, "rw").use { it.setLength(0L) }
                        validators.put(req.destFile, null)
                    }
                    throw RestartTransfer()
                }
                // A partial from before #850, or a record that lacks what this answer names:
                // keep what is known and add the rest, so the next resume is checked.
                val known =
                    ResumeValidator(
                        ifRange = stored?.ifRange ?: responseValidator,
                        totalBytes = stored?.totalBytes?.takeIf { it > 0 } ?: contentRangeTotal,
                    )
                if (req.resumable && known != stored) {
                    withCurrentFile(state) {
                        if (!validators.put(req.destFile, known)) {
                            throw IOException("Could not store resumed download validator")
                        }
                    }
                }
            }

            // An empty media response is not a successful transfer. For a known-empty
            // response, reject before replacing the existing partial or its validator.
            if (code == 200 && contentLength == 0L) {
                throw IOException("Empty download response")
            }
            // Even a positive advertised length can end before the first byte. Inspect
            // one buffered byte before replacing the partial, regardless of the header.
            // Reuse the same source so the lookahead cannot consume data.
            val prefetchedSource = if (code == 200) {
                body.source().also {
                    if (!it.request(1L)) throw IOException("Empty download response")
                }
            } else null
            requireCurrentTask(state)
            val plan = resolveResumePlan(code, existingLen, contentLength, contentRangeTotal)

            if (code == 200 && req.resumable) {
                // The file starts over at byte 0: from now on the partial is this file's. Empty
                // first, so the old bytes never sit under the new validator.
                withCurrentFile(state) {
                    if (req.destFile.exists()) {
                        RandomAccessFile(req.destFile, "rw").use { it.setLength(0L) }
                    }
                    if (!validators.put(req.destFile, ResumeValidator(responseValidator, contentLength))) {
                        throw IOException("Could not store the resume validator of download ${req.id}")
                    }
                }
            }

            if (plan.complete) {
                // 416: file already complete.
                state.bytesDownloaded = plan.startByte
                state.totalBytes = plan.totalBytes
                return
            }

            // For a 200 response (server ignored Range), truncate the file before writing.
            if (plan.startByte == 0L) {
                withCurrentFile(state) {
                    if (req.destFile.exists()) {
                        RandomAccessFile(req.destFile, "rw").use { it.setLength(0L) }
                    }
                }
            }

            if (plan.totalBytes >= 0L && plan.startByte > plan.totalBytes) {
                throw IOException("Download start exceeds expected length")
            }
            state.totalBytes = plan.totalBytes

            val source = prefetchedSource ?: body.source()
            val raf = withCurrentFile(state) { RandomAccessFile(req.destFile, "rw") }
            try {
                raf.seek(plan.startByte)
                state.bytesDownloaded = plan.startByte

                val buf = ByteArray(64 * 1024) // 64 KiB chunks
                var bytesSinceLastMeteredCheck = 0L
                val meteredCheckInterval = 1L * 1024 * 1024 // 1 MiB

                while (true) {
                    val n = source.read(buf)
                    requireCurrentTask(state)
                    if (n == -1) break

                    val received = state.bytesDownloaded - plan.startByte
                    if (
                        (contentLength >= 0L && n.toLong() > contentLength - received) ||
                        (range != null && n.toLong() > range.length - received) ||
                        (plan.totalBytes >= 0L && n.toLong() > plan.totalBytes - state.bytesDownloaded) ||
                        n.toLong() > Long.MAX_VALUE - state.bytesDownloaded
                    ) {
                        // Reject the offending response as a unit. In particular, do not leave
                        // a supposedly complete prefix that a later 416 could mark successful.
                        withCurrentFile(state) {
                            raf.setLength(plan.startByte)
                            state.bytesDownloaded = plan.startByte
                        }
                        throw IOException("Download response exceeds expected length")
                    }
                    withCurrentFile(state) {
                        raf.write(buf, 0, n)
                        state.bytesDownloaded += n
                    }
                    bytesSinceLastMeteredCheck += n

                    if (bytesSinceLastMeteredCheck >= meteredCheckInterval) {
                        bytesSinceLastMeteredCheck = 0L
                        if (pausedForNetwork(req)) {
                            // Keep partial; outer loop will re-evaluate and set PAUSED.
                            throw PausedMidTransfer()
                        }
                    }
                }
                // A clean EOF is not sufficient for a known-length download. A server may
                // return a shorter range, or a body may end early without an exception.
                // Keep its partial bytes for a later retry, but never report completion.
                if (
                    state.bytesDownloaded <= 0L ||
                    (contentLength >= 0L && state.bytesDownloaded - plan.startByte != contentLength) ||
                    (range != null && state.bytesDownloaded - plan.startByte != range.length) ||
                    (plan.totalBytes >= 0L && state.bytesDownloaded != plan.totalBytes)
                ) {
                    throw IOException("Download ended before expected length")
                }
            } finally {
                raf.close()
            }
        } finally {
            response.close()
        }
    }
}
