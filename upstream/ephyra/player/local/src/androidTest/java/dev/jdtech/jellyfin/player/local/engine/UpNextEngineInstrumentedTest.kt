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
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps
import dev.jdtech.jellyfin.domain.playback.rule.SleepTimer
import dev.jdtech.jellyfin.domain.playback.rule.StillWatchingTracker
import dev.jdtech.jellyfin.domain.playback.rule.UpNextCountdown
import dev.jdtech.jellyfin.domain.playback.rule.UpNextDecision
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith

/** Actual engine state and production domain countdown; not a PlayerViewModel/UI integration. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class UpNextEngineInstrumentedTest {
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

    @Test fun exoPausedCountdownThenAdvance() { verify("exo") }

    @Test fun mpvPausedCountdownThenAdvance() { verify("mpv") }

    private fun verify(role: String) {
        val fixture = File.createTempFile("up-next-context-", ".mp4", inst.targetContext.cacheDir)
        var activity: DisplayFixtureActivity? = null
        var player: Player? = null
        val tracker = StillWatchingTracker(StillWatchingTracker.OFF, StillWatchingTracker.OFF_MS)
        val steps = EndOfItemSteps(SleepTimer(), UpNextCountdown(), tracker, 30)
        val events = mutableListOf<String>()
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
            fun decision(): UpNextDecision = steps.upNext(
                EndOfItemSteps.UpNextFacts(
                    itemId = engine.currentMediaItem?.mediaId,
                    isEpisode = true,
                    nextInQueue = engine.hasNextMediaItem(),
                    hasNextItem = engine.hasNextMediaItem(),
                    idleOrEnded = engine.playbackState == Player.STATE_IDLE ||
                        engine.playbackState == Player.STATE_ENDED,
                    stillWatchingShown = false,
                    positionMs = engine.currentPosition,
                    durationMs = engine.duration,
                    outroStartMs = 0L,
                    speed = engine.playbackParameters.speed,
                    isPlaying = engine.isPlaying,
                ), true, System.currentTimeMillis(),
            )
            main {
                tracker.reset(System.currentTimeMillis())
                val uri = Uri.fromFile(fixture)
                engine.setMediaItems(listOf("first", "second").map { id ->
                    MediaItem.Builder().setMediaId(id).setUri(uri).build()
                }, 0, 0L)
                engine.playWhenReady = false
                engine.prepare()
            }
            await("initial ready") {
                check(engine.playerError == null)
                engine.playbackState == Player.STATE_READY && engine.currentMediaItemIndex == 0 &&
                    engine.duration in 23_900L..24_100L && !engine.isPlaying
            }
            main { engine.play() }
            await("initial playing") {
                check(engine.playerError == null)
                engine.isPlaying && engine.currentPosition in 500L..2000L
            }
            main {
                val initial = decision() as UpNextDecision.Show
                check(requireNotNull(initial.secondsLeft) in 14..15)
                events.add("armed:${engine.currentPosition}:${initial.secondsLeft}")
                engine.pause()
                engine.seekTo(19_000L)
            }
            await("paused seek") {
                check(engine.playerError == null)
                engine.playbackState == Player.STATE_READY && !engine.playWhenReady && !engine.isPlaying &&
                    engine.currentMediaItemIndex == 0 && engine.currentPosition in 18_500L..19_500L
            }
            repeat(3) {
                main {
                    check(decision() == UpNextDecision.Show(0, 0f))
                    check(tracker.currentAutoAdvanceCount == 0 && engine.currentMediaItemIndex == 0)
                    events.add("paused:${engine.currentPosition}")
                }
                Thread.sleep(250)
            }
            main { engine.play() }
            await("resumed playback") {
                check(engine.playerError == null)
                engine.isPlaying && engine.currentMediaItemIndex == 0 && engine.currentPosition < 23_000L
            }
            main {
                check(decision() == UpNextDecision.Advance)
                check(decision() == UpNextDecision.Hidden)
                check(steps.advance(true, System.currentTimeMillis(), SystemClock.elapsedRealtime()) ==
                    EndOfItemSteps.Advance.Next)
                check(tracker.currentAutoAdvanceCount == 1)
                events.add("advance:${engine.currentPosition}")
                engine.seekToNextMediaItem()
                engine.play()
            }
            await("next item actually plays") {
                check(engine.playerError == null)
                engine.isPlaying && engine.currentMediaItemIndex == 1 &&
                    engine.currentMediaItem?.mediaId == "second" && engine.currentPosition >= 500L
            }
            main {
                check(tracker.currentAutoAdvanceCount == 1)
                events.add("next:${engine.currentPosition}")
                Log.i(TAG, "PASS engine=$role paused_zero=3 advances=1 next_playing=true")
            }
        } finally {
            try {
                main {
                    Log.i(TAG, "TRACE engine=$role events=${events.joinToString("|")}")
                    try { player?.release() } finally { activity?.finish() }
                }
            } finally { fixture.delete() }
        }
    }

    private companion object { const val TAG = "eRKVISION.UpNextEngine" }
}
