package dev.jdtech.jellyfin.player.local.engine

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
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
import dev.jdtech.jellyfin.player.local.mapping.isNewEndOfItemReport
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith

/** Real engine callbacks and same-item replay, not a PlayerViewModel integration test. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class EndContextEngineInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }

    private fun await(label: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < end) {
            var ok = false
            main { ok = predicate() }
            if (ok) return
            Thread.sleep(50)
        }
        error("Timeout: $label")
    }

    @Test fun exoNaturalEndAndSameItemReplay() { verify("exo") }

    @Test fun mpvNaturalEndAndSameItemReplay() { verify("mpv") }

    private fun verify(role: String) {
        val fixture = File.createTempFile("end-context-", ".mp4", inst.targetContext.cacheDir)
        var activity: DisplayFixtureActivity? = null
        var player: Player? = null
        val events = mutableListOf<String>() // Accessed only on the player main looper.
        var acceptedEnds = 0
        var acceptedEndAt = -1
        var sameItemSeekAt = -1
        var lastIntent = false
        try {
            inst.context.assets.open("matched-avc.mp4").use { input ->
                fixture.outputStream().use { input.copyTo(it) }
            }
            val window = inst.startActivitySync(Intent(inst.targetContext, DisplayFixtureActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DisplayFixtureActivity
            activity = window
            await("resumed activity") { window.lifecycle.currentState == Lifecycle.State.RESUMED }
            lateinit var surface: SurfaceView
            main {
                surface = SurfaceView(window)
                player = if (role == "exo") {
                    ExoPlayer.Builder(window).setPauseAtEndOfMediaItems(true).build().apply {
                        setAudioAttributes(AudioAttributes.DEFAULT, false)
                    }
                } else {
                    MPVPlayer.Builder(window).setAudioAttributes(AudioAttributes.DEFAULT, false)
                        .setPauseAtEndOfMediaItems(true).setVideoOutput("gpu-next")
                        .setAudioOutput("audiotrack").setHwDec("mediacodec").build()
                }
                player!!.setVideoSurfaceView(surface)
                window.setContentView(surface)
            }
            val engine = requireNotNull(player)
            await("surface") { surface.holder.surface.isValid && surface.width > 0 && surface.height > 0 }
            main {
                lastIntent = engine.playWhenReady
                engine.addListener(object : Player.Listener {
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        val accepted = isNewEndOfItemReport(lastIntent, playWhenReady, reason, engine.playbackState)
                        lastIntent = playWhenReady
                        events.add("intent:$playWhenReady:$reason:${engine.playbackState}:$accepted")
                        if (accepted) {
                            acceptedEnds++
                            acceptedEndAt = events.lastIndex
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        events.add("transition:$reason:${mediaItem?.mediaId}")
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        events.add("state:$playbackState")
                    }

                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo, reason: Int) {
                        events.add("discontinuity:$reason:${oldPosition.mediaItemIndex}:${newPosition.mediaItemIndex}")
                        if (reason == Player.DISCONTINUITY_REASON_SEEK &&
                            oldPosition.mediaItemIndex == 0 && newPosition.mediaItemIndex == 0 &&
                            acceptedEndAt >= 0) sameItemSeekAt = events.lastIndex
                    }
                })
                val uri = Uri.fromFile(fixture)
                val items = listOf("first", "second").map { id ->
                    MediaItem.Builder().setMediaId(id).setUri(uri).build()
                }
                engine.setMediaItems(items, 0, 19_000L)
                engine.playWhenReady = false
                engine.prepare()
            }
            await("first item ready") {
                check(engine.playerError == null)
                engine.playbackState == Player.STATE_READY && engine.currentMediaItemIndex == 0 &&
                    engine.currentMediaItem?.mediaId == "first" && !engine.playWhenReady &&
                    kotlin.math.abs(engine.currentPosition - 19_000L) <= 1000
            }
            main { engine.play() }
            await("actual natural end") {
                check(engine.playerError == null)
                acceptedEnds == 1 && !engine.playWhenReady && engine.playbackState == Player.STATE_READY &&
                    engine.currentMediaItem?.mediaId == "first" && engine.currentMediaItemIndex == 0 &&
                    engine.hasNextMediaItem()
            }
            main { engine.seekTo(1000L) }
            await("same-item seek after natural end") {
                check(engine.playerError == null)
                sameItemSeekAt > acceptedEndAt && engine.currentMediaItemIndex == 0 &&
                    engine.currentMediaItem?.mediaId == "first" && !engine.playWhenReady &&
                    engine.playbackState == Player.STATE_READY &&
                    kotlin.math.abs(engine.currentPosition - 1000L) <= 1000
            }
            main { engine.play() }
            await("actual replay") {
                check(engine.playerError == null)
                engine.isPlaying && engine.currentMediaItemIndex == 0 &&
                    engine.currentMediaItem?.mediaId == "first" && engine.currentPosition in 2000L..8000L
            }
            main {
                engine.pause()
                check(acceptedEnds == 1 && sameItemSeekAt > acceptedEndAt)
                check(engine.currentMediaItemIndex == 0 && engine.currentMediaItem?.mediaId == "first")
                Log.i(TAG, "PASS engine=$role end_reports=$acceptedEnds same_item_seek=true replay=true")
            }
        } finally {
            main {
                Log.i(TAG, "TRACE engine=$role events=${events.joinToString("|")}")
                try { player?.release() } finally { activity?.finish() }
            }
            fixture.delete()
        }
    }

    private companion object { const val TAG = "eRKVISION.EndContext" }
}
