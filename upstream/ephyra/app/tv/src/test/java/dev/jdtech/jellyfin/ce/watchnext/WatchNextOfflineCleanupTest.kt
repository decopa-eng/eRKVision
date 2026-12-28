package dev.jdtech.jellyfin.ce.watchnext

import android.app.Application
import androidx.work.NetworkType
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.server.model.AccountKey
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class WatchNextOfflineCleanupTest {
    private val first = AccountKey("one".toServerId(), "user".toUserId())
    private val second = AccountKey("two".toServerId(), "user".toUserId())

    @Test
    fun `privacy request has no network constraint`() {
        val request = watchNextPrivacyCleanupRequest()
        assertEquals(NetworkType.NOT_REQUIRED, request.workSpec.constraints.requiredNetworkType)
        assertTrue(request.workSpec.input.getBoolean("privacy_cleanup", false))
        assertFalse(request.workSpec.input.getBoolean("recovery_cleanup", false))
    }

    @Test
    fun `logout disable and unknown legacy owner demand cleanup`() {
        val targets = mutableListOf<AccountKey?>()
        val reset: (AccountKey?) -> Boolean = { targets.add(it); true }
        assertTrue(reconcileWatchNextPrivacy(true, null, first, reset))
        assertTrue(reconcileWatchNextPrivacy(false, first, first, reset))
        assertTrue(reconcileWatchNextPrivacy(true, null, null, reset))
        assertEquals(listOf<AccountKey?>(null, null, null), targets)
    }

    @Test
    fun `switch clears foreign rows while current owner is unchanged`() {
        val targets = mutableListOf<AccountKey?>()
        val reset: (AccountKey?) -> Boolean = { targets.add(it); true }
        assertTrue(reconcileWatchNextPrivacy(true, first, first, reset))
        assertTrue(targets.isEmpty())
        assertTrue(reconcileWatchNextPrivacy(true, second, first, reset))
        assertEquals(listOf<AccountKey?>(second), targets)
        assertFalse(reconcileWatchNextPrivacy(true, second, first) { false })
    }
}
