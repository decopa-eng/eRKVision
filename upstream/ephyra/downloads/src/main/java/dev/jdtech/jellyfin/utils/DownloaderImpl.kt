package dev.jdtech.jellyfin.utils

import android.content.Context
import android.os.Environment
import android.os.StatFs
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.catalog.service.DataChangeEvents
import dev.jdtech.jellyfin.application.downloads.port.DownloadList
import dev.jdtech.jellyfin.application.downloads.port.DownloadMediaStreams
import dev.jdtech.jellyfin.application.downloads.port.DownloadSegmentsAndTrickplay
import dev.jdtech.jellyfin.application.downloads.port.DownloadSettings
import dev.jdtech.jellyfin.application.downloads.port.DownloadSources
import dev.jdtech.jellyfin.application.downloads.port.DownloadStart
import dev.jdtech.jellyfin.application.downloads.port.DownloadUserData
import dev.jdtech.jellyfin.application.downloads.port.DownloadedItemRows
import dev.jdtech.jellyfin.application.downloads.port.Downloader
import dev.jdtech.jellyfin.application.downloads.port.EngineStatus
import dev.jdtech.jellyfin.application.downloads.port.QueuedDownloads
import dev.jdtech.jellyfin.application.downloads.port.StoredMediaStream
import dev.jdtech.jellyfin.application.downloads.port.StoredPendingDownload
import dev.jdtech.jellyfin.application.downloads.port.StoredSource
import dev.jdtech.jellyfin.application.downloads.service.earlierVersionFor
import dev.jdtech.jellyfin.application.downloads.service.isAskedAgain
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.server.port.CurrentAccount
import dev.jdtech.jellyfin.application.server.port.CurrentServerId
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.ItemTrickplayInfo
import dev.jdtech.jellyfin.domain.catalog.model.Movie
import dev.jdtech.jellyfin.domain.catalog.model.Playable
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.MediaStreamId
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.downloads.model.DownloadFailure
import dev.jdtech.jellyfin.domain.downloads.model.DownloadFiles
import dev.jdtech.jellyfin.domain.downloads.rule.ActiveSourceSweep
import dev.jdtech.jellyfin.domain.downloads.rule.AfterSourceRename
import dev.jdtech.jellyfin.domain.downloads.rule.AfterSourceRowWrite
import dev.jdtech.jellyfin.domain.downloads.rule.AfterTrackRename
import dev.jdtech.jellyfin.domain.downloads.rule.FinalizeFacts
import dev.jdtech.jellyfin.domain.downloads.rule.SourceFinalize
import dev.jdtech.jellyfin.domain.downloads.rule.TrackFinalize
import dev.jdtech.jellyfin.domain.downloads.rule.afterSourceRename
import dev.jdtech.jellyfin.domain.downloads.rule.afterSourceRowWrite
import dev.jdtech.jellyfin.domain.downloads.rule.afterTrackRename
import dev.jdtech.jellyfin.domain.downloads.rule.buildDownloadPath
import dev.jdtech.jellyfin.domain.downloads.rule.downloadSource
import dev.jdtech.jellyfin.domain.downloads.rule.estimateCappedDownloadSize
import dev.jdtech.jellyfin.domain.downloads.rule.guessExtension
import dev.jdtech.jellyfin.domain.downloads.rule.isGoneFinishedSource
import dev.jdtech.jellyfin.domain.downloads.rule.shouldDeleteOrphanArtwork
import dev.jdtech.jellyfin.domain.downloads.rule.shouldDeleteOrphanFile
import dev.jdtech.jellyfin.domain.downloads.rule.shouldPruneEmptyDir
import dev.jdtech.jellyfin.domain.downloads.rule.sidecarFileName
import dev.jdtech.jellyfin.domain.downloads.rule.sidecarFor
import dev.jdtech.jellyfin.domain.downloads.rule.sidecarStreams
import dev.jdtech.jellyfin.domain.downloads.rule.sourceFinalize
import dev.jdtech.jellyfin.domain.downloads.rule.sweepActiveSource
import dev.jdtech.jellyfin.domain.downloads.rule.trackFinalize
import dev.jdtech.jellyfin.domain.downloads.rule.transferPercent
import dev.jdtech.jellyfin.domain.downloads.rule.trickplaySheetCount
import dev.jdtech.jellyfin.domain.downloads.rule.versionLike
import dev.jdtech.jellyfin.utils.download.MediaDownloadEngine
import dev.jdtech.jellyfin.utils.download.moveCompletedDownload
import dev.jdtech.jellyfin.utils.download.recoveredCompletedDownload
import dev.jdtech.jellyfin.work.ImagesDownloaderWorker
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Provider
import kotlin.Exception
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

class DownloaderImpl(
    private val context: Context,
    private val downloadList: DownloadList,
    private val itemRows: DownloadedItemRows,
    private val downloadSources: DownloadSources,
    private val downloadStreams: DownloadMediaStreams,
    private val segmentsAndTrickplay: DownloadSegmentsAndTrickplay,
    private val downloadUserData: DownloadUserData,
    private val queuedDownloads: QueuedDownloads,
    private val catalogProvider: Provider<ItemCatalog>,
    private val mediaProvider: Provider<PlaybackMedia>,
    private val accountProvider: Provider<CurrentAccount>,
    private val settings: DownloadSettings,
    private val currentServerId: CurrentServerId,
    // A Provider, so building this @Singleton (during Application.onCreate's field injection) does
    // not set up WorkManager; it is only needed once an image download is started (#250).
    private val workManagerProvider: Provider<WorkManager>,
    private val engine: MediaDownloadEngine,
    private val dataChanges: DataChangeEvents = DataChangeEvents(),
    // CE (#573): the subtitles still downloading when their video finished. Tests shorten both.
    private val mediaStreamFinalizeTimeoutMs: Long = MEDIA_STREAM_FINALIZE_TIMEOUT_MS,
    private val mediaStreamFinalizePollMs: Long = MEDIA_STREAM_FINALIZE_POLL_MS,
) : Downloader {

    companion object {
        private const val PENDING_DOWNLOAD_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
        private const val MEDIA_STREAM_FINALIZE_TIMEOUT_MS = 5L * 60 * 1000
        private const val MEDIA_STREAM_FINALIZE_POLL_MS = 1_000L

        /** What [getProgress] reports for an id the engine has no task for. */
        private val NO_TASK = Downloader.Progress(EngineStatus.FAILED, 0, -1L, -1L)
    }

    private val mediaStreamFinalizeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One job per source id: its subtitles that were not finished with the video (#573). */
    private val mediaStreamFinalizeJobs = ConcurrentHashMap<MediaSourceId, Job>()

    // Resolved per use, never captured: which repository is active (online vs offline) can
    // change at runtime without this @Singleton being recreated. Capturing a fixed instance
    // here goes stale after an offline -> online switch. #967: the roles of the repository it
    // uses.
    private val catalog: ItemCatalog
        get() = catalogProvider.get()

    private val media: PlaybackMedia
        get() = mediaProvider.get()

    private val account: CurrentAccount
        get() = accountProvider.get()

    /**
     * Monotonically-increasing download id counter. Seeded at System.currentTimeMillis() so that
     * fresh ids never collide with ids from a previous app session (time is monotone across
     * restarts). Each new download calls incrementAndGet() so concurrent starts in the same
     * millisecond each get a distinct id.
     */
    private val idCounter = AtomicLong(System.currentTimeMillis())

    override suspend fun downloadItem(
        item: Item,
        storageIndex: Int,
        maxBitrate: Int?,
        smartQueued: Boolean,
        resumeDownloadId: Long?,
        sourceId: MediaSourceId?,
    ): DownloadStart = coroutineScope {
        val transcodeDolbyVision = settings.downloadTranscodeDolbyVision
        val allowMetered = settings.downloadOverMobileData
        val allowRoaming = settings.downloadWhenRoaming
        // CE (#718): read once, so a server switch while this runs cannot store the download, or
        // decide which copy gives way, under another server than the one it started for.
        val serverId = currentServerId.get()

        // ---- RESUME BRANCH -------------------------------------------------------
        // Match the first in-progress .download source row for this item, regardless of
        // the requested sourceId. The queue dedups by item.id so there is at most one
        // active source per item; constraining on sourceId here would miss the resume for
        // multi-source items (a caller that names none gets the rule's pick, which may
        // differ from the one originally downloaded) and would start a duplicate fresh
        // download. CE (#718): only this server's partial file; another server's copy of the item
        // gives way in the fresh branch. #1304: a request that names another version, or has
        // another cap, is another download: the partial goes and it starts fresh.
        val partial =
            try {
                partialSourceOfServer(item, serverId, resumeDownloadId)
            } catch (e: Exception) {
                Timber.w(e, "Failed to query existing source for resume check")
                null
            }
        // A start that names the partial's own id is a recovery, whatever cap it carries.
        val existingSource = partial?.takeIf {
            it.downloadId == resumeDownloadId || it.isAskedAgain(sourceId, maxBitrate)
        }
        if (existingSource == null) partial?.downloadId?.let { cancelDownload(item, it) }

        val existingDownloadId = existingSource?.downloadId
        if (existingSource != null && existingDownloadId != null) {
            val destination = File(existingSource.path)
            if (!isSafeResumeDestination(destination)) {
                // An unavailable volume or an inadmissible restored path must not start a
                // transfer. Keep the row/partial for recovery when storage is available.
                return@coroutineScope DownloadStart.Failed(DownloadFailure.StorageUnavailable)
            }
            return@coroutineScope try {
                // Re-resolve the URL from the server (not persisted). Prefer the existing
                // row's own source id so we resume the same source that was started. #1304:
                // when the server no longer has it, the partial can never be finished: it goes.
                // The quality cap comes from the row, NOT the caller: the partial on
                // disk was written at the row's quality, and mixing URL kinds would
                // append mismatched bytes.
                // The answer also holds the downloads on the device, this partial among them.
                val cap = existingSource.downloadMaxBitrate
                val sources =
                    media.getMediaSources(item.id, true, transcodeDolbyVision, cap).filter {
                        it.type == ItemSourceType.REMOTE
                    }
                val source =
                    sources.firstOrNull { it.id == existingSource.id }
                        ?: return@coroutineScope DownloadStart.Failed(
                            if (sources.isEmpty()) DownloadFailure.NoSources
                            else
                                DownloadFailure.VersionGone.also {
                                    cancelDownload(item, existingDownloadId)
                                },
                        )
                engine.start(
                    MediaDownloadEngine.Request(
                        id = existingDownloadId,
                        url = source.path,
                        destFile = destination,
                        allowMetered = allowMetered,
                        allowRoaming = allowRoaming,
                        resumable = !source.transcoded,
                    ),
                )
                // Resume external streams: restart any still-in-progress subtitle transfers.
                val resolvedSource = downloadSources.itemSource(existingSource)
                resumeExternalMediaStreams(item, resolvedSource, source, allowMetered, allowRoaming)
                ensureTrickplayData(
                    item.id,
                    existingSource.id,
                    item = item,
                    useCallerTrickplay = false,
                )
                DownloadStart.Started(existingDownloadId, source.transcoded)
            } catch (e: Exception) {
                // On ANY exception in the RESUME branch: do NOT delete the item.
                // Keep the partial so the next attempt can resume from where it left off.
                Timber.e(e, "Failed to resume download for ${item.name}")
                DownloadStart.Failed(DownloadFailure.StartError(e))
            }
        }

        // ---- FRESH BRANCH --------------------------------------------------------
        // Track the minted id so we can cancel the engine task if anything after start() throws
        // (e.g. DB insert fails). Without this the engine task would keep running with no
        // DB row, writing to disk and consuming bandwidth indefinitely.
        val sources =
            try {
                media.getMediaSources(item.id, true, transcodeDolbyVision, maxBitrate)
            } catch (e: Exception) {
                Timber.e(e, "Failed to resolve media sources for ${item.name}")
                return@coroutineScope DownloadStart.Failed(DownloadFailure.StartError(e))
            }
        // CE (#1294): the version asked for, or the rule's pick when none was named.
        // An episode that names none repeats the series' nearest earlier download (decision 4).
        val like =
            if (sourceId == null) downloadSources.earlierVersionFor(item, serverId, maxBitrate)
            else null
        val source =
            downloadSource(sources, capped = maxBitrate != null, named = sourceId, like = like)
                ?: return@coroutineScope DownloadStart.Failed(
                    if (sourceId != null) DownloadFailure.VersionGone
                    else DownloadFailure.NoSources,
                )
        var mintedDownloadId: Long? = null
        try {
            val segments = media.getServerSegments(item.id)
            // CE (#718): what the rows below need from the server, asked before another server's
            // copy gives way, so a server that stops answering here leaves that copy alone.
            val showAndSeason =
                (item as? Episode)?.let {
                    catalog.getShow(it.seriesId) to catalog.getSeason(it.seasonId)
                }
            val dirs = context.getExternalFilesDirs(null)
            val storageLocation =
                run {
                    // Try requested index first; silently fall back to index 0 if unavailable.
                    val requested = dirs.getOrNull(storageIndex)
                    if (
                        requested != null &&
                            Environment.getExternalStorageState(requested) ==
                                Environment.MEDIA_MOUNTED
                    ) {
                        requested
                    } else {
                        dirs.getOrNull(0)?.takeIf {
                            Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED
                        }
                    }
                } ?: return@coroutineScope DownloadStart.Failed(DownloadFailure.StorageUnavailable)
            val extension = guessExtension(source.path)
            val relativePath = buildDownloadPath(item, source.id, extension)
            val destFile =
                File(storageLocation, DownloadFiles.partialPath("downloads/$relativePath"))
            // source.size is always the original file size, even when a quality cap
            // makes the server transcode to a smaller file — estimate the capped
            // download's size from the bitrate cap instead of flagging false positives.
            // #1294: from the version's own runtime, as the dialog did (another cut differs).
            val expectedSize =
                if (source.transcoded && maxBitrate != null) {
                    estimateCappedDownloadSize(source.runtimeTicks ?: item.runtimeTicks, maxBitrate)
                } else {
                    source.size
                }
            val stats = StatFs(storageLocation.path)
            if (stats.availableBytes < expectedSize) {
                return@coroutineScope DownloadStart.Failed(
                    DownloadFailure.NotEnoughStorage(expectedSize, stats.availableBytes),
                )
            }

            // Check the destination before discarding another server's copy. In particular,
            // a link or a non-directory parent must never authorize destructive replacement.
            if (!prepareFreshDestination(storageLocation, destFile)) {
                return@coroutineScope DownloadStart.Failed(DownloadFailure.StorageUnavailable)
            }

            // CE (#718): another server's copy of the item gives way now (it may have the
            // same path). Cleanup may prune a parent directory, so check again before writing.
            releaseOtherServersCopy(item, serverId)
            if (!prepareFreshDestination(storageLocation, destFile)) {
                return@coroutineScope DownloadStart.Failed(DownloadFailure.StorageUnavailable)
            }
            // A leftover partial must be removed successfully; otherwise a fresh transfer
            // could append to stale bytes. Never delete or open a linked/special leaf.
            if (!Files.notExists(destFile.toPath(), NOFOLLOW_LINKS) && !destFile.delete()) {
                return@coroutineScope DownloadStart.Failed(DownloadFailure.StorageUnavailable)
            }

            // Mint a new id and start the engine transfer.
            val downloadId = idCounter.incrementAndGet().also { mintedDownloadId = it }
            engine.start(
                MediaDownloadEngine.Request(
                    id = downloadId,
                    url = source.path,
                    destFile = destFile,
                    allowMetered = allowMetered,
                    allowRoaming = allowRoaming,
                    resumable = !source.transcoded,
                ),
            )

            when (item) {
                is Movie -> {
                    itemRows.insertMovie(item, serverId)
                }
                is Episode -> {
                    val (show, season) = showAndSeason!!
                    itemRows.insertEpisode(item, show, season, serverId)

                    startImagesDownloader(show)
                    startImagesDownloader(season)
                }
            }

            // Before the source row: once that exists, a restart resumes the download and never
            // gets here again (#693).
            segmentsAndTrickplay.replaceSegments(item.id, segments)

            downloadSources.insertSource(
                itemId = item.id,
                source = source,
                path = destFile.absolutePath,
                downloadId = downloadId,
                downloadMaxBitrate = maxBitrate,
                smartQueued = smartQueued,
                // Only a comparison that found this version is handed down: one that matched
                // nothing would be handed down for ever, and the series would never settle.
                like = like?.takeIf { versionLike(sources, it)?.id == source.id },
            )
            // Progress from an earlier download of this item that has not reached the server yet
            // is newer than what the server sent with the item: keep it.
            val userId = account.getUserId()
            downloadUserData.storeUserDataOfDownload(userId, item)

            val resolvedStorageIndex = dirs.indexOf(storageLocation)
            downloadExternalMediaStreams(
                item,
                source,
                resolvedStorageIndex,
                allowMetered,
                allowRoaming,
            )

            ensureTrickplayData(item.id, source.id, item)

            startImagesDownloader(item)
            return@coroutineScope DownloadStart.Started(downloadId, source.transcoded)
        } catch (e: Exception) {
            // Cancel the engine task first — deleteItem() only removes rows/files via the
            // source DB row, which may not have been inserted yet.
            mintedDownloadId?.let {
                try {
                    engine.cancel(it)
                } catch (cancelError: Exception) {
                    Timber.e(cancelError, "Failed to cancel leaked engine task $it")
                }
            }
            try {
                // CE (#718): a download that failed before another server's copy gave way has
                // nothing of its own in Room; deleting by the item's id would take that copy.
                if (!isStoredForAnotherServer(item, serverId)) {
                    deleteItem(item, media.getMediaSources(item.id).first { it.id == source.id })
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to clean up failed download")
            }
            Timber.e(e)
            return@coroutineScope DownloadStart.Failed(DownloadFailure.StartError(e))
        }
    }

    override suspend fun cancelDownload(item: Item, downloadId: Long) {
        val source = downloadSources.sourceByDownloadId(downloadId)
        if (source == null) {
            // A resume started while the queue entry was being removed (#426)
            // must not keep writing, even when its row is already gone.
            engine.cancel(downloadId)
            return
        }
        // A stale or mismatched caller must not interrupt another item's transfer.
        if (source.itemId != item.id) return
        val current = downloadSources.sources(item.id)
        val target = current.singleOrNull { it.downloadId == downloadId } ?: return
        if (target.id != source.id || target.path != source.path) return
        val siblings = current.filter { it.id != target.id }
        if (siblings.isNotEmpty()) {
            removeSourcePreservingSiblings(target, siblings, deleteFiles = true)
        } else {
            engine.cancel(downloadId)
            deleteItem(item, downloadSources.itemSource(target))
        }
    }

    /**
     * The item's download in progress, when it is [serverId]'s (#718): another server's partial
     * file is not resumed or completed with this server's URLs. The one of download [id] if any, as
     * a restore can bring back two partials of one item (#1109), else the first. Two rows that
     * share one file (the path has no source id) are one download: both resume the first.
     */
    private suspend fun partialSourceOfServer(item: Item, serverId: ServerId?, id: Long? = null) =
        serverId
            ?.let { downloadSources.sourcesOfServer(item.id, it) }
            .orEmpty()
            .filter { source -> DownloadFiles.isPartial(source.path) && source.downloadId != null }
            .let { all ->
                all.firstOrNull { own ->
                    own.downloadId == id && all.none { it.path == own.path && it !== own }
                } ?: all.firstOrNull()
            }

    override suspend fun deleteItem(item: Item, source: ItemSource) {
        deleteItemRows(item, source)
        dataChanges.onChanged()
    }

    /**
     * CE (#718): Room keeps one copy per item id, and another server can have the same ids (a
     * server reinstalled over the same media paths and added again). When [item] is stored for
     * another server, that copy goes, files included, so this server's download replaces it and
     * nothing is left behind under the other server's name: the item belongs to the server that
     * downloaded it last, and the other server shows it as not downloaded. Its progress still to be
     * sent stays, and the sync sends it to that server.
     */
    internal suspend fun releaseOtherServersCopy(item: Item, serverId: ServerId?) {
        if (!isStoredForAnotherServer(item, serverId)) return
        Timber.i("Replacing the copy of ${item.id.asString()} stored for another server")
        val sources = downloadSources.sources(item.id)
        for (source in sources) {
            source.downloadId?.let { engine.cancel(it) }
            deleteItemRows(item, downloadSources.itemSource(source))
        }
        if (sources.isEmpty()) deleteItemRows(item, source = null)
        dataChanges.onChanged()
    }

    /** CE (#718): whether Room holds [item] for a server other than [serverId]. */
    private suspend fun isStoredForAnotherServer(item: Item, serverId: ServerId?): Boolean {
        if (serverId == null) return false
        // A row from before rows carried a server ("") belongs to no server: another one.
        val storedFor =
            when (item) {
                is Movie ->
                    downloadList.storedServerOfMovie(item.id)?.let {
                        it.serverId?.asString().orEmpty()
                    }
                is Episode ->
                    downloadList.storedServerOfEpisode(item.id)?.let {
                        it.serverId?.asString().orEmpty()
                    }
                else -> null
            }
        return storedFor != null && storedFor != serverId.asString()
    }

    private suspend fun deleteItemRows(item: Item, source: ItemSource?) {
        when (item) {
            is Movie -> {
                itemRows.deleteMovie(item.id)
            }
            is Episode -> {
                itemRows.deleteEpisode(item.id)
                val remainingEpisodes = itemRows.episodeIdsOfSeason(item.seasonId)
                if (remainingEpisodes.isEmpty()) {
                    itemRows.deleteSeasonAndUserData(item.seasonId)
                    deleteOwnedArtwork(item.seasonId)
                    val remainingSeasons = itemRows.seasonIdsOfShow(item.seriesId)
                    if (remainingSeasons.isEmpty()) {
                        itemRows.deleteShowAndUserData(item.seriesId)
                        deleteOwnedArtwork(item.seriesId)
                    }
                }
            }
        }

        if (source != null) {
            downloadSources.deleteSource(source.id)
            deleteOwnedDownload(File(source.path), prune = true)

            val mediaStreams = downloadStreams.mediaStreamsOfSource(source.id)
            for (mediaStream in mediaStreams) {
                // Cancel any still-running engine task for this external stream before
                // removing the DB row, otherwise we leak in-flight downloads.
                mediaStream.downloadId?.let { engine.cancel(it) }
                deleteOwnedDownload(File(mediaStream.path))
            }
            downloadStreams.deleteMediaStreamsOfSource(source.id)
        }

        // Progress watched offline that has not reached the server yet outlives the download:
        // the sync sends it and then removes the row (#281).
        downloadUserData.deleteSyncedUserData(item.id)
        segmentsAndTrickplay.deleteSegments(item.id)

        deleteOwnedArtwork(item.id)
    }

    /** Check the actual mounted app-owned root and every component below it.
     * Do not follow static links or normalize away traversal in a database-supplied path.
     * This is not a race-proof openat-style guarantee against concurrent replacement.
     */
    private fun ownedDownloadRoot(file: File): File? {
        val path = file.toPath()
        if (!path.isAbsolute || path != path.normalize()) return null
        for (external in context.getExternalFilesDirs(null).filterNotNull()) {
            if (Environment.getExternalStorageState(external) != Environment.MEDIA_MOUNTED) continue
            val root = File(external, "downloads").absoluteFile
            val base = root.toPath()
            if (path == base || !path.startsWith(base)) continue
            if (!Files.isDirectory(base, NOFOLLOW_LINKS)) continue
            var component = base
            val parts = base.relativize(path)
            for (index in 0 until parts.nameCount - 1) {
                component = component.resolve(parts.getName(index))
                if (!Files.isDirectory(component, NOFOLLOW_LINKS)) return null
            }
            return root
        }
        return null
    }

    /** Admit only a missing or regular leaf below the mounted download root.
     * The parents must already exist; the engine does not create them on resume.
     * An unreadable/unknown leaf, link (including dangling links) or special file is refused.
     * This is a static path check, not an atomic open against concurrent replacement.
     */
    private fun isSafeResumeDestination(file: File): Boolean = try {
        ownedDownloadRoot(file) != null &&
            (Files.notExists(file.toPath(), NOFOLLOW_LINKS) ||
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** Prepare only directories beneath the selected mounted app-owned download root.
     * Never use mkdirs through an unchecked ancestor. Existing leaves must be regular.
     * Creating empty owned parents before replacement is intentional; the orphan sweep
     * can prune them. Like the resume/deletion boundary, this is a static path check.
     */
    private fun prepareFreshDestination(external: File, file: File): Boolean {
        return try {
            if (Environment.getExternalStorageState(external) != Environment.MEDIA_MOUNTED) return false
            val base = File(external, "downloads").absoluteFile.toPath()
            val path = file.toPath()
            if (!path.isAbsolute || path != path.normalize() || path == base || !path.startsWith(base)) return false
            var dir = base.toFile()
            if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) dir.mkdir()
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return false
            val parts = base.relativize(path)
            for (index in 0 until parts.nameCount - 1) {
                dir = File(dir, parts.getName(index).toString())
                if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) dir.mkdir()
                if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return false
            }
            Files.notExists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS)
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun deleteOwnedDownload(file: File, prune: Boolean = false) {
        try {
            val root = ownedDownloadRoot(file) ?: return
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return
            if (file.delete() && prune) pruneEmptyParents(file, root)
        } catch (_: IllegalArgumentException) {
            // Invalid persisted path; never pass it on to a deletion operation.
        } catch (_: SecurityException) {
            // The current process cannot access this path.
        }
    }

    private fun deleteOwnedArtwork(id: ItemId) {
        val name = id.asString()
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name) return
        for (kind in listOf("trickplay", "images")) {
            val base = File(context.filesDir, kind)
            if (!Files.isDirectory(base.toPath(), NOFOLLOW_LINKS)) continue
            val dir = File(base, name)
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) continue
            val entries = orphanArtworkEntries(dir) ?: continue
            entries.asReversed().all { !Files.isSymbolicLink(it.toPath()) && it.delete() }
        }
    }

    /** Stop at the exact mounted download root, not merely a directory named downloads. */
    private fun pruneEmptyParents(file: File, root: File) {
        var dir = file.parentFile ?: return
        while (dir != root && dir.toPath().startsWith(root.toPath()) &&
            Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) && dir.listFiles()?.isEmpty() == true
        ) {
            if (!dir.delete()) break
            dir = dir.parentFile ?: return
        }
    }

    override suspend fun getProgress(downloadId: Long?): Downloader.Progress =
        downloadId?.let(engine::snapshot)?.toProgress() ?: NO_TASK

    override suspend fun getProgress(downloadIds: List<Long>): Map<Long, Downloader.Progress> {
        if (downloadIds.isEmpty()) return emptyMap()
        val snapshots = engine.snapshots(downloadIds)
        val result = mutableMapOf<Long, Downloader.Progress>()
        for (id in downloadIds) {
            result[id] = snapshots[id]?.toProgress() ?: NO_TASK
        }
        return result
    }

    private suspend fun downloadExternalMediaStreams(
        item: Item,
        source: ItemSource,
        storageIndex: Int = 0,
        allowMetered: Boolean = false,
        allowRoaming: Boolean = false,
    ) {
        val dirs = context.getExternalFilesDirs(null)
        val storageLocation =
            dirs.getOrNull(storageIndex)?.takeIf {
                Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED
            }
                ?: dirs.getOrNull(0)?.takeIf {
                    Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED
                }
                ?: return
        val downloadsDir = File(storageLocation, "downloads")

        // Fresh pass only: this is reached when no in-progress source row exists for the
        // item, so no external-stream rows exist yet. Resume of in-progress streams is
        // handled separately by resumeExternalMediaStreams().
        //
        // isExternal alone misses the common case: an *embedded* subtitle track that the
        // server negotiated as an external delivery for THIS request (path already points
        // at a working deliveryUrl). That negotiation always happens when the video is
        // transcoded — the produced progressive stream carries no muxed subtitle tracks —
        // so embedded subtitles must be fetched as sidecars whenever source.transcoded.
        for (mediaStream in source.sidecarStreams()) {
            val id = MediaStreamId.random()
            try {
                val mediaStreamPath = mediaStream.path ?: continue
                val streamPath =
                    File(
                            downloadsDir,
                            DownloadFiles.partialPath(
                                sidecarFileName(item.name, source.id, id, mediaStreamPath),
                            ),
                        )
                        .absolutePath
                val destination = File(streamPath)
                if (!prepareFreshDestination(storageLocation, destination) ||
                    !Files.notExists(destination.toPath(), NOFOLLOW_LINKS)) continue
                downloadStreams.insertMediaStream(id, source.id, mediaStream, streamPath)
                val downloadId = idCounter.incrementAndGet()
                engine.start(
                    MediaDownloadEngine.Request(
                        id = downloadId,
                        url = mediaStreamPath,
                        destFile = destination,
                        allowMetered = allowMetered,
                        allowRoaming = allowRoaming,
                    ),
                )
                downloadStreams.setMediaStreamDownloadId(id, downloadId)
            } catch (e: Exception) {
                // One bad external stream (malformed URL, engine rejects request)
                // shouldn't kill the whole download. Drop the orphan DB row and
                // keep going with the remaining streams.
                Timber.e(e, "Failed to start external stream ${mediaStream.title} for ${item.name}")
                try {
                    downloadStreams.deleteMediaStream(id)
                } catch (_: Exception) {
                    // swallow — nothing more we can do
                }
            }
        }
    }

    /**
     * Resumes external subtitle/media-stream downloads when an item is being resumed after process
     * death. The DB rows already exist (created on the original fresh pass), so this does NOT
     * create rows — it only (re)starts the engine for rows still in progress (`.download`),
     * recovering the remote URL by matching the row back to the server's external stream list.
     * Finalized rows (no `.download` suffix) are left untouched.
     *
     * No stable id links a stored row to a server stream, so we match on type/language/codec/title
     * — unique enough for real content. Subtitle files are tiny; a row whose server match cannot be
     * found is simply dropped (its partial discarded).
     */
    private suspend fun resumeExternalMediaStreams(
        item: Item,
        dbSource: ItemSource,
        serverSource: ItemSource,
        allowMetered: Boolean,
        allowRoaming: Boolean,
    ) {
        val rows =
            try {
                downloadStreams.mediaStreamsOfSource(dbSource.id)
            } catch (e: Exception) {
                Timber.w(e, "Failed to load media streams for resume of ${item.name}")
                return
            }
        restartExternalMediaStreamRows(
            // Process just died — every engine task is gone, so every still-incomplete
            // row needs restarting, regardless of what state it was last left in.
            rows = rows.filter { DownloadFiles.isPartial(it.path) },
            serverSource = serverSource,
            allowMetered = allowMetered,
            allowRoaming = allowRoaming,
        )
    }

    /**
     * Restarts any still-incomplete external subtitle/media-stream downloads for [item]'s
     * in-progress source whose engine task has failed or gone missing. Unlike
     * [resumeExternalMediaStreams] (unconditional — used right after process death when no engine
     * task exists at all), this runs while the app is alive and must not touch rows that are still
     * legitimately downloading/paused, or it would restart an in-flight transfer from zero for
     * nothing.
     *
     * A named [downloadId] must still own the partial; never fall back to another transfer.
     */
    override suspend fun retryFailedMediaStreams(item: Item, downloadId: Long?) {
        val dbSourceDto =
            try {
                partialSourceOfServer(item, currentServerId.get(), downloadId).takeIf { downloadId == null || it?.downloadId == downloadId }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.w(e, "Failed to load source for media-stream retry check on ${item.name}")
                return
            } ?: return
        val rows =
            try {
                    downloadStreams.mediaStreamsOfSource(dbSourceDto.id)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.w(e, "Failed to load media streams for retry check on ${item.name}")
                    return
                }
                .filter { DownloadFiles.isPartial(it.path) }
        if (rows.isEmpty()) return
        val failedRows =
            engine.snapshots(rows.mapNotNull { it.downloadId }).let { snapshots ->
                rows.filter { row ->
                    val downloadId = row.downloadId ?: return@filter false
                    // Missing from the map means the engine has no record of this id
                    // (task died some other way) — treat the same as an explicit FAILED.
                    snapshots[downloadId]?.status?.let { it == EngineStatus.FAILED } ?: true
                }
            }
        if (failedRows.isEmpty()) return
        val serverSource =
            try {
                media
                    .getMediaSources(item.id, true, settings.downloadTranscodeDolbyVision)
                    .firstOrNull { it.id == dbSourceDto.id }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.w(e, "Failed to re-resolve source for media-stream retry on ${item.name}")
                return
            } ?: return
        restartExternalMediaStreamRows(
            rows = failedRows,
            serverSource = serverSource,
            allowMetered = settings.downloadOverMobileData,
            allowRoaming = settings.downloadWhenRoaming,
        )
    }

    /**
     * Shared restart logic for both [resumeExternalMediaStreams] (unconditional, process death) and
     * [retryFailedMediaStreams] (only actually-failed rows, live retry). No stable id links a
     * stored row to a server stream, so we match on type/language/codec/title — unique enough for
     * real content. Subtitle files are tiny; a row whose server match cannot be found is simply
     * dropped (its partial discarded).
     */
    private suspend fun restartExternalMediaStreamRows(
        rows: List<StoredMediaStream>,
        serverSource: ItemSource,
        allowMetered: Boolean,
        allowRoaming: Boolean,
    ) {
        val serverExternal = serverSource.sidecarStreams()
        for (row in rows) {
            val downloadId = row.downloadId ?: continue
            val destination = File(row.path)
            // Leave an inadmissible restored subtitle row alone, without network writes
            // or destructive cleanup; other valid sidecars can still resume.
            if (!isSafeResumeDestination(destination)) continue
            val url = serverExternal.sidecarFor(row.type, row.language, row.codec, row.title)?.path
            if (url == null) {
                Timber.w(
                    "No server match for in-progress subtitle '${row.title}'; dropping stale row",
                )
                engine.cancel(downloadId)
                deleteOwnedDownload(File(row.path))
                try {
                    downloadStreams.deleteMediaStream(row.id)
                } catch (_: Exception) {}
                continue
            }
            engine.start(
                MediaDownloadEngine.Request(
                    id = downloadId,
                    url = url,
                    destFile = destination,
                    allowMetered = allowMetered,
                    allowRoaming = allowRoaming,
                ),
            )
        }
    }

    /**
     * CE (#1015): ensures [sourceId] has its trickplay layout and sheets stored. Called on fresh
     * starts, on resume after process death, and when finalizing, so a download interrupted before
     * trickplay finished (or started from an item without trickplay metadata) still gets its
     * scrubbing preview. Never fails the video transfer or finalization if the server cannot be
     * reached.
     */
    private suspend fun ensureTrickplayData(
        itemId: ItemId,
        sourceId: MediaSourceId,
        item: Item? = null,
        useCallerTrickplay: Boolean = item != null,
    ) {
        try {
            val stored = segmentsAndTrickplay.trickplayInfo(sourceId)
            if (stored != null && trickplaySheetCount(stored) > 0) {
                if (!hasAllTrickplaySheets(itemId, sourceId, stored)) {
                    downloadTrickplayData(itemId, sourceId, stored)
                }
                return
            }
            val trickplayInfo =
                resolveTrickplayInfo(itemId, sourceId, item, useCallerTrickplay) ?: return
            downloadTrickplayData(itemId, sourceId, trickplayInfo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to ensure trickplay data for ${itemId.asString()}")
        }
    }

    private fun hasAllTrickplaySheets(
        itemId: ItemId,
        sourceId: MediaSourceId,
        trickplayInfo: ItemTrickplayInfo,
    ): Boolean {
        val baseDir = trickplayDir(itemId, sourceId) ?: return false
        for (index in 0 until trickplaySheetCount(trickplayInfo)) {
            val sheetFile = File(baseDir, "$index")
            if (!Files.isRegularFile(sheetFile.toPath(), NOFOLLOW_LINKS) || sheetFile.length() <= 0L) return false
        }
        return true
    }

    /** The IDs are opaque path segments, not paths. Check each directory before descending. */
    private fun trickplayDir(itemId: ItemId, sourceId: MediaSourceId, create: Boolean = false): File? {
        val segments = listOf("trickplay", itemId.asString(), sourceId.asString())
        if (segments.any { it.isEmpty() || it == "." || it == ".." || '/' in it || '\\' in it || '\u0000' in it }) return null
        var dir = context.filesDir
        for (segment in segments) {
            dir = File(dir, segment)
            val path = dir.toPath()
            if (create && !Files.exists(path, NOFOLLOW_LINKS)) dir.mkdir()
            if (!Files.isDirectory(path, NOFOLLOW_LINKS)) return null
        }
        return dir
    }

    private suspend fun resolveTrickplayInfo(
        itemId: ItemId,
        sourceId: MediaSourceId,
        item: Item?,
        useCallerTrickplay: Boolean,
    ): ItemTrickplayInfo? {
        if (useCallerTrickplay) {
            val callerTrickplay = (item as? Playable)?.trickplayInfo
            if (callerTrickplay != null) {
                return callerTrickplay[sourceId]
            }
        }
        val serverItem =
            when (item) {
                is Movie -> catalog.getMovie(itemId)
                is Episode -> catalog.getEpisode(itemId)
                else -> catalog.getItem(itemId)
            }
        return (serverItem as? Playable)?.trickplayInfo?.get(sourceId)
    }

    /**
     * Downloads the trickplay sheets of [sourceId]. CE (#849): each sheet is stored under its own
     * index, the name the player asks for. A sheet the server did not give is left out, so the
     * sheets after it keep their index; the player gets no preview for that one sheet offline.
     *
     * CE (#860): the sheets are asked for [sourceId], the version downloaded, whose layout
     * [trickplayInfo] is. CE (#1015): each sheet is written to disk before the layout row is
     * inserted, so a restart mid-trickplay keeps finished sheets and resumes the rest.
     */
    internal suspend fun downloadTrickplayData(
        itemId: ItemId,
        sourceId: MediaSourceId,
        trickplayInfo: ItemTrickplayInfo,
    ) {
        val sheetCount = trickplaySheetCount(trickplayInfo).takeIf { it > 0 } ?: return
        val baseDir = trickplayDir(itemId, sourceId, create = true) ?: return
        for (index in 0 until sheetCount) {
            val sheetFile = File(baseDir, "$index")
            val path = sheetFile.toPath()
            // A link, directory or other special file is not a cached sheet or a write target.
            if (Files.exists(path, NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || sheetFile.length() > 0) continue
            }
            val bytes =
                media.getTrickplayData(itemId, trickplayInfo.width, index, sourceId) ?: continue
            writeTrickplaySheet(baseDir, sheetFile, bytes)
        }
        segmentsAndTrickplay.insertTrickplayInfo(sourceId, trickplayInfo)
    }

    private fun writeTrickplaySheet(baseDir: File, sheetFile: File, bytes: ByteArray) {
        val tempFile = File.createTempFile("sheet-${sheetFile.name}.", ".tmp", baseDir)
        try {
            tempFile.writeBytes(bytes)
            // Never fall back to opening a destination that could be a link.
            // Keep the previous file intact if a same-directory replacement fails.
            if (Files.exists(sheetFile.toPath(), NOFOLLOW_LINKS) &&
                !Files.isRegularFile(sheetFile.toPath(), NOFOLLOW_LINKS)) return
            if (!tempFile.renameTo(sheetFile)) throw IOException("Failed to replace trickplay sheet")
        } finally {
            tempFile.delete()
        }
    }

    override suspend fun savePendingDownload(pending: Downloader.PendingDownload) =
        withContext(Dispatchers.IO) {
            val kind =
                when (pending.item) {
                    is Movie -> "MOVIE"
                    is Episode -> "EPISODE"
                    else -> return@withContext
                }
            queuedDownloads.insertPendingDownload(
                StoredPendingDownload(
                    itemId = pending.item.id,
                    itemKind = kind,
                    addedAt = pending.addedAt,
                    savedAt = System.currentTimeMillis(),
                    maxBitrate = pending.maxBitrate,
                    smartQueued = pending.smartQueued,
                    sourceId = pending.sourceId,
                ),
            )
        }

    override suspend fun removePendingDownload(itemId: ItemId) =
        withContext(Dispatchers.IO) { queuedDownloads.deletePendingDownload(itemId) }

    override suspend fun getPendingDownloads(): List<Downloader.PendingDownload> =
        withContext(Dispatchers.IO) {
            val pending = queuedDownloads.pendingDownloads()
            val result = mutableListOf<Downloader.PendingDownload>()
            val cutoff = System.currentTimeMillis() - PENDING_DOWNLOAD_MAX_AGE_MS
            for (row in pending) {
                if (row.itemKind != "MOVIE" && row.itemKind != "EPISODE") {
                    queuedDownloads.deletePendingDownload(row.itemId)
                    continue
                }
                val resolved: Item? =
                    try {
                        when (row.itemKind) {
                            "MOVIE" -> catalog.getMovie(row.itemId)
                            else -> catalog.getEpisode(row.itemId)
                        }
                    } catch (e: Exception) {
                        // A recent row survives a failed lookup so the next launch can retry it.
                        Timber.w(
                            e,
                            "Failed to resolve pending download ${row.itemId.asString()}; keeping for retry",
                        )
                        null
                    }
                when {
                    resolved != null ->
                        result.add(
                            Downloader.PendingDownload(
                                resolved,
                                row.addedAt,
                                row.maxBitrate,
                                row.smartQueued,
                                row.sourceId,
                            ),
                        )
                    row.savedAt < cutoff -> {
                        Timber.i(
                            "Dropping unresolvable pending download ${row.itemId.asString()} (saved over 30 days ago)",
                        )
                        queuedDownloads.deletePendingDownload(row.itemId)
                    }
                // else: keep the row; it will be retried on the next restoreAll().
                }
            }
            result
        }

    override suspend fun getActiveDownloads(): List<Downloader.ActiveDownload> =
        withContext(Dispatchers.IO) {
            val userId = account.getUserId()
            val sources = downloadSources.activeDownloadSources()
            val result = mutableListOf<Downloader.ActiveDownload>()
            for (source in sources) {
                val downloadId = source.downloadId ?: continue
                if (renamedBeforeStop(source, downloadId)) {
                    // CE (#848): the app stopped between the rename of the finished file and the
                    // Room write. The file is complete: finish the finalize instead of resuming,
                    // which would download it all again. Should the finalize fail, the row is kept
                    // for the next start and never resumed: the `.download` file is gone.
                    try {
                        finalizeSource(source)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e(e, "Failed to finalize the download at ${source.path}")
                    }
                    continue
                }
                val item: Item? =
                    try {
                        downloadList.movie(source.itemId, userId)
                    } catch (_: Exception) {
                        try {
                            downloadList.episode(source.itemId, userId)
                        } catch (_: Exception) {
                            null
                        }
                    }
                if (item != null) {
                    result.add(
                        Downloader.ActiveDownload(
                            item,
                            downloadId,
                            source.downloadMaxBitrate,
                            source.smartQueued,
                        ),
                    )
                }
            }
            result
        }

    /**
     * A `.download` row whose file has its final name already: only the rename of a finished
     * transfer makes that file. A task the engine knows is still this session's, and left alone.
     */
    private fun renamedBeforeStop(source: StoredSource, downloadId: Long): Boolean {
        if (engine.snapshot(downloadId) != null) return false
        val partial = File(source.path)
        val finalFile = File(DownloadFiles.finalPath(source.path))
        return isSafeResumeDestination(partial) &&
            recoveredCompletedDownload(partial, finalFile)
    }

    /**
     * The port's view of an engine snapshot; the engine speaks [EngineStatus] since #970's step 7.
     */
    private fun MediaDownloadEngine.Snapshot.toProgress(): Downloader.Progress {
        val progress =
            transferPercent(
                succeeded = status == EngineStatus.SUCCEEDED,
                running = status == EngineStatus.RUNNING,
                bytesDownloaded = bytesDownloaded,
                totalBytes = totalBytes,
            )
        return Downloader.Progress(status, progress, bytesDownloaded, totalBytes, httpStatus)
    }

    override suspend fun sweepOrphans() =
        withContext(Dispatchers.IO) {
            val userId = account.getUserId()

             // Live engine tasks: ids (to decide whether an active source is dead) and
            // destination paths (so we never delete a file the engine is still writing).
            // At startup these are empty — but partial files are protected by knownPaths
            // from the DB rows, so that is fine.
            val liveTaskIds = engine.liveTaskIds()
            val liveTaskPaths = engine.liveTaskPaths()

            // Download roots that are actually reachable right now. A source whose path
            // is NOT under one of these is on an ejected/unmounted volume — we cannot
            // tell whether its file exists, so we must not judge it.
            val mountedRoots =
                context
                    .getExternalFilesDirs(null)
                    .filterNotNull()
                    .filter { Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED }
                    .map { File(it, "downloads").absolutePath }

            val knownPaths = mutableSetOf<String>()
            suspend fun remember(source: StoredSource) {
                knownPaths.add(source.path)
                for (stream in downloadStreams.mediaStreamsOfSource(source.id)) {
                    knownPaths.add(stream.path)
                }
            }

            // Read the complete inventory before any repair or destructive cleanup.
            // If a later source/sidecar/item-id query fails, no earlier missing
            // source has yet been removed. Keep these paths for this entire pass.
            val completedSources = downloadSources.completedDownloadSources()
            val activeSources = downloadSources.activeDownloadSources()
            for (source in completedSources) remember(source)
            for (source in activeSources) remember(source)
            val knownItemIds = downloadList.allItemIds().toSet()

            // Either subtitle name is protected by knownPaths/knownFinalPaths.
            try {
                finalizeFinishedMediaStreams()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Failed to finalize the subtitles of finished downloads")
            }

            for (source in completedSources) {
                if (!isGoneFinishedSource(source.path, File(source.path).exists(), mountedRoots)) {
                    continue
                }
                Timber.i("Sweeping completed source with missing file: ${source.path}")
                cleanupOrphanSource(source, userId)
            }

            for (source in activeSources) {
                val sweep =
                    sweepActiveSource(
                        path = source.path,
                        mountedRoots = mountedRoots,
                        renamedBeforeStop =
                            source.downloadId?.let { renamedBeforeStop(source, it) } == true,
                        engineAlive = source.downloadId != null && source.downloadId in liveTaskIds,
                        fileExists = File(source.path).exists(),
                    )
                when (sweep) {
                    ActiveSourceSweep.FINISH_FINALIZE ->
                        try {
                            finalizeSource(source)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.w(e, "Failed to finalize the download at ${source.path}")
                        }
                    ActiveSourceSweep.REMOVE -> {
                        Timber.i("Sweeping dead active source: ${source.path}")
                        cleanupOrphanSource(source, userId)
                    }
                    ActiveSourceSweep.SKIP,
                    ActiveSourceSweep.KEEP -> Unit
                }
            }

            // Use the initial inventory conservatively: deleted rows/artwork can
            // remain protected until the next pass, never prematurely exposed.
            val knownFinalPaths = knownPaths.map { DownloadFiles.finalPath(it) }.toSet()
            val now = System.currentTimeMillis()
            var deletedFiles = 0
            var deletedBytes = 0L

            // Untracked files anywhere under a mounted downloads root: partials, and finished files
            // whose rows are gone (a database reset, #379).
            for (root in mountedRoots) {
                val downloadsDir = File(root)
                if (!Files.isDirectory(downloadsDir.toPath(), NOFOLLOW_LINKS)) continue
                val orphans =
                    downloadsDir
                        .walkTopDown()
                        .onEnter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
                        .filter { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
                        .filter {
                            shouldDeleteOrphanFile(
                                path = it.absolutePath,
                                lastModified = it.lastModified(),
                                now = now,
                                downloadRoots = mountedRoots,
                                knownPaths = knownPaths,
                                knownFinalPaths = knownFinalPaths,
                                livePaths = liveTaskPaths,
                            )
                        }
                        .toList()
                for (file in orphans) {
                    try {
                        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) continue
                        val bytes = file.length()
                        if (file.delete()) {
                            deletedFiles++
                            deletedBytes += bytes
                            Timber.i(
                                "Deleted orphan download file: ${file.relativeTo(downloadsDir)}",
                            )
                        }
                        pruneEmptyParents(file, downloadsDir)
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to delete orphan ${file.relativeTo(downloadsDir)}")
                    }
                }
                // Folders left empty earlier, by a deletion outside the sweep.
                downloadsDir
                    .walkBottomUp()
                    .onEnter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
                    .filter {
                        Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) &&
                            shouldPruneEmptyDir(
                                path = it.absolutePath,
                                isEmpty = it.listFiles()?.isEmpty() == true,
                                lastModified = it.lastModified(),
                                now = now,
                                downloadRoots = mountedRoots,
                            )
                    }
                    .forEach { dir ->
                        if (dir.delete()) {
                            Timber.i(
                                "Deleted empty download folder: ${dir.relativeTo(downloadsDir)}",
                            )
                            pruneEmptyParents(dir, downloadsDir)
                        }
                    }
            }

            // Artwork of downloads whose rows are gone.
            for (kind in listOf("images", "trickplay")) {
                val base = File(context.filesDir, kind)
                if (!Files.isDirectory(base.toPath(), NOFOLLOW_LINKS)) continue
                for (dir in base.listFiles().orEmpty()) {
                    if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) continue
                    // Files.walk does not follow symbolic links by default. If any entry
                    // is a link or cannot be classified, leave this entire artwork tree alone.
                    val entries = orphanArtworkEntries(dir) ?: continue
                    val newest = entries.maxOfOrNull { it.lastModified() } ?: 0L
                    if (!shouldDeleteOrphanArtwork(dir.name, newest, now, knownItemIds)) continue
                    val files = entries.filter { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
                    val bytes = files.sumOf { it.length() }
                    // Reverse depth-first order removes children before parents.
                    // Never recurse through File.deleteRecursively on a discovered path.
                    if (entries.asReversed().all { !Files.isSymbolicLink(it.toPath()) && it.delete() }) {
                        deletedFiles += files.size
                        deletedBytes += bytes
                        Timber.i("Deleted orphan artwork folder: $kind/${dir.name}")
                    }
                }
            }

            Timber.i("Orphan sweep deleted $deletedFiles files, $deletedBytes bytes")
        }

    private fun orphanArtworkEntries(dir: File): List<File>? = try {
        Files.walk(dir.toPath()).use { paths ->
            val entries = paths.iterator().asSequence().map { it.toFile() }.toList()
            entries.takeIf { all ->
                all.all { file ->
                    Files.isDirectory(file.toPath(), NOFOLLOW_LINKS) ||
                        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
                }
            }
        }
    } catch (_: IOException) {
        null
    } catch (_: UncheckedIOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    override suspend fun finalizeDownload(downloadId: Long): Boolean =
        withContext(Dispatchers.IO) {
            val source = downloadSources.sourceByDownloadId(downloadId)
            if (source != null) {
                return@withContext finalizeSource(source)
            }
            val mediaStream = downloadStreams.mediaStreamByDownloadId(downloadId)
            if (mediaStream != null) {
                return@withContext finalizeMediaStream(mediaStream)
            }
            // Neither source nor mediaStream found — the engine entry may have outlived the DB row
            // (deleted item, sweep). Nothing to do.
            false
        }

    /** The steps of the video's finalize are `sourceFinalize` and the two after it, in `domain`. */
    private suspend fun finalizeSource(source: StoredSource): Boolean {
        // Keep already-final row idempotence; only a pending rename/recovery can mutate disk.
        if (DownloadFiles.isPartial(source.path) && !isSafeResumeDestination(File(source.path))) return false
        val finalPath = DownloadFiles.finalPath(source.path)
        when (sourceFinalize(finalizeFacts(source.path, source.downloadId))) {
            SourceFinalize.AlreadyFinal -> return true
            SourceFinalize.NotFinished -> return false
            SourceFinalize.RecordRename -> {
                // The trickplay before the row, so an interruption leaves the source active.
                ensureTrickplayData(source.itemId, source.id)
                downloadSources.setSourceDownloaded(
                    source.id,
                    finalPath,
                    System.currentTimeMillis(),
                )
                finalizeMediaStreamsOf(source)
                return true
            }
            SourceFinalize.Rename -> Unit
        }
        when (afterSourceRename(renameDownloadFile(source.path, finalPath))) {
            AfterSourceRename.KeepForRetry -> {
                Timber.e("Failed to rename download. path=${source.path}")
                return false
            }
            AfterSourceRename.WriteRow -> ensureTrickplayData(source.itemId, source.id)
        }
        val written =
            try {
                downloadSources.setSourceDownloaded(
                    source.id,
                    finalPath,
                    System.currentTimeMillis(),
                )
                true
            } catch (e: Exception) {
                Timber.e(e, "Failed to store the finished download. path=$finalPath")
                false
            }
        when (afterSourceRowWrite(written)) {
            AfterSourceRowWrite.RenameBack -> {
                if (!renameDownloadFile(finalPath, source.path)) {
                    Timber.e("Failed to rename the download back. path=$finalPath")
                }
                return false
            }
            AfterSourceRowWrite.Finished -> {
                source.downloadId?.let { engine.cancel(it) }
                Timber.d("Finalized download at: $finalPath")
                finalizeMediaStreamsOf(source)
                return true
            }
        }
    }

    /** What the disk and the engine say about the file of a row at [path] with [downloadId]. */
    private fun finalizeFacts(path: String, downloadId: Long?): FinalizeFacts {
        val downloadFile = File(path)
        val finalFile = File(DownloadFiles.finalPath(path))
        return FinalizeFacts(
            partial = DownloadFiles.isPartial(path),
            renamedAlready = recoveredCompletedDownload(downloadFile, finalFile),
            transferSucceeded = isDownloadSuccessful(downloadId),
        )
    }

    /**
     * CE (#573): the queue finalizes a download by its video's id only, so its external subtitles,
     * each with a download id of its own, kept their `.download` name. Finalizes the ones that are
     * done, and hands the rest to one background job for [source].
     */
    private suspend fun finalizeMediaStreamsOf(source: StoredSource) {
        val rows =
            try {
                unfinishedMediaStreams(source.id)
            } catch (e: Exception) {
                Timber.w(e, "Failed to read the subtitles of ${source.path}")
                return
            }
        if (rows.isEmpty()) return
        val snapshots = engine.snapshots(rows.mapNotNull { it.downloadId })
        var left = false
        for (row in rows) {
            val status = row.downloadId?.let { snapshots[it]?.status }
            if (status == EngineStatus.SUCCEEDED) {
                // CE (#848): the video is final by now. A subtitle whose rename or row fails is
                // left to the job below and the start-up repair, and does not fail the download.
                val finalized =
                    try {
                        finalizeMediaStream(row)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to finalize the subtitle at ${row.path}")
                        false
                    }
                if (!finalized) left = true
            } else {
                left = true
            }
        }
        if (left) finalizeMediaStreamsLater(source)
    }

    private suspend fun unfinishedMediaStreams(sourceId: MediaSourceId): List<StoredMediaStream> =
        downloadStreams.mediaStreamsOfSource(sourceId).filter { DownloadFiles.isPartial(it.path) }

    /**
     * Waits, at most [mediaStreamFinalizeTimeoutMs], for the subtitles of [source] that were not
     * done with its video, and finalizes each one that finishes. A failed one is started once more,
     * the way [retryFailedMediaStreams] does while the video downloads. The job stops when the rows
     * are gone (the download was deleted). What it leaves behind keeps its `.download` name for
     * [finalizeFinishedMediaStreams] at the next start.
     */
    private fun finalizeMediaStreamsLater(source: StoredSource) {
        mediaStreamFinalizeJobs.compute(source.id) { _, running ->
            running?.takeIf { it.isActive }
                ?: mediaStreamFinalizeScope.launch {
                    try {
                        restartFailedMediaStreams(source)
                        val done =
                            withTimeoutOrNull(mediaStreamFinalizeTimeoutMs) {
                                while (!finalizeFinishedOrIdle(source.id)) {
                                    delay(mediaStreamFinalizePollMs)
                                }
                            }
                        if (done == null) {
                            Timber.w(
                                "Subtitles of ${source.path} not done; left for the next start",
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to finalize the subtitles of ${source.path}")
                    } finally {
                        mediaStreamFinalizeJobs.remove(source.id, coroutineContext[Job])
                    }
                }
        }
    }

    /**
     * Finalizes the subtitles of [sourceId] the engine reports done. True when none is left
     * running: all finalized, the rows gone, or only failed or unknown ones left.
     */
    private suspend fun finalizeFinishedOrIdle(sourceId: MediaSourceId): Boolean {
        val rows = unfinishedMediaStreams(sourceId)
        if (rows.isEmpty()) return true
        val snapshots = engine.snapshots(rows.mapNotNull { it.downloadId })
        var running = false
        for (row in rows) {
            when (row.downloadId?.let { snapshots[it]?.status }) {
                EngineStatus.SUCCEEDED -> finalizeMediaStream(row)
                EngineStatus.PENDING,
                EngineStatus.RUNNING,
                EngineStatus.PAUSED -> running = true
                else -> Unit
            }
        }
        return !running
    }

    /** Starts the failed or lost subtitle transfers of a finished [source] once more. */
    private suspend fun restartFailedMediaStreams(source: StoredSource) {
        val rows = unfinishedMediaStreams(source.id)
        val snapshots = engine.snapshots(rows.mapNotNull { it.downloadId })
        val failed = rows.filter { row ->
            val status = row.downloadId?.let { snapshots[it]?.status }
            status == null || status == EngineStatus.FAILED
        }
        if (failed.isEmpty()) return
        val serverSource =
            try {
                media
                    .getMediaSources(
                        source.itemId,
                        true,
                        settings.downloadTranscodeDolbyVision,
                        source.downloadMaxBitrate,
                    )
                    .firstOrNull { it.id == source.id }
            } catch (e: Exception) {
                Timber.w(e, "Failed to re-resolve ${source.path} to restart its subtitles")
                null
            } ?: return
        restartExternalMediaStreamRows(
            rows = failed,
            serverSource = serverSource,
            allowMetered = settings.downloadOverMobileData,
            allowRoaming = settings.downloadWhenRoaming,
        )
    }

    override suspend fun finalizeFinishedMediaStreams() =
        withContext(Dispatchers.IO) {
            for (source in downloadSources.completedDownloadSources()) {
                if (mediaStreamFinalizeJobs[source.id]?.isActive == true) continue
                for (row in unfinishedMediaStreams(source.id)) {
                    val status = row.downloadId?.let { engine.snapshot(it)?.status }
                    // Running, or failed: the file may be incomplete, so it keeps its name. A task
                    // the engine does not know is from an earlier start: an older build that
                    // never finalized subtitles, or a job that gave up.
                    if (status != null && status != EngineStatus.SUCCEEDED) continue
                    if (finalizeMediaStream(row, taskGone = status == null)) {
                        Timber.i("Finalized the subtitle at ${DownloadFiles.finalPath(row.path)}")
                    }
                }
            }
        }

    /**
     * Renames a finished subtitle from `<path>.download` to `<path>` and updates its row. With
     * [taskGone], the engine no longer knows the transfer (#573): the file is taken as it is, and a
     * failed rename keeps the row, which still points at a readable file.
     */
    private suspend fun finalizeMediaStream(
        mediaStream: StoredMediaStream,
        taskGone: Boolean = false,
    ): Boolean {
        val finalPath = DownloadFiles.finalPath(mediaStream.path)
        val downloadFile = File(mediaStream.path)
        if (DownloadFiles.isPartial(mediaStream.path) && !isSafeResumeDestination(downloadFile)) return false
        val step =
            trackFinalize(
                finalizeFacts(mediaStream.path, mediaStream.downloadId),
                taskGone = taskGone,
                partialHasBytes = Files.isRegularFile(downloadFile.toPath(), NOFOLLOW_LINKS) && downloadFile.length() > 0L,
            )
        when (step) {
            TrackFinalize.AlreadyFinal -> return true
            TrackFinalize.NotFinished -> return false
            TrackFinalize.RecordRename -> {
                downloadStreams.setMediaStreamPath(mediaStream.id, finalPath)
                return true
            }
            TrackFinalize.Rename -> Unit
        }
        when (
            val after = afterTrackRename(renameDownloadFile(mediaStream.path, finalPath), taskGone)
        ) {
            is AfterTrackRename.Failed -> {
                Timber.e("Failed to rename media stream download. path=${mediaStream.path}")
                if (after.dropRow) downloadStreams.deleteMediaStream(mediaStream.id)
                return false
            }
            AfterTrackRename.Finished -> {
                downloadStreams.setMediaStreamPath(mediaStream.id, finalPath)
                mediaStream.downloadId?.let { engine.cancel(it) }
                return true
            }
        }
    }

    private fun isDownloadSuccessful(downloadId: Long?): Boolean {
        if (downloadId == null) return false
        return engine.snapshot(downloadId)?.status == EngineStatus.SUCCEEDED
    }

    private fun renameDownloadFile(fromPath: String, toPath: String): Boolean {
        val from = File(fromPath)
        val to = File(toPath)
        return isSafeResumeDestination(from) && isSafeResumeDestination(to) &&
            moveCompletedDownload(from, to)
    }

    /** Remove a single restored version, not its movie/episode or item-wide metadata. */
    private suspend fun removeSourcePreservingSiblings(
        target: StoredSource,
        siblings: List<StoredSource>,
        deleteFiles: Boolean,
    ) {
        val siblingStreams = siblings.flatMap { downloadStreams.mediaStreamsOfSource(it.id) }
        val siblingTransferIds = (siblings.mapNotNull { it.downloadId } +
            siblingStreams.mapNotNull { it.downloadId }).toSet()
        val targetStreams = downloadStreams.mediaStreamsOfSource(target.id)
        val targetTransferIds = listOfNotNull(target.downloadId) + targetStreams.mapNotNull { it.downloadId }
        for (id in targetTransferIds.distinct()) {
            if (id !in siblingTransferIds) engine.cancel(id)
        }
        // Cancellation reclaims exclusive owned partials immediately; automatic
        // sweeping instead keeps the initial inventory until the next pass.
        val protectedPaths = if (deleteFiles) {
            siblings.map { it.path } + siblingStreams.map { it.path } + engine.liveTaskPaths()
        } else emptyList()
        downloadStreams.deleteMediaStreamsOfSource(target.id)
        downloadSources.deleteSource(target.id)
        if (deleteFiles) {
            fun shared(path: String): Boolean =
                protectedPaths.any { other ->
                    DownloadFiles.finalPath(path).trimEnd('/').equals(
                        DownloadFiles.finalPath(other).trimEnd('/'), ignoreCase = true,
                    )
                }
            for (path in (listOf(target.path) + targetStreams.map { it.path }).distinct()) {
                if (!shared(path)) deleteOwnedDownload(File(path), prune = true)
            }
        }
        dataChanges.onChanged()
    }

    private suspend fun cleanupOrphanSource(source: StoredSource, userId: UserId) {
        // A restored item can have multiple version rows. Missing one version must
        // not delete another version's media, artwork, or item-wide metadata.
        val current = downloadSources.sources(source.itemId)
        val target = current.singleOrNull { it.id == source.id } ?: return
        if (target.path != source.path || target.downloadId != source.downloadId) return
        val siblings = current.filter { it.id != target.id }
        if (siblings.isNotEmpty()) {
            removeSourcePreservingSiblings(target, siblings, deleteFiles = false)
            return
        }

        // A failed database read is not evidence that the item is missing.
        val item = downloadList.movieOrNull(target.itemId, userId)
            ?: downloadList.episodeOrNull(target.itemId, userId)
        if (item == null) {
            downloadStreams.deleteMediaStreamsOfSource(target.id)
            downloadSources.deleteSource(target.id)
            return
        }
        try {
            deleteItem(item, downloadSources.itemSource(target))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to delete orphan item ${item.name}")
        }
    }

    private fun startImagesDownloader(item: Item) {
        val downloadImagesRequest =
            OneTimeWorkRequestBuilder<ImagesDownloaderWorker>()
                .setInputData(workDataOf(ImagesDownloaderWorker.KEY_ITEM_ID to item.id.asString()))
                .build()

        // Episode downloads trigger image fetches for episode + season + show,
        // and a whole season download would otherwise enqueue the same show worker
        // N times. Dedupe on itemId so we only hit the image endpoint once per item.
        workManagerProvider
            .get()
            .enqueueUniqueWork(
                "image-download-${item.id.asString()}",
                ExistingWorkPolicy.KEEP,
                downloadImagesRequest,
            )
    }
}
