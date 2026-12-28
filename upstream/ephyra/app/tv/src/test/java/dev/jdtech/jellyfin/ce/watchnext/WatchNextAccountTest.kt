package dev.jdtech.jellyfin.ce.watchnext

import android.app.Application
import android.content.Context
import android.content.Intent
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.server.model.AccountKey
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class WatchNextAccountTest {
    private val first = AccountKey("server-a".toServerId(), "same-user".toUserId())
    private val second = AccountKey("server-b".toServerId(), "same-user".toUserId())

    @Test
    fun `intent round trip rejects same user on another server`() {
        val context = RuntimeEnvironment.getApplication()
        val link = WatchNextLink("item", WatchNextItemType.MOVIE, first)
        val parsed = WatchNextLink.fromIntent(Intent.parseUri(link.toIntent(context).toUri(Intent.URI_INTENT_SCHEME), Intent.URI_INTENT_SCHEME))!!
        assertEquals(link, parsed)
        assertTrue(parsed.matchesAccount(first))
        assertFalse(parsed.matchesAccount(second))
        assertFalse(parsed.matchesAccount(null))
    }

    @Test
    fun `legacy and blank server intents cannot authorize playback`() {
        val context = RuntimeEnvironment.getApplication()
        val intent = WatchNextLink("item", WatchNextItemType.MOVIE, first).toIntent(context)
        intent.removeExtra("watch_next_server_id")
        assertNull(WatchNextLink.fromIntent(intent))
        intent.putExtra("watch_next_server_id", " ")
        assertNull(WatchNextLink.fromIntent(intent))
    }

    @Test
    fun `legacy owner is unknown until both identities are stored`() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("watch_next", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("owner_user_id", "same-user").commit()
        val store = WatchNextStore(context)
        assertNull(store.ownerAccount)
        store.ownerAccount = first
        assertEquals(first, WatchNextStore(context).ownerAccount)
        assertFalse(second == store.ownerAccount)
        store.clear()
        assertNull(store.ownerAccount)
    }
}
