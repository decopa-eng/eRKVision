package dev.jdtech.jellyfin.player.local.engine

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Test
import org.junit.runner.RunWith

/** Feasibility probe, not a picker, grant, rendered video or physical timing qualification. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MpvContentUriInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }

    private fun digest(input: InputStream): String = input.use {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val n = it.read(buffer)
            if (n < 0) break
            hash.update(buffer, 0, n)
        }
        hash.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
    }

    private data class Observation(val outcome: String, val position: Long, val error: Int)

    private fun observe(engine: MPVPlayer, id: String): Observation {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        var last = Observation("TIMEOUT", 0, 0)
        var firstReadyPosition: Long? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            main {
                val error = engine.playerError
                val position = engine.currentPosition
                last = Observation("TIMEOUT", position, 0)
                if (error != null) {
                    last = Observation("PLAYER_ERROR", position, error.errorCode)
                } else if (engine.currentMediaItem?.mediaId == id &&
                    engine.playbackState == Player.STATE_READY && engine.isPlaying) {
                    val first = firstReadyPosition
                    if (first == null) firstReadyPosition = position
                    else if (position >= first + 1000L && position >= 1000L) {
                        last = Observation("ADVANCING", position, 0)
                    }
                }
            }
            if (last.outcome != "TIMEOUT") return last
            Thread.sleep(100)
        }
        return last
    }

    @Test fun actualContentProtocolFeasibilityAndFailClosedOffset() {
        val context = inst.targetContext
        val file = File(context.cacheDir, MpvContentFixtureProvider.FILE_NAME)
        val uri = MpvContentFixtureProvider.URI
        val callbacks = AtomicInteger()
        var player: MPVPlayer? = null
        try {
            context.assets.open("mpv-delay.mp4").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val expected = digest(file.inputStream())
            val resolver = context.contentResolver
            check(resolver.getType(uri) == "video/mp4")
            MpvContentFixtureProvider.opens.set(0)
            check(digest(requireNotNull(resolver.openInputStream(uri))) == expected)
            check(MpvContentFixtureProvider.opens.get() > 0)
            Log.i(TAG, "PASS provider control sha256=$expected")
            main {
                player = MPVPlayer(context, handleAudioFocus = false, videoOutput = "null",
                    audioOutput = "audiotrack", hwDec = "no", enableAudioDelayPreview = true)
            }
            val engine = requireNotNull(player)
            fun load(source: Uri, id: String) {
                main {
                    engine.setMediaItem(MediaItem.Builder().setUri(source).setMediaId(id).build())
                    engine.playWhenReady = true
                    engine.prepare()
                }
            }
            load(Uri.fromFile(file), "file-control")
            val control = observe(engine, "file-control")
            check(control.outcome == "ADVANCING") { "File control failed: ${control.outcome} ${control.error}" }
            Log.i(TAG, "PASS file control advancing")
            main {
                engine.stop()
                check(engine.playbackState == Player.STATE_IDLE)
            }
            MpvContentFixtureProvider.opens.set(0)
            load(uri, "content-probe")
            val content = observe(engine, "content-probe")
            val opened = MpvContentFixtureProvider.opens.get()
            main {
                // Existing file-only contract must not widen even if the protocol works.
                check(!engine.requestAudioDelayPreview("content-probe", 300) { callbacks.incrementAndGet() })
            }
            Thread.sleep(750)
            check(callbacks.get() == 0)
            Log.i(TAG, "PASS content offset rejected")
            Log.i(TAG, "CONTENT_PROBE outcome=${content.outcome} opens=$opened position=${content.position} error=${content.error}")
        } finally {
            main { player?.release() }
            file.delete()
        }
    }

    private data class OffsetResult(val value: Int?)

    @Test fun actualOptInContentOffsetReadbackAndReset() {
        val context = inst.targetContext
        val file = File(context.cacheDir, MpvContentFixtureProvider.FILE_NAME)
        val uri = MpvContentFixtureProvider.URI
        var player: MPVPlayer? = null
        val results = LinkedBlockingQueue<OffsetResult>()
        try {
            context.assets.open("mpv-delay.mp4").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val expected = digest(file.inputStream())
            check(digest(requireNotNull(context.contentResolver.openInputStream(uri))) == expected)
            Log.i(TAG, "PASS opt-in provider control sha256=$expected")
            MpvContentFixtureProvider.opens.set(0)
            main {
                player = MPVPlayer(context, handleAudioFocus = false, videoOutput = "null",
                    audioOutput = "audiotrack", hwDec = "no", enableAudioDelayPreview = true,
                    enableContentAudioDelayPreview = true)
            }
            val engine = requireNotNull(player)
            main {
                engine.setMediaItem(MediaItem.Builder().setUri(uri).setMediaId("content-offset").build())
                engine.playWhenReady = true
                engine.prepare()
            }
            check(observe(engine, "content-offset").outcome == "ADVANCING")
            check(MpvContentFixtureProvider.opens.get() > 0)
            main { engine.pause() }

            fun verify(stage: String, expectedMs: Int) {
                val deadline = SystemClock.elapsedRealtime() + 10_000
                var actual: Double? = null
                do {
                    main { actual = engine.readAudioDelayPreviewMs() }
                    if (actual?.let { abs(it - expectedMs) < 0.5 } == true) {
                        Log.i(TAG, "PASS content_stage=$stage expected=$expectedMs readback=$actual")
                        return
                    }
                    Thread.sleep(100)
                } while (SystemClock.elapsedRealtime() < deadline)
                error("Readback failed at $stage")
            }

            fun request(ms: Int) {
                check(results.isEmpty())
                main { check(engine.requestAudioDelayPreview("content-offset", ms) { results.add(OffsetResult(it)) }) }
                check(requireNotNull(results.poll(15, TimeUnit.SECONDS)).value == ms)
            }

            verify("initial", 0)
            request(350)
            verify("positive", 350)
            request(-250)
            verify("negative", -250)
            main {
                check(!engine.requestAudioDelayPreview("foreign", 100) { error("Wrong ID accepted") })
                check(!engine.requestAudioDelayPreview("content-offset", 1001) { error("Wrong range accepted") })
                engine.seekTo(5000)
            }
            val seekDeadline = SystemClock.elapsedRealtime() + 15_000
            var reached = false
            while (!reached && SystemClock.elapsedRealtime() < seekDeadline) {
                main {
                    check(engine.playerError == null)
                    reached = engine.playbackState == Player.STATE_READY &&
                        abs(engine.currentPosition - 5000L) <= 700L
                }
                if (!reached) Thread.sleep(100)
            }
            check(reached)
            verify("seek_retained", -250)
            main {
                check(engine.requestAudioDelayPreview("content-offset", 900) { results.add(OffsetResult(it)) })
                engine.stop()
                check(!engine.requestAudioDelayPreview("content-offset", 100) { error("Stopped accepted") })
            }
            verify("stop_zero", 0)
            check(results.poll(750, TimeUnit.MILLISECONDS) == null)
            main {
                engine.release()
                player = null
                check(engine.readAudioDelayPreviewMs() == null)
                check(!engine.requestAudioDelayPreview("content-offset", 100) { error("Released accepted") })
            }
            Log.i(TAG, "PASS content opt-in seek stop release and stale callback")
        } finally {
            main { player?.release() }
            file.delete()
        }
    }

    private companion object { const val TAG = "eRKVISION.MpvContent" }
}
