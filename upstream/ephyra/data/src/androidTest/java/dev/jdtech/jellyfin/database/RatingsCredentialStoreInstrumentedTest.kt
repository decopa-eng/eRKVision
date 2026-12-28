package dev.jdtech.jellyfin.database

import android.content.Context
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.device.di.DeviceModule
import java.security.KeyStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only synthetic credentials in a disposable standalone test package. */
@RunWith(AndroidJUnit4::class)
class RatingsCredentialStoreInstrumentedTest {
    @Test
    fun actualLegacyMigrationRotationAndFailureBoundaries() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.jdtech.jellyfin.data.test")
        val prefs = context.getSharedPreferences("ratings-credential-fixture", Context.MODE_PRIVATE)
        val old = "pref_mdblist_api_key"
        val sealed = "pref_mdblist_api_key_encrypted_v1"
        val alias = "erkvision.ratings.api-key.v1"
        val first = "v1:synthetic-legacy"
        val second = "synthetic-replacement"
        fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        fun open() = DeviceModule.provideRatingsCredentialStore(prefs)
        fun rejects(block: () -> Unit) {
            val failure = runCatching { block() }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals("Ratings credential storage unavailable or invalid", failure!!.message)
            assertNull(failure.cause)
        }
        check(prefs.all.isEmpty() && !keys().containsAlias(alias))
        try {
            assertNull(open().read())
            assertFalse(keys().containsAlias(alias))
            check(prefs.edit().putString(old, first).commit())
            val store = open()
            assertEquals(first, store.read())
            assertFalse(prefs.contains(old))
            val encrypted = checkNotNull(prefs.getString(sealed, null))
            assertTrue(encrypted.startsWith("v1:") && !encrypted.contains(first))
            assertNull(keys().getKey(alias, null).encoded)
            assertEquals(first, open().read())
            store.replace(second)
            val rotated = checkNotNull(prefs.getString(sealed, null))
            assertNotEquals(encrypted, rotated)
            assertEquals(second, open().read())
            println("PASS legacy ratings migration and encrypted replacement")
            // No downgrade to old plaintext if an envelope is invalid.
            check(prefs.edit().putString(sealed, "v1:???").putString(old, first).commit())
            val invalid = open()
            rejects { invalid.read() }
            rejects { invalid.replace("third") }
            assertEquals("v1:???", prefs.getString(sealed, null))
            assertEquals(first, prefs.getString(old, null))
            check(prefs.edit().putString(sealed, rotated).commit())
            assertEquals(second, open().read())
            assertFalse(prefs.contains(old))
            keys().deleteEntry(alias)
            val missing = open()
            rejects { missing.read() }
            rejects { missing.replace(first) }
            assertFalse(keys().containsAlias(alias))
            assertEquals(rotated, prefs.getString(sealed, null))
            missing.replace(null)
            assertFalse(prefs.contains(sealed))
            missing.replace(first)
            assertEquals(first, open().read())
            println("PASS corrupt or missing key refuses fallback and explicit clear recovers")
            // Simulate a failed commit without changing the actual fixture preferences.
            val refusing = object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun remove(key: String?): SharedPreferences.Editor {
                            editor.remove(key)
                            return this
                        }
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }
                        override fun commit(): Boolean = false
                    }
                }
            }
            val failing = DeviceModule.provideRatingsCredentialStore(refusing)
            assertEquals(first, failing.read())
            rejects { failing.replace(second) }
            rejects { failing.read() }
            assertEquals(first, open().read())
            println("PASS failed persistence prevents further credential use")
        } finally {
            check(prefs.edit().clear().commit())
            if (keys().containsAlias(alias)) keys().deleteEntry(alias)
        }
    }
}
