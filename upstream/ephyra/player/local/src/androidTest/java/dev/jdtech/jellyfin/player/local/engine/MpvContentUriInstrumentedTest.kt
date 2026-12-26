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

    private companion object { const val TAG = "eRKVISION.MpvContent" }
}
