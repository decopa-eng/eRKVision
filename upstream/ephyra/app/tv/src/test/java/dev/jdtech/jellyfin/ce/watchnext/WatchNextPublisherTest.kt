package dev.jdtech.jellyfin.ce.watchnext

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import androidx.tvprovider.media.tv.TvContractCompat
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
import org.robolectric.shadows.ShadowContentResolver

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class WatchNextPublisherTest {
    @Test
    fun `clearing during database recovery keeps hidden dismissal rows`() {
        val deleted = mutableListOf<Uri>()
        var deleteAttempts = 0
        var visible = true
        var failReadback = false
        val provider =
            object : ContentProvider() {
                override fun onCreate() = true

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): MatrixCursor? {
                    if (failReadback) {
                        failReadback = false
                        return null
                    }
                    return MatrixCursor(arrayOf("_id", "browsable")).apply {
                        if (visible) addRow(arrayOf(12L, 1))
                        addRow(arrayOf(15L, 0))
                    }
                }

                override fun delete(
                    uri: Uri,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ): Int {
                    deleted.add(uri)
                    return when (++deleteAttempts) {
                        1 -> -1
                        2 -> error("TvProvider is temporarily unavailable")
                        3 -> 0 // False success: the visible row still exists.
                        4 -> { failReadback = true; 1 }
                        else -> { visible = false; 1 }
                    }
                }

                override fun getType(uri: Uri): String? = null

                override fun insert(uri: Uri, values: ContentValues?): Uri? = null

                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0
            }
        ShadowContentResolver.registerProviderInternal("android.media.tv", provider)

        val publisher = WatchNextPublisher(RuntimeEnvironment.getApplication())
        repeat(4) { assertFalse(publisher.clearVisible()) }
        assertTrue(publisher.clearVisible())
        assertTrue(publisher.clearVisible()) // Hidden-only recovery is idempotent.
        assertEquals(listOf(15L), publisher.readPublished()!!.map { it.programId })
        assertEquals(List(5) { TvContractCompat.buildWatchNextProgramUri(12L) }, deleted)
    }
    @Test
    fun `owner transition preserves old reconciliation state until provider is empty`() {
        var attempt = 0
        var rows = true
        val provider =
            object : ContentProvider() {
                override fun onCreate() = true

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ) = MatrixCursor(arrayOf("_id", "browsable")).apply {
                    if (rows) addRow(arrayOf(12L, 1))
                }

                override fun delete(
                    uri: Uri,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ): Int {
                    assertEquals(TvContractCompat.WatchNextPrograms.CONTENT_URI, uri)
                    return when (++attempt) {
                        1 -> -1
                        2 -> error("Temporary provider failure")
                        3 -> 1 // Provider reports success but a row remains.
                        else -> { rows = false; 1 }
                    }
                }

                override fun getType(uri: Uri): String? = null
                override fun insert(uri: Uri, values: ContentValues?): Uri? = null
                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0
            }
        ShadowContentResolver.registerProviderInternal("android.media.tv", provider)
        val context = RuntimeEnvironment.getApplication()
        val publisher = WatchNextPublisher(context)
        val store = WatchNextStore(context)
        store.clear()
        val old = AccountKey("old-server".toServerId(), "same-user".toUserId())
        val new = AccountKey("new-server".toServerId(), "same-user".toUserId())
        store.ownerAccount = old
        store.programs = mapOf("old-item" to 12L)
        store.dismissed = mapOf("old-item" to 100L)

        repeat(3) {
            assertFalse(resetWatchNextOwner(publisher, store, new))
            assertEquals(old, store.ownerAccount)
            assertEquals(mapOf("old-item" to 12L), store.programs)
            assertEquals(mapOf("old-item" to 100L), store.dismissed)
        }
        assertTrue(resetWatchNextOwner(publisher, store, new))
        assertEquals(new, store.ownerAccount)
        assertTrue(store.programs.isEmpty())
        assertTrue(store.dismissed.isEmpty())
        assertTrue(resetWatchNextOwner(publisher, store, null))
        assertEquals(null, store.ownerAccount)
    }
}
