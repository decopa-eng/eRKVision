package dev.jdtech.jellyfin.ce.watchnext

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.tvprovider.media.tv.TvContractCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * The launcher tells the app when the user removes one of its programs from the Watch Next row. The
 * item is remembered as dismissed, so the next sync doesn't add it back (see [planWatchNext]).
 */
@AndroidEntryPoint
class WatchNextRemovedReceiver : BroadcastReceiver() {
    @Inject lateinit var store: WatchNextStore

    @Inject lateinit var publisher: WatchNextPublisher

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED) return
        val programId = intent.getLongExtra(TvContractCompat.EXTRA_WATCH_NEXT_PROGRAM_ID, -1)
        if (programId < 0) return
        handleWatchNextDismissal(store, programId, publisher::readPublished)
    }
}

/** A broadcast is a hint to re-read the provider, not authority to dismiss an item. */
internal fun handleWatchNextDismissal(
    store: WatchNextStore,
    programId: Long,
    readPublished: () -> List<PublishedProgram>?,
) {
    if (programId < 0) return
    val owner = store.ownerAccount ?: return
    if (programId !in store.programs.values) return
    val observed = try {
        readPublished()?.singleOrNull { it.programId == programId }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } ?: return
    store.dismissObserved(owner, observed)
}
