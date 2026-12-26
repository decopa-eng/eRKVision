package dev.jdtech.jellyfin.core.presentation.household

import android.graphics.ImageFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class LocalFirstFrameWaitInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    @Test fun actualPlayerInactiveBudgetAndRenderedFrame(): Unit = runBlocking {
        withTimeout(45_000L) {
            val file = File.createTempFile("first-frame-", ".mp4", inst.targetContext.cacheDir)
            val drain = HandlerThread("first-frame-drain").apply { start() }
            val images = AtomicInteger()
            var reader: ImageReader? = null
            try {
                inst.context.assets.open("local-two-video.mp4").use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                val sink = ImageReader.newInstance(1280, 720, ImageFormat.PRIVATE, 4)
                reader = sink
                sink.setOnImageAvailableListener({ source ->
                    source.acquireLatestImage()?.use { images.incrementAndGet() }
                }, Handler(drain.looper))
                withContext(Dispatchers.Main.immediate) {
                    val owner = object : LifecycleOwner {
                        override val lifecycle = LifecycleRegistry(this)
                    }
                    val engine = ExoPlayer.Builder(inst.targetContext).build()
                    var state = LocalRenderState.AWAITING
                    val renderListener = object : Player.Listener {
                        override fun onRenderedFirstFrame() { state = state.firstFrame() }
                        override fun onPlayerError(error: PlaybackException) {
                            state = state.fail(LocalRenderFailure.PLAYER_ERROR)
                        }
                    }
                    engine.addListener(renderListener)
                    try {
                        owner.lifecycle.currentState = Lifecycle.State.CREATED
                        engine.play()
                        // No media is set: actual player cannot produce a frame.
                        val timeout = async { awaitLocalFirstFrame(engine, owner.lifecycle, 1000) { state } }
                        try {
                            delay(1400)
                            check(!timeout.isCompleted && engine.playWhenReady)
                            owner.lifecycle.currentState = Lifecycle.State.STARTED
                            engine.pause()
                            delay(1400)
                            check(!timeout.isCompleted && !engine.playWhenReady)
                            val start = SystemClock.elapsedRealtime()
                            engine.play()
                            check(!timeout.await())
                            val elapsed = SystemClock.elapsedRealtime() - start
                            check(elapsed in 850..5000) { "Unexpected active timeout: $elapsed" }
                            check(state == LocalRenderState.AWAITING && engine.playerError == null)
                            Log.i(TAG, "PASS stopped and paused intervals excluded; active timeout elapsed_ms=$elapsed")
                        } finally {
                            timeout.cancelAndJoin()
                        }
                        engine.pause()
                        val cancelled = async { awaitLocalFirstFrame(engine, owner.lifecycle, 1000) { state } }
                        delay(100)
                        cancelled.cancelAndJoin()
                        check(cancelled.isCancelled)
                        Log.i(TAG, "PASS inactive waiter cancels")
                        engine.setVideoSurface(sink.surface)
                        engine.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                        val render = async { awaitLocalFirstFrame(engine, owner.lifecycle, 10_000) { state } }
                        try {
                            engine.prepare()
                            engine.play()
                            check(render.await())
                            check(state.canRecord && engine.playerError == null)
                            withTimeout(5000) {
                                while (images.get() < 3) delay(25)
                            }
                            Log.i(TAG, "PASS actual rendered frame completes shared wait images=${images.get()}")
                            Unit
                        } finally {
                            render.cancelAndJoin()
                        }
                    } finally {
                        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
                        engine.removeListener(renderListener)
                        engine.release()
                    }
                }
            } finally {
                reader?.setOnImageAvailableListener(null, null)
                drain.quitSafely()
                drain.join(5000)
                reader?.close()
                file.delete()
            }
        }
    }

    private companion object { const val TAG = "eRKVISION.FirstFrame" }
}
