package dev.jdtech.jellyfin.database

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.application.userdata.port.SyncServer
import dev.jdtech.jellyfin.application.userdata.port.SyncUser
import dev.jdtech.jellyfin.data.di.DatabaseModule
import dev.jdtech.jellyfin.device.di.DeviceModule
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import java.security.KeyStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic-only, actual Room/AndroidKeyStore qualification in the standalone data test APK. */
@RunWith(AndroidJUnit4::class)
class StoredCredentialMigrationInstrumentedTest {
    @Test
    fun actualLegacyMigrationReopenAndMissingKeyRefusal() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        // Never operate on a product application or pre-existing database/key.
        check(context.packageName == "dev.jdtech.jellyfin.data.test")
        val file = context.getDatabasePath("servers")
        check(!file.exists() && !java.io.File(file.path + "-wal").exists() &&
            !java.io.File(file.path + "-shm").exists() && !java.io.File(file.path + "-journal").exists())
        fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "erkvision.jellyfin.access-token.v1"
        check(!keyStore().containsAlias(alias))
        val platform = DeviceModule.provideServerCredentialKeys()
        fun access() = StoredCredentialKeyAccess(platform::requireExisting, platform::provisionForEmptyOrLegacyDatabase)
        fun open() = DatabaseModule.provideServerDatabase(context, access())
        val server = "fixture-server".toServerId()
        val first = "00000000-0000-0000-0000-000000000001".toUserId()
        val second = "00000000-0000-0000-0000-000000000002".toUserId()
        val third = "00000000-0000-0000-0000-000000000003".toUserId()
        val token = "synthetic-legacy-token"
        val legacyPrefix = "erkv-jellyfin-v1:legacy"
        fun SQLiteConnection.scalar(sql: String): String? = prepare(sql).use {
            check(it.step())
            if (it.isNull(0)) null else it.getText(0)
        }
        try {
            assertTrue(runCatching { platform.requireExisting() }.isFailure)
            assertFalse(keyStore().containsAlias(alias))
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
            val schema = inst.context.assets.open("dev.jdtech.jellyfin.database.ServerDatabase/27.json")
                .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
            check(schema.getInt("version") == 27)
            AndroidSQLiteDriver().open(file.path).use { connection ->
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val e = entities.getJSONObject(i)
                    val table = e.getString("tableName")
                    connection.execSQL(e.getString("createSql").replace("\$" + "{TABLE_NAME}", table))
                    val indices = e.optJSONArray("indices")
                    if (indices != null) for (j in 0 until indices.length()) {
                        connection.execSQL(indices.getJSONObject(j).getString("createSql").replace("\$" + "{TABLE_NAME}", table))
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) connection.execSQL(setup.getString(i))
                connection.execSQL("PRAGMA user_version = 27")
                connection.execSQL("INSERT INTO servers (id,name,currentServerAddressId,currentUserId) VALUES ('fixture-server','Synthetic','fixture-address','00000000-0000-0000-0000-000000000001')")
                connection.execSQL("INSERT INTO serverAddresses (id,serverId,address) VALUES ('fixture-address','fixture-server','https://fixture.invalid')")
                connection.execSQL("INSERT INTO users (id,name,serverId,accessToken) VALUES ('00000000-0000-0000-0000-000000000001','One','fixture-server','synthetic-legacy-token'),('00000000-0000-0000-0000-000000000002','Two','fixture-server','erkv-jellyfin-v1:legacy'),('00000000-0000-0000-0000-000000000003','Three','fixture-server',NULL)")
                assertEquals("27", connection.scalar("PRAGMA user_version"))
            }
            var raw: String
            val migrated = open()
            try {
                val dao = migrated.getServerDatabaseDao()
                val store = DatabaseModule.provideRoomServerStore(dao, access())
                assertEquals(token, store.currentUser(server)?.accessToken)
                assertEquals(legacyPrefix, store.user(second)?.accessToken)
                assertNull(store.user(third)?.accessToken)
                assertEquals(token, store.observeCurrentUser(server).first()?.accessToken)
                assertEquals(token, store.serverWithAddressAndUser(server)?.user?.accessToken)
                val sync = DatabaseModule.providePendingUserDataStore(dao, access())
                assertEquals(setOf(SyncUser(first, token), SyncUser(second, legacyPrefix), SyncUser(third, null)),
                    sync.targetOf(SyncServer(server, "jellyfin"))?.users?.toSet())
                raw = checkNotNull(dao.getUser(first)?.accessToken)
                assertTrue(raw.startsWith("erkv-jellyfin-v1:"))
                assertFalse(raw == token || raw.contains(token))
                assertNull(platform.requireExisting().encoded)
                val cipher = StoredTokenCipher(platform::requireExisting)
                assertTrue(runCatching { cipher.decrypt(server, second, raw) }.isFailure)
                val corrupt = raw.dropLast(2) + "??"
                assertTrue(runCatching { cipher.decrypt(server, first, corrupt) }.isFailure)
                println("PASS actual schema migration and account-bound non-exportable key")
            } finally { migrated.close() }
            AndroidSQLiteDriver().open(file.path).use {
                assertEquals("28", it.scalar("PRAGMA user_version"))
                assertEquals(raw, it.scalar("SELECT accessToken FROM users WHERE id='00000000-0000-0000-0000-000000000001'"))
                assertEquals("3", it.scalar("SELECT count(*) FROM users"))
                assertNull(it.scalar("SELECT accessToken FROM users WHERE id='00000000-0000-0000-0000-000000000003'"))
            }
            val reopened = open()
            var replacement: String
            try {
                val dao = reopened.getServerDatabaseDao()
                val store = DatabaseModule.provideRoomServerStore(dao, access())
                assertEquals(token, store.currentUser(server)?.accessToken)
                val user = checkNotNull(store.user(first))
                store.insertUser(user.copy(accessToken = "synthetic-replacement"))
                replacement = checkNotNull(dao.getUser(first)?.accessToken)
                assertTrue(replacement.startsWith("erkv-jellyfin-v1:") && replacement != raw)
                assertEquals("synthetic-replacement", store.user(first)?.accessToken)
                println("PASS actual database reopen and encrypted replacement")
            } finally { reopened.close() }
            // Only the alias created in this fresh standalone test package is removed.
            keyStore().deleteEntry(alias)
            assertFalse(keyStore().containsAlias(alias))
            val unavailable = open()
            try {
                assertTrue(runCatching { unavailable.getServerDatabaseDao().getServers() }.isFailure)
                assertFalse(keyStore().containsAlias(alias))
            } finally { unavailable.close() }
            AndroidSQLiteDriver().open(file.path).use {
                assertEquals("28", it.scalar("PRAGMA user_version"))
                assertEquals(replacement, it.scalar("SELECT accessToken FROM users WHERE id='00000000-0000-0000-0000-000000000001'"))
                assertEquals("3", it.scalar("SELECT count(*) FROM users"))
            }
            println("PASS missing key refuses reopen without recreation or data loss")
        } finally {
            context.deleteDatabase("servers")
            if (keyStore().containsAlias(alias)) keyStore().deleteEntry(alias)
        }
    }
}
