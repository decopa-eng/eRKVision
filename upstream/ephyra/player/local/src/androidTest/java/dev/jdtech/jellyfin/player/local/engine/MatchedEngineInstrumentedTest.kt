package dev.jdtech.jellyfin.player.local.engine

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

/** Matched local SDR fixture only. PixelCopy samples actual SurfaceView pixels,
 * not first-frame callback timing, physical display quality or dropped frames.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MatchedEngineInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }
    private fun await(label: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            var ok = false
            main { ok = predicate() }
            if (ok) return
            Thread.sleep(50)
        }
        error("Timeout: $label")
    }

    private fun pixels(surface: SurfaceView, handler: Handler): Boolean {
        val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        try {
            val done = CountDownLatch(1)
            var result = PixelCopy.ERROR_UNKNOWN
            PixelCopy.request(surface, bitmap, { result = it; done.countDown() }, handler)
            if (!done.await(2, TimeUnit.SECONDS) || result != PixelCopy.SUCCESS) return false
            val colors = mutableSetOf<Int>()
            var colored = 0
            for (y in 8 until 82 step 8) for (x in 8 until 152 step 8) {
                val c = bitmap.getPixel(x, y)
                val channels = listOf(Color.red(c), Color.green(c), Color.blue(c))
                if (channels.max() - channels.min() >= 40) colored++
                colors.add(c and 0x00f0f0f0)
            }
            return colored >= 12 && colors.size >= 6
        } finally {
            // On timeout the asynchronous PixelCopy might still own the bitmap.
            // Do not recycle it; it remains reachable by the request until completion.
        }
    }

    private fun awaitPixels(surface: SurfaceView, handler: Handler): Long {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < 15_000) {
            if (pixels(surface, handler)) return SystemClock.elapsedRealtime()
            Thread.sleep(100)
        }
        error("No colored synthetic frame observed in SurfaceView")
    }

    @Test fun actualMatchedAvcSurfacePlayback() =
        matchedPlayback("matched-avc", collectDecoderErrors = false)

    @Test fun actualMatchedMain10SurfacePlayback() =
        matchedPlayback("matched-main10", collectDecoderErrors = true)

    private fun matchedPlayback(itemId: String, collectDecoderErrors: Boolean) {
        val file = File.createTempFile("matched-engine-", ".mp4", inst.targetContext.cacheDir)
        val worker = HandlerThread("matched-pixelcopy").apply { start() }
        var activity: DisplayFixtureActivity? = null
        val failures = mutableListOf<String>()
        try {
            inst.context.assets.open("$itemId.mp4").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val window = inst.startActivitySync(Intent(inst.targetContext, DisplayFixtureActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DisplayFixtureActivity
            activity = window
            await("resumed activity") { window.lifecycle.currentState == Lifecycle.State.RESUMED }
            for (trial in 1..3) {
                // Alternate order to reduce systematic warmup bias.
                val roles = if (trial % 2 == 1) listOf("exo", "mpv") else listOf("mpv", "exo")
                for (role in roles) {
                    var player: Player? = null
                    var stage = "setup"
                    try {
                        lateinit var view: SurfaceView
                        val startMs = if (trial == 1) 0L else 4000L
                        val handler = Handler(worker.looper)
                        main {
                            view = SurfaceView(window)
                            player = if (role == "exo") {
                                ExoPlayer.Builder(window).build().apply {
                                    setAudioAttributes(AudioAttributes.DEFAULT, false)
                                }
                            } else {
                                MPVPlayer.Builder(window)
                                    .setAudioAttributes(AudioAttributes.DEFAULT, false)
                                    .setVideoOutput("gpu-next").setAudioOutput("audiotrack")
                                    .setHwDec("mediacodec").build()
                            }
                            player!!.setVideoSurfaceView(view)
                            window.setContentView(view)
                        }
                        val engine = requireNotNull(player)
                        await("surface") { view.holder.surface.isValid && view.width > 0 && view.height > 0 }
                        val cpu0 = Process.getElapsedCpuTime()
                        val t0 = SystemClock.elapsedRealtime()
                        stage = "ready"
                        main {
                            engine.setMediaItem(MediaItem.Builder().setMediaId(itemId)
                                .setUri(Uri.fromFile(file)).build(), startMs)
                            engine.playWhenReady = false
                            engine.prepare()
                        }
                        await("ready $role") {
                            check(engine.playerError == null) { "player error " + engine.playerError?.errorCode }
                            engine.playbackState == Player.STATE_READY &&
                                engine.currentMediaItem?.mediaId == itemId && !engine.playWhenReady &&
                                kotlin.math.abs(engine.currentPosition - startMs) <= 1000
                        }
                        stage = "render_and_seek"
                        val readyMs = SystemClock.elapsedRealtime() - t0
                        main { engine.play() }
                        val pixelsMs = awaitPixels(view, handler) - t0
                        await("natural advance $role") {
                            check(engine.playerError == null)
                            engine.isPlaying && engine.currentPosition >= startMs + 3000
                        }
                        var paused = 0L
                        main { engine.pause(); paused = engine.currentPosition }
                        Thread.sleep(400)
                        main {
                            check(!engine.playWhenReady && !engine.isPlaying)
                            check(kotlin.math.abs(engine.currentPosition - paused) <= 250)
                            engine.seekTo(12_000L)
                        }
                        await("seek while paused $role") {
                            check(engine.playerError == null)
                            engine.playbackState == Player.STATE_READY &&
                                !engine.playWhenReady && kotlin.math.abs(engine.currentPosition - 12_000L) <= 1000
                        }
                        main { engine.play() }
                        await("seek resume $role") {
                            check(engine.playerError == null)
                            engine.isPlaying && engine.currentPosition >= 14_000L &&
                                engine.currentMediaItem?.mediaId == itemId
                        }
                        awaitPixels(view, handler)
                        val wall = SystemClock.elapsedRealtime() - t0
                        val cpu = Process.getElapsedCpuTime() - cpu0
                        val pss = Debug.getPss()
                        main { engine.stop() }
                        await("stop $role") { engine.playbackState == Player.STATE_IDLE }
                        Log.i(TAG, "PASS trial=$trial engine=$role start_ms=$startMs ready_ms=$readyMs pixels_observed_ms=$pixelsMs wall_ms=$wall process_cpu_ms=$cpu process_pss_kib=$pss")
                    } catch (e: Exception) {
                        var playbackError: androidx.media3.common.PlaybackException? = null
                        main { playbackError = player?.playerError }
                        val actualError = playbackError
                        // Only an actual player-reported error during preparation is a
                        // collected capability outcome. A timeout, pixel/seek failure or
                        // fixture/lifecycle failure is not evidence of decoder incompatibility.
                        if (collectDecoderErrors && stage == "ready" && actualError != null) {
                            Log.e(TAG, "OBSERVED_ERROR trial=$trial engine=$role stage=$stage code=${actualError.errorCode}", actualError)
                        } else {
                            failures.add("$trial:$role")
                            Log.e(TAG, "FAIL trial=$trial engine=$role stage=$stage type=${e.javaClass.simpleName} message=${e.message?.take(160)}")
                        }
                    } finally {
                        main {
                            player?.release()
                            window.setContentView(android.view.View(window))
                        }
                        Thread.sleep(250)
                    }
                }
            }
            check(failures.isEmpty()) { "Matched trials failed: $failures" }
        } finally {
            main { activity?.finish() }
            worker.quitSafely()
            worker.join(5000)
            file.delete()
        }
    }

    private companion object { const val TAG = "eRKVISION.MatchedEngine" }
}
