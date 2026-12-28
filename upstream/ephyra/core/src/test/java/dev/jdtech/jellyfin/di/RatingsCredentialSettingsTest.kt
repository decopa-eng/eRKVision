package dev.jdtech.jellyfin.di

import android.content.SharedPreferences
import dev.jdtech.jellyfin.application.ratings.port.RatingsCredentialStore
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class RatingsCredentialSettingsTest {
    private val prefs = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, args ->
        check(method.name == "getBoolean" && args!![0] == "pref_external_ratings")
        true
    } as SharedPreferences

    @Test
    fun `ratings adapter reads only admitted credential from the port`() {
        var key: String? = "synthetic"
        val store = object : RatingsCredentialStore {
            override fun read() = key
            override fun replace(value: String?) { key = value }
        }
        val settings = AppPreferencesExternalRatingsSettings(AppPreferences(prefs), store)
        assertTrue(settings.enabled)
        assertEquals("synthetic", settings.apiKey)
        store.replace(null)
        assertNull(settings.apiKey)
    }

    @Test
    fun `ratings adapter with unavailable storage exposes no key`() {
        val store = object : RatingsCredentialStore {
            override fun read(): String? = error("synthetic storage failure")
            override fun replace(value: String?) = error("synthetic storage failure")
        }
        val settings = AppPreferencesExternalRatingsSettings(AppPreferences(prefs), store)
        assertTrue(settings.enabled)
        assertNull(settings.apiKey)
    }
}
