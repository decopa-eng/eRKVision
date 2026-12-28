package dev.jdtech.jellyfin.di

import android.app.Application
import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.jdtech.jellyfin.core.session.FakeServerSession
import dev.jdtech.jellyfin.core.session.FakeServerSession.Use
import dev.jdtech.jellyfin.application.server.port.StoredServers
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.server.model.ServerWithAddressAndUser
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toServerAddressId
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.models.ServerAddressEntity
import dev.jdtech.jellyfin.models.ServerEntity
import dev.jdtech.jellyfin.domain.server.model.User
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

/** The old preference token must never be restored or written back after schema 28. */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class SavedSessionRestorerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val room =
        Room.inMemoryDatabaseBuilder(context, ServerDatabase::class.java)
            .setDriver(AndroidSQLiteDriver())
            .build()
    private val database: ServerDatabaseDao = room.getServerDatabaseDao()
    private val preferences =
        AppPreferences(context.getSharedPreferences("session-restorer", Context.MODE_PRIVATE))
    private val session = FakeServerSession()
    private val store = testServerStore(database)
    private val restorer = SavedSessionRestorer(preferences, store)

    @AfterEach fun close() = room.close()

    private fun storeServer(token: String = TOKEN, type: String = "jellyfin") = runBlocking {
        database.insertServer(
            ServerEntity(
                id = SERVER.toServerId(),
                name = "Home",
                currentServerAddressId = ADDRESS_ID,
                currentUserId = USER_ID,
                type = type,
            ),
        )
        database.insertServerAddress(ServerAddressEntity(ADDRESS_ID, SERVER.toServerId(), ADDRESS))
        store.insertUser(
            User(
                id = USER_ID,
                name = "User",
                serverId = SERVER.toServerId(),
                accessToken = token,
            ),
        )
        preferences.setValue(preferences.currentServer, SERVER)
    }

    /** Waits for the mirror, which runs on its own scope. */
    private fun eventually(check: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!check()) {
            check(System.currentTimeMillis() < until) { "Timed out" }
            Thread.sleep(10)
        }
    }

    private fun legacyCopy(token: String) {
        preferences.sharedPreferences.edit().putString("pref_session_access_token", token).commit()
    }

    private fun assertNoLegacyToken() {
        assertTrue(!preferences.sharedPreferences.contains("pref_session_access_token"))
    }

    @Test
    fun `authoritative Room session replaces a stale plaintext preference before return`() {
        storeServer(token = "new-token")
        preferences.saveApiSession(ApiSession(SERVER.toServerId(), ADDRESS, TOKEN, USER_ID))
        legacyCopy(TOKEN)
        restorer.restore(session.active)
        assertEquals(listOf(Use(ADDRESS, "new-token", USER_ID)), session.uses.toList())
        assertEquals(ApiSession(SERVER.toServerId(), ADDRESS, null, USER_ID), preferences.savedApiSession())
        assertNoLegacyToken()
        Thread.sleep(200)
        assertEquals(1, session.uses.size)
        assertNoLegacyToken()
    }

    @Test
    fun `without metadata Room still restores the session before return`() {
        storeServer()
        restorer.restore(session.active)
        assertEquals(listOf(Use(ADDRESS, TOKEN, USER_ID)), session.uses.toList())
        assertEquals(ApiSession(SERVER.toServerId(), ADDRESS, null, USER_ID), preferences.savedApiSession())
        assertNoLegacyToken()
    }

    @Test
    fun `metadata for another server is replaced without copying its credential`() {
        storeServer()
        preferences.saveApiSession(ApiSession("other".toServerId(), "http://other", "old", null))
        legacyCopy("old")
        restorer.restore(session.active)
        assertEquals(listOf(Use(ADDRESS, TOKEN, USER_ID)), session.uses.toList())
        assertEquals(SERVER, preferences.savedApiSession()?.serverId?.asString())
        assertNoLegacyToken()
    }

    @Test
    fun `database failure never authenticates with the legacy preference token`() {
        storeServer()
        preferences.saveApiSession(ApiSession(SERVER.toServerId(), ADDRESS, TOKEN, USER_ID))
        legacyCopy(TOKEN)
        val unavailable = object : StoredServers by store {
            override suspend fun serverWithAddressAndUser(id: ServerId): ServerWithAddressAndUser? =
                error("synthetic storage failure")
        }
        SavedSessionRestorer(preferences, unavailable).restore(session.active)
        assertTrue(session.uses.isEmpty())
        assertNull(session.active.value.accessToken)
        assertNoLegacyToken()
    }

    @Test
    fun `no current server clears metadata and the obsolete token`() {
        preferences.saveApiSession(ApiSession(SERVER.toServerId(), ADDRESS, TOKEN, USER_ID))
        legacyCopy(TOKEN)
        restorer.restore(session.active)
        assertNull(preferences.savedApiSession())
        assertTrue(session.uses.isEmpty())
        assertNull(session.active.value.type)
        assertNoLegacyToken()
    }

    @Test
    fun `server type is restored from Room not stale metadata`() {
        storeServer(type = "emby")
        preferences.saveApiSession(ApiSession(SERVER.toServerId(), ADDRESS, TOKEN, USER_ID, "jellyfin"))
        restorer.restore(session.active)
        assertEquals("emby", session.active.value.type)
        assertEquals("emby", preferences.savedApiSession()?.serverType)
        assertNoLegacyToken()
    }

    @Test
    fun `first Room observation corrects a changed token without persisting it`() {
        storeServer()
        session.afterUse = {
            if (session.uses.size == 1) runBlocking {
                store.insertUser(checkNotNull(store.user(USER_ID)).copy(accessToken = "new-token"))
            }
        }
        restorer.restore(session.active)
        eventually { session.uses.size == 2 }
        assertEquals(Use(ADDRESS, "new-token", USER_ID), session.uses[1])
        assertNull(preferences.savedApiSession()?.accessToken)
        assertNoLegacyToken()
    }

    @Test
    fun `first observation does not overwrite a concurrent active session switch`() {
        storeServer()
        session.afterUse = {
            if (session.uses.size == 1) {
                runBlocking {
                    store.insertUser(checkNotNull(store.user(USER_ID)).copy(accessToken = "new-token"))
                    val newAddress = "00000000-0000-0000-0000-0000000000ae".toServerAddressId()
                    database.insertServerAddress(ServerAddressEntity(newAddress, SERVER.toServerId(), "http://127.0.0.1:8097"))
                    database.updateServerCurrentAddress(SERVER.toServerId(), newAddress)
                }
                session.accessToken = "switched"
            }
        }
        restorer.restore(session.active)
        // The observed metadata proves the first Room observation finished.
        eventually { preferences.savedApiSession()?.baseUrl == "http://127.0.0.1:8097" }
        assertEquals("switched", session.accessToken)
        assertNull(preferences.savedApiSession()?.accessToken)
        assertNoLegacyToken()
    }

    private companion object {
        const val SERVER = "server"
        const val ADDRESS = "http://127.0.0.1:8096"
        const val TOKEN = "token"
        val ADDRESS_ID = "00000000-0000-0000-0000-0000000000ad".toServerAddressId()
        val USER_ID: UserId = "00000000-0000-0000-0000-000000000001".toUserId()
    }
}
