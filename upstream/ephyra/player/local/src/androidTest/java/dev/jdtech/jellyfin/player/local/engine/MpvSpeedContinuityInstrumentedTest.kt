package dev.jdtech.jellyfin.player.local.engine

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/** Actual native property observations through the production adapter; null A/V outputs. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MpvSpeedContinuityInstrumentedTest {
    @Test fun speedSurvivesItemChangeAndExplicitReset(): Unit = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val first = File.createTempFile("speed-first-", ".wav", inst.targetContext.cacheDir)
        val second = File.createTempFile("speed-second-", ".wav", inst.targetContext.cacheDir)
        var player: MPVPlayer? = null
        val observations = mutableListOf<Float>()
        try {
            // Ten seconds of deterministic, silent mono PCM, no network or external media.
            val samples = 80_000
            val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()).putInt(36 + samples * 2)
            header.put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            header.putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            header.put("data".toByteArray()).putInt(samples * 2)
            first.outputStream().use { out ->
                out.write(header.array())
                out.write(ByteArray(samples * 2))
            }
            first.copyTo(second, overwrite = true)
            inst.runOnMainSync {
                player = MPVPlayer.Builder(inst.targetContext)
                    .setAudioAttributes(AudioAttributes.DEFAULT, false)
                    .setAudioOutput("null").setVideoOutput("null").setHwDec("no")
                    .build().apply {
                        addListener(object : Player.Listener {
                            override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
                                observations.add(parameters.speed)
                            }
                        })
                        setMediaItems(mutableListOf(
                            MediaItem.Builder().setMediaId("first").setUri(Uri.fromFile(first)).build(),
                            MediaItem.Builder().setMediaId("second").setUri(Uri.fromFile(second)).build(),
                        ), true)
                        playWhenReady = false
                        prepare()
                    }
            }
            val engine = requireNotNull(player)
            suspend fun await(stage: String, predicate: () -> Boolean) = withTimeout(30_000L) {
                while (true) {
                    var passed = false
                    inst.runOnMainSync {
                        check(engine.playerError == null) { "$stage: "+engine.playerError }
                        passed = predicate()
                    }
                    if (passed) break
                    delay(100)
                }
                android.util.Log.i("eRKVISION.MpvSpeed", "PASS stage=$stage")
            }
            await("first_ready") {
                engine.playbackState == Player.STATE_READY && engine.currentMediaItem?.mediaId == "first"
            }
            inst.runOnMainSync { engine.setPlaybackSpeed(1.5f) }
            await("observed_1_5") { engine.playbackParameters.speed == 1.5f && observations.lastOrNull() == 1.5f }
            inst.runOnMainSync { engine.seekTo(1, 0L) }
            await("second_retains_speed") {
                engine.playbackState == Player.STATE_READY && engine.currentMediaItem?.mediaId == "second" &&
                    engine.playbackParameters.speed == 1.5f
            }
            inst.runOnMainSync { observations.clear(); engine.setPlaybackSpeed(1f) }
            await("observed_reset_1") { engine.playbackParameters.speed == 1f && observations.lastOrNull() == 1f }
            inst.runOnMainSync {
                observations.clear()
                engine.setPlaybackSpeed(2f)
                engine.setPlaybackSpeed(1f)
            }
            // Allow the asynchronous native queue to settle, then demand final native observation.
            await("rapid_reset_observed") {
                engine.playbackParameters.speed == 1f && observations.lastOrNull() == 1f
            }
            delay(500)
            inst.runOnMainSync { check(engine.playbackParameters.speed == 1f) }
        } finally {
            try { inst.runOnMainSync { player?.release() } }
            finally { first.delete(); second.delete() }
        }
    }
}
