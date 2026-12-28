package dev.jdtech.jellyfin.player.local.engine

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.domain.playback.port.DeviceCodecs
import dev.jdtech.jellyfin.domain.playback.rule.normalizeLanguage
import dev.jdtech.jellyfin.player.local.engine.exo.ExoEngine
import dev.jdtech.jellyfin.player.local.engine.mpv.MpvEngine
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Persisted settings -> actual production engine factories, without repeating playback tests. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class EngineLanguagePreferencesInstrumentedTest {
    @Test
    fun persistedLanguageSettingsReachBothFactories() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as Application
        val name = "ci-engine-language-" + UUID.randomUUID()
        val store = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val prefs = AppPreferences(store)
        // No surface, media, server, or real user preference file involved.
        prefs.setValue(prefs.playerMpvVo, "null")
        prefs.setValue(prefs.playerMpvHwdec, "no")
        prefs.setValue(prefs.playerMpvAo, "audiotrack")
        val client = OkHttpClient()
        fun checkFactories(audio: List<String>, text: List<String>, marker: String) {
            val restored = AppPreferences(app.getSharedPreferences(name, Context.MODE_PRIVATE))
            val factories = listOf(ExoEngine(app, restored, DeviceCodecs.NONE), MpvEngine(app, restored))
            for (factory in factories) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                inst.runOnMainSync {
                    var engine: EnginePlayer? = null
                    try {
                        engine = factory.create(
                            PlayerEngineConfig(client, { 0L }, { 0L }, { 0L }, scope,
                                deferInitialAudioFocus = true),
                        )
                        val parameters = requireNotNull(engine).player.trackSelectionParameters
                        assertEquals(audio, parameters.preferredAudioLanguages.mapNotNull(::normalizeLanguage))
                        assertEquals(text, parameters.preferredTextLanguages.mapNotNull(::normalizeLanguage))
                        // Original-language or unset preferences must not leave any stale raw tag.
                        if (audio.isEmpty()) assertTrue(parameters.preferredAudioLanguages.isEmpty())
                        if (text.isEmpty()) assertTrue(parameters.preferredTextLanguages.isEmpty())
                    } finally {
                        scope.cancel()
                        engine?.player?.release()
                    }
                }
                Log.i(TAG, "PASS ${factory.id} $marker")
            }
        }
        try {
            prefs.setValue(prefs.preferredAudioLanguage, "tr-TR")
            prefs.setValue(prefs.preferredSubtitleLanguage, "tur")
            assertEquals("tr-TR", store.getString("pref_audio_language", null))
            assertEquals("tur", store.getString("pref_subtitle_language", null))
            checkFactories(listOf("tur"), listOf("tur"), "persisted Turkish audio and text")
            prefs.setValue(prefs.preferredAudioLanguage, AppPreferences.ORIGINAL_LANGUAGE)
            prefs.setValue(prefs.preferredSubtitleLanguage, "eng")
            checkFactories(emptyList(), listOf("eng"), "original audio and changed English text")
            prefs.setValue(prefs.preferredAudioLanguage, null)
            prefs.setValue(prefs.preferredSubtitleLanguage, null)
            checkFactories(emptyList(), emptyList(), "cleared preferences on new engine")
            assertTrue(!store.contains("pref_audio_language") && !store.contains("pref_subtitle_language"))
        } finally {
            store.edit().clear().commit()
            app.deleteSharedPreferences(name)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private companion object { const val TAG = "eRKVISION.EngineLanguage" }
}
