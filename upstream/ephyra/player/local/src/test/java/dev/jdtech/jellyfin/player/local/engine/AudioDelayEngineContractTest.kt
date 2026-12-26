package dev.jdtech.jellyfin.player.local.engine

import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class AudioDelayEngineContractTest {
    private fun config(processing: SessionAudioProcessing = SessionAudioProcessing.PRESERVE_OUTPUT) =
        PlayerEngineConfig(OkHttpClient(), { 0L }, { 0L }, { 0L }, CoroutineScope(Job()), processing)

    @Test fun defaultsDoNotEnableAudioDelay() {
        assertEquals(SessionAudioDelayPreview.DISABLED, config().audioDelayPreview)
        for (processing in SessionAudioProcessing.entries) {
            assertEquals(SessionAudioDelayPreview.DISABLED, config(processing).audioDelayPreview)
        }
    }

    @Test fun optInCannotCombineWithPcmEnhancement() {
        for (mode in SessionAudioDelayPreview.entries.filter { it != SessionAudioDelayPreview.DISABLED }) {
            assertEquals(mode, config().copy(audioDelayPreview = mode).audioDelayPreview)
            for (processing in listOf(SessionAudioProcessing.PCM_NIGHT, SessionAudioProcessing.PCM_CENTRE)) {
                assertFailsWith<IllegalArgumentException> { config(processing).copy(audioDelayPreview = mode) }
            }
        }
    }

    @Test fun unsupportedEngineRejectsWithoutCallbackOrPlayerAccess() {
        val engine = object : EnginePlayer {
            override val player: Player get() = error("No player access permitted")
            override fun setSubtitleDelayMs(delayMs: Int) = error("Not a subtitle operation")
        }
        var calls = 0
        assertFalse(engine.requestAudioDelayPreview("item", 350) { calls++ })
        assertEquals(0, calls)
    }
}
