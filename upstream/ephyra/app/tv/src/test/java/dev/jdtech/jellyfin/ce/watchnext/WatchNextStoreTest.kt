package dev.jdtech.jellyfin.ce.watchnext

import android.app.Application
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.server.model.AccountKey
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class WatchNextStoreTest {
    private val account = AccountKey("fixture-server".toServerId(), "fixture-user".toUserId())
    private val other = AccountKey("other-server".toServerId(), "fixture-user".toUserId())

    private fun hidden(id: Long, item: String, position: Long?): PublishedProgram =
        PublishedProgram(id, item, false, position?.let {
            WatchNextEntry(item, WatchNextKind.CONTINUE, WatchNextItemType.MOVIE, "Fixture", positionMs = it)
        })

    @Test
    fun `broadcast hint cannot dismiss visible missing ambiguous or mismatched provider rows`() {
        val store = WatchNextStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.ownerAccount = account
        store.programs = mapOf("a" to 1L)
        val row = hidden(1, "a", 100L)
        for (observed in listOf(null, emptyList(), listOf(row.copy(browsable = true)),
            listOf(row.copy(itemId = "b")), listOf(row, row))) {
            handleWatchNextDismissal(store, 1) { observed }
            assertEquals(emptyMap(), store.dismissed)
        }
        handleWatchNextDismissal(store, 1) { error("synthetic provider failure") }
        assertEquals(emptyMap(), store.dismissed)
        var queries = 0
        handleWatchNextDismissal(store, 2) { queries++; listOf(row) }
        assertEquals(0, queries)
        assertEquals(emptyMap(), store.dismissed)
        handleWatchNextDismissal(store, 1) { listOf(row) }
        assertEquals(mapOf("a" to 100L), store.dismissed)
    }

    @Test
    fun `dismissal observation cannot cross account or program mapping changes`() {
        val store = WatchNextStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.programs = mapOf("a" to 1L)
        val row = hidden(1, "a", 100L)
        var queries = 0
        handleWatchNextDismissal(store, 1) { queries++; listOf(row) }
        assertEquals(0, queries)
        store.ownerAccount = account
        handleWatchNextDismissal(store, 1) {
            store.ownerAccount = other
            listOf(row)
        }
        assertEquals(emptyMap(), store.dismissed)
        handleWatchNextDismissal(store, 1) {
            store.programs = mapOf("a" to 2L)
            listOf(row)
        }
        assertEquals(emptyMap(), store.dismissed)
        handleWatchNextDismissal(store, 2) { listOf(hidden(2, "a", null)) }
        assertEquals(mapOf("a" to UNKNOWN_POSITION), store.dismissed)
    }

    @Test
    fun `newer dismissal of a previously dismissed item survives stale plan removal`() {
        val store = WatchNextStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.ownerAccount = account
        store.programs = mapOf("a" to 1L)
        store.dismissObserved(account, hidden(1, "a", 100L))
        val before = store.dismissed
        val plan = planWatchNext(
            listOf(WatchNextEntry("a", WatchNextKind.CONTINUE, WatchNextItemType.MOVIE,
                "Fixture", positionMs = 200L)),
            emptyList(), before, 1_000L,
        )
        assertEquals(emptyMap(), plan.dismissed)
        store.dismissObserved(account, hidden(1, "a", 200L))
        store.updateDismissed(before, plan.dismissed)
        assertEquals(mapOf("a" to 200L), store.dismissed)
    }

    @Test
    fun `launcher dismissal takes precedence over planned hidden row position`() {
        val store = WatchNextStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.ownerAccount = account
        store.programs = mapOf("a" to 1L)
        val before = store.dismissed
        val item = WatchNextEntry("a", WatchNextKind.CONTINUE, WatchNextItemType.MOVIE,
            "Fixture", positionMs = 100L)
        val plan = planWatchNext(listOf(item), listOf(PublishedProgram(1, "a", false, item)),
            before, 1_000L)
        assertEquals(mapOf("a" to 100L), plan.dismissed)
        store.dismissObserved(account, hidden(1, "a", 200L))
        store.updateDismissed(before, plan.dismissed)
        assertEquals(mapOf("a" to 200L), store.dismissed)
    }

    @Test
    fun `unchanged entries follow plan and unrelated new dismissals survive`() {
        val store = WatchNextStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.ownerAccount = account
        store.programs = mapOf("old" to 1L, "unknown" to 2L, "new" to 3L)
        store.dismissObserved(account, hidden(1, "old", 100L))
        store.dismissObserved(account, hidden(2, "unknown", null))
        val before = store.dismissed
        store.dismissObserved(account, hidden(3, "new", 300L))
        store.updateDismissed(before, mapOf("unknown" to 200L, "hidden" to 400L))
        assertEquals(mapOf("unknown" to 200L, "new" to 300L, "hidden" to 400L), store.dismissed)
    }
}
