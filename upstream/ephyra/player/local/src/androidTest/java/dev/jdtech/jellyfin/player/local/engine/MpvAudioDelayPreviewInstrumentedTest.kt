package dev.jdtech.jellyfin.player.local.engine

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Test
import org.junit.runner.RunWith

/** Actual MPVPlayer queue and PCM admission. No UI, video surface or physical output timing. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MpvAudioDelayPreviewInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }

    private fun await(stage: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 60_000
        while (SystemClock.elapsedRealtime() < end) {
            if (predicate()) return
            Thread.sleep(100)
        }
        error("Timeout: $stage")
    }

    private data class Result(val value: Int?)

    @Test fun actualAdapterSignedReadbackAndOwnership() {
        val context = inst.targetContext
        val first = File.createTempFile("preview-delay-first-", ".mp4", context.cacheDir)
        val second = File.createTempFile("preview-delay-second-", ".mp4", context.cacheDir)
        var player: MPVPlayer? = null
        val results = LinkedBlockingQueue<Result>()
        try {
            context.assets.open("mpv-delay.mp4").use { source ->
                first.outputStream().use { source.copyTo(it) }
            }
            first.copyTo(second, overwrite = true)
            main {
                player = MPVPlayer(context, handleAudioFocus = false, videoOutput = "null",
                    audioOutput = "audiotrack", hwDec = "no", enableAudioDelayPreview = true)
            }
            val engine = requireNotNull(player)
            fun load(file: File, id: String) {
                main {
                    engine.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaId(id).build())
                    engine.playWhenReady = true
                    engine.prepare()
                }
                await("ready and advancing $id") {
                    var ready = false
                    main {
                        check(engine.playerError == null)
                        ready = engine.playbackState == Player.STATE_READY && engine.isPlaying &&
                            engine.currentMediaItem?.mediaId == id && engine.currentPosition in 1000L..10000L
                    }
                    ready
                }
                main { engine.pause() }
            }
            fun verify(stage: String, expected: Int) {
                var readback: Double? = null
                await(stage) {
                    main { readback = engine.readAudioDelayPreviewMs() }
                    readback?.let { abs(it - expected) < 0.5 } == true
                }
                Log.i(TAG, "PASS stage=$stage expected=$expected readback=$readback")
            }
            fun request(id: String, ms: Int) {
                check(results.isEmpty())
                main {
                    check(engine.requestAudioDelayPreview(id, ms) { results.add(Result(it)) })
                }
                val actual = requireNotNull(results.poll(15, TimeUnit.SECONDS)) { "Missing native result" }
                check(actual.value == ms) { "Native admission/readback returned ${actual.value}" }
            }
            load(first, "first")
            verify("initial_zero", 0)
            // All requests originate in one main-thread turn: earlier deliveries cannot run
            // until the final request has invalidated their generation.
            check(results.isEmpty())
            main {
                for (ms in listOf(100, -400, 1000, -1000, 175)) {
                    check(engine.requestAudioDelayPreview("first", ms) { results.add(Result(it)) })
                }
            }
            check(requireNotNull(results.poll(15, TimeUnit.SECONDS)).value == 175)
            verify("rapid_latest", 175)
            check(results.poll(750, TimeUnit.MILLISECONDS) == null) { "Superseded callback delivered" }
            Log.i(TAG, "PASS rapid request latest callback only")
            request("first", 350)
            verify("positive", 350)
            request("first", -250)
            verify("negative", -250)
            main { engine.seekTo(5000L) }
            await("same file seek") {
                var ready = false
                main {
                    check(engine.playerError == null)
                    ready = engine.playbackState == Player.STATE_READY &&
                        engine.currentMediaItem?.mediaId == "first" &&
                        abs(engine.currentPosition - 5000L) <= 700L
                }
                ready
            }
            verify("same_file_seek", -250)
            fun requireAdvancement(stage: String, startPosition: Long) {
                await(stage) {
                    var advancing = false
                    main {
                        check(engine.playerError == null)
                        advancing = engine.isPlaying && engine.playbackState == Player.STATE_READY &&
                            engine.currentMediaItem?.mediaId == "first" &&
                            engine.currentPosition >= startPosition + 500L
                    }
                    advancing
                }
            }
            var resumePosition = 0L
            main {
                resumePosition = engine.currentPosition
                engine.play()
            }
            requireAdvancement("resumed playback", resumePosition)
            verify("playing_retained", -250)
            for ((stage, ms) in listOf("playing_positive" to 200, "playing_negative" to -250)) {
                request("first", ms)
                verify(stage, ms)
                var changedPosition = 0L
                main { changedPosition = engine.currentPosition }
                requireAdvancement(stage, changedPosition)
            }
            main { engine.pause() }
            Log.i(TAG, "PASS playback advanced across active offset changes")
            main {
                check(!engine.requestAudioDelayPreview("wrong", 200) { error("wrong ID accepted") })
                check(!engine.requestAudioDelayPreview("first", 1001) { error("invalid range accepted") })
            }
            verify("invalid_requests_unchanged", -250)
            // The fixture has two distinct AAC tracks. Change the actual selected track
            // in the same main turn as a queued offset; that offset must not survive.
            var targetId: String? = null
            check(results.isEmpty())
            main {
                val audioGroups = engine.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                check(audioGroups.size == 2 && audioGroups.all { it.length == 1 })
                val selected = audioGroups.single { it.isTrackSelected(0) }
                val alternate = audioGroups.single { !it.isTrackSelected(0) }
                val originalId = requireNotNull(selected.getTrackFormat(0).id)
                targetId = requireNotNull(alternate.getTrackFormat(0).id)
                check(targetId != originalId)
                check(engine.requestAudioDelayPreview("first", 900) { results.add(Result(it)) })
                engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    .setOverrideForType(TrackSelectionOverride(alternate.mediaTrackGroup, 0)).build()
            }
            await("alternate audio selected") {
                var selected = false
                main {
                    check(engine.playerError == null)
                    val audio = engine.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isTrackSelected(0) }
                    selected = audio.size == 1 && audio.single().getTrackFormat(0).id == targetId &&
                        engine.playbackState == Player.STATE_READY
                }
                selected
            }
            verify("audio_switch_zero", 0)
            check(results.poll(750, TimeUnit.MILLISECONDS) == null) { "Previous audio selection callback delivered" }
            request("first", -125)
            verify("alternate_audio_negative", -125)
            Log.i(TAG, "PASS explicit audio switch resets offset and invalidates prior callback")
            request("first", 500)
            verify("before_new_file", 500)
            load(second, "second")
            verify("new_file_zero", 0)
            main { check(!engine.requestAudioDelayPreview("first", 100) { error("old ID accepted") }) }
            request("second", -350)
            verify("second_file_negative", -350)
            check(results.isEmpty())
            main {
                check(engine.requestAudioDelayPreview("second", 900) { results.add(Result(it)) })
                engine.stop()
                check(!engine.requestAudioDelayPreview("second", 100) { error("stopped request accepted") })
            }
            verify("stop_zero", 0)
            check(results.poll(750, TimeUnit.MILLISECONDS) == null) { "Stopped generation delivered" }
            Log.i(TAG, "PASS stop invalidates pending callback")
            main {
                engine.release()
                player = null
                check(engine.readAudioDelayPreviewMs() == null)
                check(!engine.requestAudioDelayPreview("second", 100) { error("released request accepted") })
            }
            Log.i(TAG, "PASS released adapter rejects read and request")
        } finally {
            main { player?.release() }
            first.delete()
            second.delete()
        }
    }

    @Test fun actualEndOfFileResetsAudioDelayAndAllowsNewRequest() {
        val context = inst.targetContext
        val file = File.createTempFile("preview-delay-eof-", ".mp4", context.cacheDir)
        val results = LinkedBlockingQueue<Result>()
        var player: MPVPlayer? = null
        try {
            context.assets.open("mpv-delay.mp4").use { source ->
                file.outputStream().use { target -> source.copyTo(target) }
            }
            main {
                player = MPVPlayer(context, handleAudioFocus = false, videoOutput = "null",
                    audioOutput = "audiotrack", hwDec = "no", enableAudioDelayPreview = true)
            }
            val engine = requireNotNull(player)
            main {
                engine.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaId("eof").build())
                engine.playWhenReady = true
                engine.prepare()
            }
            fun waitReady(position: (Long) -> Boolean) {
                await("ready playback") {
                    var ready = false
                    main {
                        check(engine.playerError == null)
                        ready = engine.playbackState == Player.STATE_READY &&
                            engine.currentMediaItem?.mediaId == "eof" && position(engine.currentPosition)
                    }
                    ready
                }
            }
            waitReady { it in 1000L..10000L }
            main { engine.pause() }
            fun request(ms: Int) {
                check(results.isEmpty())
                main { check(engine.requestAudioDelayPreview("eof", ms) { results.add(Result(it)) }) }
                check(requireNotNull(results.poll(15, TimeUnit.SECONDS)).value == ms)
                await("native delay $ms") {
                    var readback: Double? = null
                    main { readback = engine.readAudioDelayPreviewMs() }
                    readback?.let { abs(it - ms) < 0.5 } == true
                }
            }
            request(350)
            Log.i(TAG, "PASS eof preview before end=350")
            var target = 0L
            main {
                check(engine.duration in 19_000L..21_000L)
                target = engine.duration - 2_000L
                engine.seekTo(target)
            }
            waitReady { abs(it - target) <= 700L }
            main { engine.play() }
            await("natural end of file") {
                var ended = false
                main {
                    check(engine.playerError == null)
                    ended = engine.playbackState == Player.STATE_ENDED && !engine.playWhenReady
                }
                ended
            }
            await("end of file offset zero") {
                var zero = false
                main { zero = engine.readAudioDelayPreviewMs()?.let { abs(it) < 0.5 } == true }
                zero
            }
            main { check(!engine.requestAudioDelayPreview("eof", 100) { results.add(Result(it)) }) }
            check(results.poll(750, TimeUnit.MILLISECONDS) == null)
            Log.i(TAG, "PASS eof preview reset=0 and ended request rejected")
            main { engine.seekTo(2000L) }
            waitReady { abs(it - 2000L) <= 700L }
            request(-125)
            Log.i(TAG, "PASS eof same-file seek new offset=-125")
        } finally {
            main { player?.release() }
            file.delete()
        }
    }

    private companion object { const val TAG = "eRKVISION.MpvDelayPreview" }
}
