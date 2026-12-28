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
        val envelopeKey = "pref_mdblist_api_key_encrypted_v1"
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
            val encrypted = checkNotNull(prefs.getString(envelopeKey, null))
            assertTrue(encrypted.startsWith("v1:") && !encrypted.contains(first))
            assertNull(keys().getKey(alias, null).encoded)
            assertEquals(first, open().read())
            store.replace(second)
            val rotated = checkNotNull(prefs.getString(envelopeKey, null))
            assertNotEquals(encrypted, rotated)
            assertEquals(second, open().read())
            println("PASS legacy ratings migration and encrypted replacement")
            // No downgrade to old plaintext if an envelope is invalid.
            check(prefs.edit().putString(envelopeKey, "v1:???").putString(old, first).commit())
            val invalid = open()
            rejects { invalid.read() }
            rejects { invalid.replace("third") }
            assertEquals("v1:???", prefs.getString(envelopeKey, null))
            assertEquals(first, prefs.getString(old, null))
            check(prefs.edit().putString(envelopeKey, rotated).commit())
            assertEquals(second, open().read())
            assertFalse(prefs.contains(old))
            keys().deleteEntry(alias)
            val missing = open()
            rejects { missing.read() }
            rejects { missing.replace(first) }
            assertFalse(keys().containsAlias(alias))
            assertEquals(rotated, prefs.getString(envelopeKey, null))
            missing.replace(null)
            assertFalse(prefs.contains(envelopeKey))
            missing.replace(first)
            assertEquals(first, open().read())
            println("PASS corrupt or missing key refuses fallback and explicit clear recovers")
            // Simulate a failed commit without changing the actual fixture preferences.
            val refusing = object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    lateinit var proxy: SharedPreferences.Editor
                    proxy = java.lang.reflect.Proxy.newProxyInstance(
                        SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java),
                    ) { _, method, _ ->
                        when (method.name) {
                            "remove", "putString" -> proxy
                            "commit" -> false
                            else -> error("Unexpected fixture editor call")
                        }
                    } as SharedPreferences.Editor
                    return proxy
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
