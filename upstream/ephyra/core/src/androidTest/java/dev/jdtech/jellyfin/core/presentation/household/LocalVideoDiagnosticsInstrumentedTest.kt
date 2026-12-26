package dev.jdtech.jellyfin.core.presentation.household

import android.graphics.ImageFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.core.R
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual decoder and Compose diagnostic panel, with a controlled lifecycle owner. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class LocalVideoDiagnosticsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun waitText(value: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(value).performScrollTo().assertIsDisplayed()
    }

    @Test fun actualVideoPanelClearsAndRefreshesAcrossLifecycle() {
        val context = inst.targetContext
        val file = File.createTempFile("video-diagnostic-", ".mp4", context.cacheDir)
        val drain = HandlerThread("video-diagnostic-drain").apply { start() }
        var reader: ImageReader? = null
        var player: ExoPlayer? = null
        val images = AtomicInteger()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        try {
            inst.context.assets.open("local-two-video.mp4").use { src ->
                file.outputStream().use { dst -> src.copyTo(dst) }
            }
            val sink = ImageReader.newInstance(1280, 720, ImageFormat.PRIVATE, 4)
            reader = sink
            sink.setOnImageAvailableListener({ source ->
                source.acquireLatestImage()?.use { images.incrementAndGet() }
            }, Handler(drain.looper))
            inst.runOnMainSync {
                player = ExoPlayer.Builder(context).build().apply {
                    setVideoSurface(sink.surface)
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                    playWhenReady = false
                    prepare()
                }
                owner.lifecycle.currentState = Lifecycle.State.STARTED
            }
            val engine = requireNotNull(player)
            compose.waitUntil(25_000) {
                var ready = false
                inst.runOnMainSync {
                    check(engine.playerError == null)
                    ready = engine.playbackState == Player.STATE_READY &&
                        localVideoChoices(engine.currentTracks).size == 2
                }
                ready
            }
            fun select(width: Int, height: Int) {
                inst.runOnMainSync {
                    val choice = localVideoChoices(engine.currentTracks).single {
                        val f = it.group.getTrackFormat(it.index)
                        f.width == width && f.height == height
                    }
                    engine.trackSelectionParameters = requireNotNull(
                        localVideoSelection(engine.trackSelectionParameters, engine.currentTracks, choice))
                    engine.seekTo(0)
                    engine.play()
                }
                var baseline: Int? = null
                compose.waitUntil(20_000) {
                    var matched = false
                    inst.runOnMainSync {
                        check(engine.playerError == null)
                        val selected = selectedVideo(engine.currentTracks)
                        matched = engine.playbackState == Player.STATE_READY && engine.isPlaying &&
                            selected?.width == width && selected.height == height &&
                            engine.videoSize.width == width && engine.videoSize.height == height
                    }
                    if (matched) {
                        val start = baseline ?: images.get().also { baseline = it }
                        images.get() - start >= 3
                    } else {
                        baseline = null
                        false
                    }
                }
                inst.runOnMainSync { engine.pause() }
            }
            select(640, 360)
            compose.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    ErkHouseholdTheme { Surface { LocalVideoDiagnostics(engine) } }
                }
            }
            val show = context.getString(R.string.erk_video_show)
            val done = context.getString(R.string.erk_tracks_done)
            val unknown = context.getString(R.string.erk_audio_unknown)
            val warning = context.getString(R.string.erk_video_output_unverified)
            fun source(value: String) = context.getString(R.string.erk_video_source_size, value)
            fun reported(value: String) = context.getString(R.string.erk_video_reported_size, value)
            fun assertSize(value: String) {
                waitText(source(value))
                waitText(reported(value))
                waitText(warning)
            }
            compose.onNodeWithText(show).performClick()
            assertSize("640 × 360")
            Log.i(TAG, "PASS actual video panel reports selected and decoder size")
            select(1280, 720)
            assertSize("1280 × 720")
            compose.onNodeWithText(source("640 × 360")).assertDoesNotExist()
            Log.i(TAG, "PASS actual video selection updates while open")
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.CREATED }
            assertSize(unknown)
            waitText(context.getString(R.string.erk_display_mode, unknown))
            waitText(context.getString(R.string.erk_display_hdr, unknown))
            select(640, 360)
            compose.waitForIdle()
            compose.onNodeWithText(source(unknown)).assertExists()
            compose.onNodeWithText(reported(unknown)).assertExists()
            compose.onNodeWithText(source("640 × 360")).assertDoesNotExist()
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            assertSize("640 × 360")
            compose.onNodeWithText(source(unknown)).assertDoesNotExist()
            Log.i(TAG, "PASS stopped video panel clears evidence and restart refreshes")
            compose.onNodeWithText(done).performClick()
            compose.onNodeWithText(warning).assertDoesNotExist()
            select(1280, 720)
            compose.onNodeWithText(show).performClick()
            assertSize("1280 × 720")
            compose.onNodeWithText(source("640 × 360")).assertDoesNotExist()
            compose.onNodeWithText(done).performClick()
            Log.i(TAG, "PASS video panel reopen uses current selection")
        } finally {
            inst.runOnMainSync {
                if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                    owner.lifecycle.currentState = Lifecycle.State.DESTROYED
                }
                player?.release()
            }
            reader?.setOnImageAvailableListener(null, null)
            drain.quitSafely()
            drain.join(5000)
            reader?.close()
            file.delete()
        }
    }

    private companion object { const val TAG = "eRKVISION.VideoPanel" }
}
