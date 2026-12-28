package dev.jdtech.jellyfin.ce.watchnext

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import dagger.Lazy
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.catalog.port.ItemLists
import dev.jdtech.jellyfin.application.catalog.port.ItemsResult
import dev.jdtech.jellyfin.application.playback.service.PlaybackEvents
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.database.ServerDatabaseStartup
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.EpisodeField
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemFilter
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.SortBy
import dev.jdtech.jellyfin.domain.catalog.model.SortOrder
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.server.port.ActiveServer
import dev.jdtech.jellyfin.domain.server.port.ActiveServerHolder
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.testing.ContractLibrary
import java.util.concurrent.TimeUnit
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowLooper

/**
 * Actual worker entrypoint with a real Room startup gate, settings and reconciliation store.
 * Only the remote catalog and Android TV provider are controlled fixtures.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class WatchNextWorkerRunTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val room = Room.inMemoryDatabaseBuilder(context, ServerDatabase::class.java)
        .setDriver(AndroidSQLiteDriver()).build()
    private val startup = ServerDatabaseStartup(room)
    private val preferences = AppPreferences(context.getSharedPreferences("watch-next-worker-test", Context.MODE_PRIVATE))
    private val store = WatchNextStore(context)
    private val publisher = WatchNextPublisher(context)
    private val provider = TableProvider()
    private val movie = ContractLibrary.movieWithResume
    private val itemId = movie.id.asString()
    private val first = ActiveServer(serverId = "old-server".toServerId(), userId = ContractLibrary.userId)
    private val second = first.copy(serverId = "new-server".toServerId())
    private val holder = ActiveServerHolder(first)
    private var resume: suspend () -> List<Item> = { listOf(movie) }
    private var resumeCalls = 0
    private var nextCalls = 0

    init {
        ShadowContentResolver.registerProviderInternal("android.media.tv", provider)
        store.clear()
        preferences.setValue(preferences.tvWatchNext, true)
        preferences.setValue(preferences.hideSpoilers, false)
        store.ownerAccount = assertNotNull(first.account)
    }

    @AfterEach
    fun close() = room.close()

    private val workerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context, workerClassName: String, workerParameters: WorkerParameters,
        ) = WatchNextSyncWorker(
            appContext, workerParameters, preferences, Lazy { holder }, startup,
            Provider { lists }, Provider { catalog }, publisher, store,
        )
    }

    private fun worker(privacy: Boolean = false, attempt: Int = 0): WatchNextSyncWorker =
        TestListenableWorkerBuilder<WatchNextSyncWorker>(context)
            .setInputData(workDataOf("privacy_cleanup" to privacy))
            .setRunAttemptCount(attempt)
            .setWorkerFactory(workerFactory)
            .build()

    @Test
    fun `actual local worker clears old owner before suspended network worker returns`() = runBlocking {
        assertTrue(startup.canOpen())
        val entry = assertNotNull(movie.toWatchNextEntry(WatchNextKind.CONTINUE))
        provider.seed(12L, entry)
        store.programs = mapOf(itemId to 12L)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        resume = {
            entered.complete(Unit)
            release.await()
            listOf(movie)
        }
        withTimeout(10_000) {
            val remote = async(start = CoroutineStart.UNDISPATCHED) { worker().doWork() }
            entered.await()
            holder.switchTo(second)
            val local = worker(privacy = true).doWork()
            assertEquals(ListenableWorker.Result.success(), local)
            assertFalse(remote.isCompleted)
            assertEquals(second.account, store.ownerAccount)
            assertTrue(publisher.readPublished()!!.isEmpty())
            assertTrue(store.programs.isEmpty())
            assertEquals(1, resumeCalls)
            assertEquals(0, nextCalls)
            release.complete(Unit)
            assertEquals(ListenableWorker.Result.retry(), remote.await())
            assertEquals(second.account, store.ownerAccount)
            assertTrue(publisher.readPublished()!!.isEmpty())
            assertEquals(0, provider.inserts)
            assertEquals(0, nextCalls)
        }
    }

    @Test
    fun `actual worker retries unconfirmed publication fails at limit and repairs on next run`() = runBlocking {
        assertTrue(startup.canOpen())
        provider.ignoreInsert = true
        assertEquals(ListenableWorker.Result.retry(), worker().doWork())
        assertTrue(store.programs.isEmpty())
        assertTrue(publisher.readPublished()!!.isEmpty())
        assertEquals(ListenableWorker.Result.failure(), worker(attempt = 3).doWork())
        assertTrue(store.programs.isEmpty())
        provider.ignoreInsert = false
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        val row = publisher.readPublished()!!.single()
        assertEquals(itemId, row.itemId)
        assertEquals(movie.toWatchNextEntry(WatchNextKind.CONTINUE)?.positionMs, row.entry?.positionMs)
        assertEquals(mapOf(itemId to row.programId), store.programs)
        assertEquals(3, provider.inserts)
        // A steady-state pass must not insert again.
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        assertEquals(3, provider.inserts)
        assertEquals(4, resumeCalls)
        assertEquals(4, nextCalls)
    }

    @Test
    fun `WorkManager runs local cleanup while connected sync remains constrained`() = runBlocking {
        assertTrue(startup.canOpen())
        provider.seed(12L, assertNotNull(movie.toWatchNextEntry(WatchNextKind.CONTINUE)))
        store.programs = mapOf(itemId to 12L)
        holder.switchTo(second)

        // TestScheduler starts work without constraints, but waits for TestDriver to
        // explicitly satisfy CONNECTED. Never release that constraint in this case.
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setTaskExecutor(SynchronousExecutor())
                .setWorkerFactory(workerFactory)
                .build(),
        )
        val manager = WorkManager.getInstance(context)
        assertNotNull(WorkManagerTestInitHelper.getTestDriver(context))
        try {
            val scheduler = WatchNextSync(manager, PlaybackEvents(), Lazy { holder }, preferences)
            scheduler.requestSync()
            val privacy = watchNextPrivacyCleanupRequest()
            manager.enqueueUniqueWork("watch_next_privacy_cleanup", ExistingWorkPolicy.APPEND_OR_REPLACE, privacy)
                .result.get(5, TimeUnit.SECONDS)
            withTimeout(10_000) {
                while (true) {
                    ShadowLooper.idleMainLooper()
                    val state = manager.getWorkInfoById(privacy.id).get(5, TimeUnit.SECONDS)?.state
                    if (state == WorkInfo.State.SUCCEEDED) break
                    check(state == null || !state.isFinished) { "privacy worker ended in $state" }
                    delay(20)
                }
            }
            val network = manager.getWorkInfosForUniqueWork("watch_next_sync").get(5, TimeUnit.SECONDS).single()
            assertEquals(WorkInfo.State.ENQUEUED, network.state)
            assertEquals(0, network.runAttemptCount)
            assertEquals(0, resumeCalls)
            assertEquals(0, nextCalls)
            assertEquals(0, provider.inserts)
            assertEquals(second.account, store.ownerAccount)
            assertTrue(store.programs.isEmpty())
            assertTrue(publisher.readPublished()!!.isEmpty())
        } finally {
            manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    private val lists = object : ItemLists {
        override suspend fun getResumeItems(): ItemsResult<Item> {
            resumeCalls++
            return ItemsResult(resume())
        }
        override suspend fun getLibraries(): Nothing = unexpected()
        override suspend fun getUserViews(): Nothing = unexpected()
        override suspend fun getHomeLibraries(): Nothing = unexpected()
        override suspend fun getItems(parentId: ItemId?, includeTypes: List<ItemKind>?, recursive: Boolean,
            sortBy: SortBy, sortOrder: SortOrder, filters: Set<ItemFilter>, startIndex: Int?, limit: Int?): Nothing = unexpected()
        override suspend fun getItemsPage(parentId: ItemId?, includeTypes: List<ItemKind>?, recursive: Boolean,
            sortBy: SortBy, sortOrder: SortOrder, filters: Set<ItemFilter>, startIndex: Int?, limit: Int?,
            includeTotal: Boolean): Nothing = unexpected()
        override suspend fun getItemCount(parentId: ItemId?, includeTypes: List<ItemKind>?, recursive: Boolean,
            filters: Set<ItemFilter>, nameLessThan: String?): Nothing = unexpected()
        override suspend fun getFavoriteItems(): Nothing = unexpected()
        override suspend fun getSearchItems(query: String, itemKinds: List<ItemKind>?): Nothing = unexpected()
        override suspend fun getSuggestions(): Nothing = unexpected()
        override suspend fun getNextUpItems(): Nothing = unexpected()
        override suspend fun getLatestMedia(parentId: ItemId, includeItemTypes: List<ItemKind>?): Nothing = unexpected()
        override suspend fun getDownloads(): Nothing = unexpected()
    }

    private val catalog = object : ItemCatalog {
        override suspend fun getNextUp(seriesId: ItemId?): List<Episode> {
            nextCalls++
            return emptyList()
        }
        override suspend fun getItem(itemId: ItemId): Nothing = unexpected()
        override suspend fun getMovie(itemId: ItemId): Nothing = unexpected()
        override suspend fun getShow(itemId: ItemId): Nothing = unexpected()
        override suspend fun getSeason(itemId: ItemId): Nothing = unexpected()
        override suspend fun getEpisode(itemId: ItemId): Nothing = unexpected()
        override suspend fun getSeasons(seriesId: ItemId, offline: Boolean): Nothing = unexpected()
        override suspend fun getEpisodes(seriesId: ItemId, seasonId: ItemId?, fields: Set<EpisodeField>?,
            startItemId: ItemId?, limit: Int?, offline: Boolean): Nothing = unexpected()
        override suspend fun getPerson(personId: ItemId): Nothing = unexpected()
        override suspend fun getPersonItems(personIds: List<ItemId>, includeTypes: List<ItemKind>?,
            recursive: Boolean, limit: Int?): Nothing = unexpected()
        override fun seasonBackdropUrl(seasonId: ItemId): Nothing = unexpected()
    }

    private fun unexpected(): Nothing = throw AssertionError("Unexpected catalog call")

    private class TableProvider : ContentProvider() {
        private val rows = linkedMapOf<Long, ContentValues>()
        private var next = 20L
        var ignoreInsert = false
        var inserts = 0
        fun seed(id: Long, entry: WatchNextEntry) {
            rows[id] = ContentValues().apply {
                put("browsable", 1)
                put("internal_provider_id", entry.itemId)
                put("internal_provider_data", Json.encodeToString(WatchNextEntry.serializer(), entry).toByteArray())
            }
        }
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor =
            MatrixCursor(arrayOf("_id", "browsable", "internal_provider_id", "internal_provider_data")).apply {
                for ((id, values) in rows) addRow(arrayOf(id, values.getAsInteger("browsable") ?: 1,
                    values.getAsString("internal_provider_id"), values.getAsByteArray("internal_provider_data")))
            }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            if (uri == TvContractCompat.WatchNextPrograms.CONTENT_URI) {
                val count = rows.size
                rows.clear()
                return count
            }
            return if (rows.remove(uri.lastPathSegment!!.toLong()) != null) 1 else 0
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val row = rows[uri.lastPathSegment!!.toLong()] ?: return 0
            if (values != null) row.putAll(values)
            return 1
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            inserts++
            val id = next++
            if (!ignoreInsert) rows[id] = ContentValues(requireNotNull(values)).apply { put("browsable", 1) }
            return TvContractCompat.buildWatchNextProgramUri(id)
        }
    }
}
