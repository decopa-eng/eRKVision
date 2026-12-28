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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension
import org.robolectric.shadows.ShadowContentResolver

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class WatchNextPublicationTest {
    private val account = AccountKey("server".toServerId(), "user".toUserId())
    private fun entry(id: String, position: Long = 100) = WatchNextEntry(
        itemId = id, kind = WatchNextKind.CONTINUE, itemType = WatchNextItemType.MOVIE,
        title = id, positionMs = position, lastEngagementMs = 10,
    )

    private class Provider : ContentProvider() {
        val rows = linkedMapOf<Long, ContentValues>()
        var acceptWithoutWriting = false
        var unreadable = false
        var queries = 0
        private var next = 20L

        fun put(id: Long, entry: WatchNextEntry, browsable: Boolean = true) {
            rows[id] = ContentValues().apply {
                put("internal_provider_id", entry.itemId)
                put("internal_provider_data", Json.encodeToString(WatchNextEntry.serializer(), entry).toByteArray())
                put("browsable", if (browsable) 1 else 0)
            }
        }
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?,
        ): MatrixCursor? {
            queries++
            if (unreadable) return null
            return MatrixCursor(arrayOf("_id", "browsable", "internal_provider_id", "internal_provider_data")).apply {
                for ((id, values) in rows) addRow(arrayOf(id, values.getAsInteger("browsable") ?: 1,
                    values.getAsString("internal_provider_id"), values.getAsByteArray("internal_provider_data")))
            }
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            val id = uri.lastPathSegment!!.toLong()
            if (acceptWithoutWriting) return 1
            return if (rows.remove(id) != null) 1 else 0
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?,
            selectionArgs: Array<out String>?): Int {
            val row = rows[uri.lastPathSegment!!.toLong()] ?: return 0
            if (!acceptWithoutWriting && values != null) row.putAll(values)
            return 1
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val id = next++
            if (!acceptWithoutWriting) rows[id] = ContentValues(values).apply { put("browsable", 1) }
            return TvContractCompat.buildWatchNextProgramUri(id)
        }
    }

    @Test
    fun `provider false acknowledgements cannot complete delete update or insert`() {
        val provider = Provider()
        provider.put(12, entry("removed"))
        provider.put(13, entry("retained"))
        ShadowContentResolver.registerProviderInternal("android.media.tv", provider)
        val publisher = WatchNextPublisher(RuntimeEnvironment.getApplication())
        val changed = entry("retained", 200)
        val added = entry("added")
        val plan = WatchNextPlan(listOf(added), listOf(13L to changed), listOf(12L), emptyMap())
        provider.acceptWithoutWriting = true
        // Each operation must independently fail its own readback check.
        for (partial in listOf(
            plan.copy(inserts = emptyList(), updates = emptyList()),
            plan.copy(inserts = emptyList(), deletes = emptyList()),
            plan.copy(updates = emptyList(), deletes = emptyList()),
        )) {
            val failed = publisher.apply(partial, publisher.readPublished()!!, account)
            assertFalse(failed.complete)
            assertEquals(mapOf("removed" to 12L, "retained" to 13L), failed.programs)
        }
        provider.acceptWithoutWriting = false
        val repaired = publisher.apply(plan, publisher.readPublished()!!, account)
        assertTrue(repaired.complete)
        assertEquals(setOf("retained", "added"), repaired.programs!!.keys)
        assertEquals(setOf(changed, added), repaired.observed!!.mapNotNull { it.entry }.toSet())
    }

    @Test
    fun `unreadable mutation retains unknown mapping and no op avoids extra provider query`() {
        val provider = Provider()
        provider.put(12, entry("retained"))
        ShadowContentResolver.registerProviderInternal("android.media.tv", provider)
        val publisher = WatchNextPublisher(RuntimeEnvironment.getApplication())
        val published = publisher.readPublished()!!
        val queries = provider.queries
        val noOp = publisher.apply(WatchNextPlan(emptyList(), emptyList(), emptyList(), emptyMap()), published, account)
        assertTrue(noOp.complete)
        assertEquals(queries, provider.queries)
        assertEquals(mapOf("retained" to 12L), noOp.programs)
        provider.unreadable = true
        val unknown = publisher.apply(WatchNextPlan(emptyList(), emptyList(), listOf(12L), emptyMap()), published, account)
        assertFalse(unknown.complete)
        assertNull(unknown.programs)
        assertNull(unknown.observed)
    }
}
