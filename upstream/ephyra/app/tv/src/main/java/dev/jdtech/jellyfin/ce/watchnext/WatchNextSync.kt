package dev.jdtech.jellyfin.ce.watchnext

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.catalog.port.ItemLists
import dev.jdtech.jellyfin.application.playback.service.PlaybackEvents
import dev.jdtech.jellyfin.database.ServerDatabaseStartup
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.server.model.AccountKey
import dev.jdtech.jellyfin.domain.server.port.ActiveServerHolder
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Keeps the launcher's Watch Next row (#138) in step with the server's Continue Watching and Next
 * Up. The work itself runs in [WatchNextSyncWorker]; this class decides when.
 *
 * A sync runs when the app starts, when the player has reported a stop, when the user leaves the
 * app (which also covers a changed setting or user), and every [PERIODIC_HOURS] for what was
 * watched on other devices. Each sync is two small requests, and only when there is a network.
 */
@Singleton
class WatchNextSync
@Inject
constructor(private val workManager: WorkManager, private val playbackEvents: PlaybackEvents) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    /** Schedules the periodic sync and a sync now, and starts syncing after playback. */
    fun start() {
        if (started) return
        started = true
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WatchNextSyncWorker>(PERIODIC_HOURS, TimeUnit.HOURS)
                .setConstraints(networkConstraints)
                .build(),
        )
        requestSync()
        scope.launch { playbackEvents.stopped.collect { requestSync() } }
    }

    /** Runs a sync once there is a network, after the one that is running, if any. */
    fun requestSync() {
        workManager.enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<WatchNextSyncWorker>()
                .setConstraints(networkConstraints)
                .build(),
        )
    }

    /** Removes visible launcher entries while the database cannot be opened. */
    fun requestRecoveryCleanup() {
        workManager.enqueueUniqueWork(
            RECOVERY_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<WatchNextSyncWorker>()
                .setInputData(workDataOf(RECOVERY_CLEANUP to true))
                .build(),
        )
    }

    private companion object {
        const val WORK_NAME = "watch_next_sync"
        const val PERIODIC_WORK_NAME = "watch_next_sync_periodic"
        const val RECOVERY_WORK_NAME = "watch_next_recovery_cleanup"
        const val PERIODIC_HOURS = 3L
        val networkConstraints =
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    }
}

@HiltWorker
class WatchNextSyncWorker
@AssistedInject
constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val appPreferences: AppPreferences,
    private val activeServer: ActiveServerHolder,
    private val databaseStartup: ServerDatabaseStartup,
    private val lists: Provider<ItemLists>,
    private val catalog: Provider<ItemCatalog>,
    private val publisher: WatchNextPublisher,
    private val store: WatchNextStore,
) : CoroutineWorker(context, workerParams) {

    // The periodic and the one-off sync are separate unique works, so they can run at once.
    override suspend fun doWork(): Result = syncLock.withLock {
        val ready = databaseStartup.canOpen()
        if (inputData.getBoolean(RECOVERY_CLEANUP, false)) {
            when {
                ready || publisher.clearVisible() -> Result.success()
                runAttemptCount < MAX_RETRIES -> Result.retry()
                else -> Result.failure()
            }
        } else {
            if (ready) sync() else Result.success()
        }
    }

    private suspend fun sync(): Result {
        val session = activeServer.value
        val account = session.account?.takeIf {
            it.serverId.value.isNotBlank() && it.userId.value.isNotBlank()
        }
        val hideSpoilers = appPreferences.getValue(appPreferences.hideSpoilers)
        val isCurrent = {
            activeServer.value === session &&
                appPreferences.getValue(appPreferences.tvWatchNext) &&
                appPreferences.getValue(appPreferences.hideSpoilers) == hideSpoilers
        }
        if (!appPreferences.getValue(appPreferences.tvWatchNext) || account == null) {
            if (!resetWatchNextOwner(publisher, store, null)) return cleanupFailure()
            return Result.success()
        }
        if (store.ownerAccount != account) {
            // Another user's items must not stay on the launcher.
            if (!resetWatchNextOwner(publisher, store, account)) return cleanupFailure()
        }
        val published = publisher.readPublished() ?: return Result.success()

        val candidates =
            try {
                loadCurrentWatchNextCandidates(
                    isCurrent = isCurrent,
                    resume = { lists.get().getResumeItems().items },
                    nextUp = { catalog.get().getNextUp() },
                    hideSpoilers = hideSpoilers,
                ) ?: return discardStaleSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isCurrent()) return discardStaleSession()
                Timber.w(e, "Watch Next: could not load the items")
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
            }

        val dismissedBefore = store.dismissed
        val plan =
            planWatchNext(
                candidates = candidates,
                published = published,
                dismissed = dismissedBefore,
                nowMs = System.currentTimeMillis(),
            )
        Timber.d(
            "Watch Next: ${plan.inserts.size} new, ${plan.updates.size} updated, ${plan.deletes.size} removed",
        )
        val publishedCurrent =
            try {
                publishCurrentWatchNext(isCurrent) {
                    store.programs = publisher.apply(plan, published, account)
                    store.updateDismissed(before = dismissedBefore, after = plan.dismissed)
                }
            } catch (e: CancellationException) {
                if (!isCurrent()) resetWatchNextOwner(publisher, store, null)
                throw e
            } catch (e: Exception) {
                if (!isCurrent()) return discardStaleSession()
                throw e
            }
        if (!publishedCurrent) return discardStaleSession()
        return Result.success()
    }

    private fun discardStaleSession(): Result {
        // Never retain a result from an invalidated snapshot, including a switch during publication.
        if (!resetWatchNextOwner(publisher, store, null)) return cleanupFailure()
        return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
    }

    private fun cleanupFailure(): Result =
        if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()

    private companion object {
        const val MAX_RETRIES = 3
        val syncLock = Mutex()
    }
}

private const val RECOVERY_CLEANUP = "recovery_cleanup"

/** Keep the old owner and reconciliation state until the provider confirms removal. */
internal fun resetWatchNextOwner(
    publisher: WatchNextPublisher,
    store: WatchNextStore,
    ownerAccount: AccountKey?,
): Boolean {
    if (!publisher.clear()) return false
    store.clear()
    if (ownerAccount != null) store.ownerAccount = ownerAccount
    return true
}

/** Do not combine results fetched under different active session or privacy snapshots. */
internal suspend fun loadCurrentWatchNextCandidates(
    isCurrent: () -> Boolean,
    resume: suspend () -> List<Item>,
    nextUp: suspend () -> List<Episode>,
    hideSpoilers: Boolean,
): List<WatchNextEntry>? {
    if (!isCurrent()) return null
    val resumed = resume()
    if (!isCurrent()) return null
    val next = nextUp()
    if (!isCurrent()) return null
    return watchNextCandidates(resumed, next, hideSpoilers)
}

/** Check immediately before and after the synchronous provider writes. */
internal inline fun publishCurrentWatchNext(
    isCurrent: () -> Boolean,
    publish: () -> Unit,
): Boolean {
    if (!isCurrent()) return false
    publish()
    return isCurrent()
}
