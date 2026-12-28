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
import dagger.Lazy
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
constructor(
    private val workManager: WorkManager,
    private val playbackEvents: PlaybackEvents,
    private val activeServer: Lazy<ActiveServerHolder>,
    private val appPreferences: AppPreferences,
) {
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
        scope.launch { playbackEvents.stopped.collect { requestSync() } }
        // Observe account and launcher privacy settings, not address/token refreshes.
        // The first emission replaces the old startup sync; changes request a fresh safe sync.
        scope.launch {
            combine(
                activeServer.get().flow.map { it.account }.distinctUntilChanged(),
                appPreferences.observe(appPreferences.tvWatchNext).distinctUntilChanged(),
                appPreferences.observe(appPreferences.hideSpoilers).distinctUntilChanged(),
            ) { account, enabled, hideSpoilers -> Triple(account, enabled, hideSpoilers) }
                .distinctUntilChanged()
                .collect { (account, enabled, _) ->
                    requestPrivacyCleanup()
                    if (enabled && validWatchNextAccount(account) != null) requestSync()
                }
        }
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

    private fun requestPrivacyCleanup() {
        workManager.enqueueUniqueWork(
            PRIVACY_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            watchNextPrivacyCleanupRequest(),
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
        const val PRIVACY_WORK_NAME = "watch_next_privacy_cleanup"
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
    private val activeServer: Lazy<ActiveServerHolder>,
    private val databaseStartup: ServerDatabaseStartup,
    private val lists: Provider<ItemLists>,
    private val catalog: Provider<ItemCatalog>,
    private val publisher: WatchNextPublisher,
    private val store: WatchNextStore,
) : CoroutineWorker(context, workerParams) {

    // Local privacy/recovery must not queue behind a slow remote request. Network
    // syncs are serialized separately; every provider/store transaction is serialized.
    override suspend fun doWork(): Result =
        if (inputData.getBoolean(RECOVERY_CLEANUP, false)) {
            workLocks.provider.withLock {
                when {
                    databaseStartup.canOpen() || publisher.clearVisible() -> Result.success()
                    runAttemptCount < MAX_RETRIES -> Result.retry()
                    else -> Result.failure()
                }
            }
        } else if (inputData.getBoolean(PRIVACY_CLEANUP, false)) {
            workLocks.provider.withLock {
                if (databaseStartup.canOpen()) cleanupPrivacy() else Result.success()
            }
        } else {
            workLocks.network.withLock {
                if (databaseStartup.canOpen()) sync() else Result.success()
            }
        }

    private fun cleanupPrivacy(): Result {
        val account = validWatchNextAccount(activeServer.get().value.account)
        val enabled = appPreferences.getValue(appPreferences.tvWatchNext)
        val hideSpoilers = appPreferences.getValue(appPreferences.hideSpoilers)
        return if (preparePrivacy(enabled, account, hideSpoilers)) Result.success()
        else cleanupFailure()
    }

    private suspend fun sync(): Result {
        val holder = activeServer.get()
        val session = holder.value
        val account = validWatchNextAccount(session.account)
        val hideSpoilers = appPreferences.getValue(appPreferences.hideSpoilers)
        val enabled = appPreferences.getValue(appPreferences.tvWatchNext)
        val snapshotMatches = {
            holder.value === session &&
                appPreferences.getValue(appPreferences.tvWatchNext) == enabled &&
                appPreferences.getValue(appPreferences.hideSpoilers) == hideSpoilers
        }
        val isCurrent = { enabled && snapshotMatches() }
        workLocks.provider.withLock {
            // A cleanup may have completed while this worker waited for the lock.
            // Do not replace the new owner's rows using an already invalid snapshot.
            if (!snapshotMatches()) {
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
            }
            if (!preparePrivacy(enabled, account, hideSpoilers)) return cleanupFailure()
            if (!enabled || account == null) return Result.success()
            if (!isCurrent()) return discardStaleSession()
            // Avoid remote calls on a device without a Watch Next provider.
            if (publisher.readPublished() == null) return Result.success()
        }

        val publicationAccount = account ?: return Result.success()
        // The provider lock is deliberately not held across either remote request.
        val candidates =
            try {
                loadCurrentWatchNextCandidates(
                    isCurrent = isCurrent,
                    resume = { lists.get().getResumeItems().items },
                    nextUp = { catalog.get().getNextUp() },
                    hideSpoilers = hideSpoilers,
                ) ?: return workLocks.provider.withLock { discardStaleSession() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isCurrent()) return workLocks.provider.withLock { discardStaleSession() }
                Timber.w(e, "Watch Next: could not load the items")
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
            }

        return workLocks.provider.withLock {
            // Local cleanup may have run while the network was suspended. Never plan
            // from the pre-fetch provider snapshot, even if the account is still current.
            if (!isCurrent()) return@withLock discardStaleSession()
            if (!preparePrivacy(true, publicationAccount, hideSpoilers)) return@withLock cleanupFailure()
            val published = publisher.readPublished() ?: return@withLock Result.success()
            publishCandidates(candidates, published, publicationAccount, hideSpoilers, isCurrent)
        }
    }

    // Called only with the provider lock held.
    private fun publishCandidates(
        candidates: List<WatchNextEntry>,
        published: List<PublishedProgram>,
        account: AccountKey,
        hideSpoilers: Boolean,
        isCurrent: () -> Boolean,
    ): Result {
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
        var complete = false
        val publishedCurrent =
            try {
                publishCurrentWatchNext(isCurrent) {
                    // Mark potentially revealing publication before the first provider mutation.
                    // If it fails partway, stricter privacy still requires verified cleanup.
                    if (!hideSpoilers && (plan.inserts.isNotEmpty() || plan.updates.isNotEmpty()) &&
                        !store.markSpoilerUnsafe()) return cleanupFailure()
                    val publication = publisher.apply(plan, published, account)
                    publication.programs?.let { store.programs = it }
                    // A dismissal observed before a partial mutation must survive its retry,
                    // including when the provider removed the hidden row before another write failed.
                    store.updateDismissed(before = dismissedBefore, after = plan.dismissed)
                    publication.observed?.let(store::rememberHiddenPrograms)
                    complete = publication.complete
                }
            } catch (e: CancellationException) {
                if (!isCurrent()) clearStalePublication()
                throw e
            } catch (e: Exception) {
                if (!isCurrent()) return discardStaleSession()
                throw e
            }
        if (!publishedCurrent) return discardStaleSession()
        return if (complete) Result.success() else cleanupFailure()
    }

    private fun discardStaleSession(): Result {
        // Never retain a result from an invalidated snapshot, including a switch during publication.
        if (!clearStalePublication()) return cleanupFailure()
        return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
    }

    private fun preparePrivacy(enabled: Boolean, account: AccountKey?, hideSpoilers: Boolean): Boolean {
        if (!reconcileWatchNextPrivacy(enabled, account, store.ownerAccount) { target ->
                resetWatchNextOwner(publisher, store, target)
            }) return false
        return !enabled || account == null || ensureWatchNextSpoilerPrivacy(
            hideSpoilers, store, publisher::readPublished, publisher::clear,
        )
    }

    private fun clearStalePublication(): Boolean {
        val current = validWatchNextAccount(activeServer.get().value.account)
        val enabled = appPreferences.getValue(appPreferences.tvWatchNext)
        return if (enabled && current != null && current == store.ownerAccount) {
            clearWatchNextKeepingDismissals(store, publisher::readPublished, publisher::clear)
        } else resetWatchNextOwner(publisher, store, null)
    }

    private fun cleanupFailure(): Result =
        if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()

    private companion object {
        const val MAX_RETRIES = 3
        val workLocks = WatchNextWorkLocks()
    }
}

/** Independent lifetimes: local provider cleanup never acquires the remote sync lock. */
internal class WatchNextWorkLocks {
    val network = Mutex()
    val provider = Mutex()
}

private const val RECOVERY_CLEANUP = "recovery_cleanup"
private const val PRIVACY_CLEANUP = "privacy_cleanup"

/** Keep the old owner and reconciliation state until the provider confirms removal. */
internal fun resetWatchNextOwner(
    publisher: WatchNextPublisher,
    store: WatchNextStore,
    ownerAccount: AccountKey?,
): Boolean {
    if (!publisher.clear()) return false
    store.clear()
    if (ownerAccount != null) {
        store.ownerAccount = ownerAccount
        store.markPrivacyCleared() // verified empty provider
    }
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

/** This local-only request must never be gated on network availability. */
internal fun watchNextPrivacyCleanupRequest() =
    OneTimeWorkRequestBuilder<WatchNextSyncWorker>()
        .setInputData(workDataOf(PRIVACY_CLEANUP to true))
        .build()

internal fun validWatchNextAccount(account: AccountKey?): AccountKey? =
    account?.takeIf { it.serverId.value.isNotBlank() && it.userId.value.isNotBlank() }

/** Unknown legacy ownership is not evidence of an empty provider, even when signed out. */
internal fun reconcileWatchNextPrivacy(
    enabled: Boolean,
    current: AccountKey?,
    stored: AccountKey?,
    reset: (AccountKey?) -> Boolean,
): Boolean {
    val target = validWatchNextAccount(current).takeIf { enabled }
    return if (target != null && target == stored) true else reset(target)
}

/** Clear potentially revealing rows without forgetting the current account's dismissals. */
internal fun clearWatchNextKeepingDismissals(
    store: WatchNextStore,
    read: () -> List<PublishedProgram>?,
    clear: () -> Boolean,
): Boolean {
    val published = read() ?: return false
    store.rememberHiddenPrograms(published)
    if (!clear()) return false
    store.markPrivacyCleared()
    return true
}

/** A stricter setting cannot reuse rows whose spoiler policy is unknown or revealing. */
internal fun ensureWatchNextSpoilerPrivacy(
    hideSpoilers: Boolean,
    store: WatchNextStore,
    read: () -> List<PublishedProgram>?,
    clear: () -> Boolean,
): Boolean =
    !hideSpoilers || store.spoilerSafe || clearWatchNextKeepingDismissals(store, read, clear)
