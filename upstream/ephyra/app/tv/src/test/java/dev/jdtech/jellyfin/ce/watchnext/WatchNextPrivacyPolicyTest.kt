package dev.jdtech.jellyfin.ce.watchnext

import android.app.Application
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.server.model.AccountKey
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class WatchNextPrivacyPolicyTest {
    private val store = WatchNextStore(RuntimeEnvironment.getApplication())
    private val account = AccountKey("server".toServerId(), "user".toUserId())

    private fun setup() {
        store.clear()
        store.ownerAccount = account
        store.programs = mapOf("visible" to 1L, "hidden" to 2L)
        store.dismissed = mapOf("previous" to 500L)
    }

    @Test
    fun `unknown policy stays unsafe until verified clear`() {
        setup()
        assertFalse(store.spoilerSafe)
        assertTrue(ensureWatchNextSpoilerPrivacy(false, store, { error("unexpected read") }, { error("unexpected clear") }))
        assertFalse(ensureWatchNextSpoilerPrivacy(true, store, { emptyList() }, { false }))
        assertFalse(store.spoilerSafe)
        assertEquals(mapOf("visible" to 1L, "hidden" to 2L), store.programs)
        assertTrue(ensureWatchNextSpoilerPrivacy(true, store, { emptyList() }, { true }))
        assertTrue(store.spoilerSafe)
        assertTrue(store.programs.isEmpty())
        assertEquals(account, store.ownerAccount)
        assertEquals(mapOf("previous" to 500L), store.dismissed)
        assertTrue(ensureWatchNextSpoilerPrivacy(true, store, { error("unexpected read") }, { error("unexpected clear") }))
        assertTrue(store.markSpoilerUnsafe())
        assertFalse(WatchNextStore(RuntimeEnvironment.getApplication()).spoilerSafe)
    }

    @Test
    fun `hidden rows and concurrent dismissals survive verified cleanup`() {
        setup()
        val hidden = WatchNextEntry("hidden", WatchNextKind.CONTINUE, WatchNextItemType.MOVIE, "title", positionMs = 250L)
        val rows = listOf(PublishedProgram(2L, "hidden", false, hidden), PublishedProgram(1L, "visible", true, null))
        assertTrue(clearWatchNextKeepingDismissals(store, { rows }) {
            // The initially visible row was genuinely hidden while cleanup ran.
            val removed = WatchNextEntry("visible", WatchNextKind.CONTINUE, WatchNextItemType.MOVIE,
                "title", positionMs = 700L)
            store.dismissObserved(account, PublishedProgram(1L, "visible", false, removed))
            true
        })
        assertEquals(mapOf("previous" to 500L, "hidden" to 250L, "visible" to 700L), store.dismissed)
        assertTrue(store.programs.isEmpty())
        assertEquals(account, store.ownerAccount)
    }

    @Test
    fun `unreadable provider cannot claim safe cleanup`() {
        setup()
        var clearCalls = 0
        assertFalse(clearWatchNextKeepingDismissals(store, { null }) { clearCalls++; true })
        assertEquals(0, clearCalls)
        assertFalse(store.spoilerSafe)
        assertEquals(mapOf("previous" to 500L), store.dismissed)
    }
}
