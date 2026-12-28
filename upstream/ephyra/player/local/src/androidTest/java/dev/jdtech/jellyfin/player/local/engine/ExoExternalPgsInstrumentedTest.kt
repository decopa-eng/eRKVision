package dev.jdtech.jellyfin.player.local.engine

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.exo.buildMediaSourceFactory
import java.io.File
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Media3 cue output through the production sidecar source factory; not screen pixels. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class ExoExternalPgsInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }

    private fun await(stage: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 45_000L
        while (SystemClock.elapsedRealtime() < end) {
            var passed = false
            main { passed = predicate() }
            if (passed) return
            Thread.sleep(25)
        }
        error("Timeout: $stage")
    }

    @Test
    fun actualExternalPgsBitmapTimingAndManualOff() {
        val context = inst.targetContext
        val media = File.createTempFile("exo-pgs-", ".wav", context.cacheDir)
        val subtitle = File.createTempFile("exo-pgs-", ".sup", context.cacheDir)
        val client = OkHttpClient()
        var player: ExoPlayer? = null
        try {
            context.assets.open("exo-pgs-audio.wav").use { input ->
                media.outputStream().use { input.copyTo(it) }
            }
            context.assets.open("exo-pgs-fixture.sup").use { input ->
                subtitle.outputStream().use { input.copyTo(it) }
            }
            main {
                player = ExoPlayer.Builder(context)
                    .setMediaSourceFactory(buildMediaSourceFactory(context, client, { false }))
                    .build().apply {
                        trackSelectionParameters = TrackSelectionParameters.Builder(context)
                            .setPreferredTextLanguage("tr-TR").build()
                        setMediaItem(MediaItem.Builder().setMediaId("pgs-fixture")
                            .setUri(Uri.fromFile(media))
                            .setSubtitleConfigurations(listOf(
                                MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(subtitle))
                                    .setMimeType(MimeTypes.APPLICATION_PGS)
                                    .setLanguage("tur")
                                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                                    .build(),
                            )).build())
                        playWhenReady = false
                        prepare()
                    }
            }
            val engine = requireNotNull(player)
            fun selectedPgs() = engine.currentTracks.groups.any { group ->
                group.type == C.TRACK_TYPE_TEXT && (0 until group.length).any { index ->
                    group.isTrackSelected(index) &&
                        group.getTrackFormat(index).codecs == MimeTypes.APPLICATION_PGS
                }
            }
            fun checkSession() {
                check(engine.playerError == null)
                check(engine.currentMediaItem?.mediaId == "pgs-fixture")
            }
            fun hasBitmap() = engine.currentCues.cues.singleOrNull()?.bitmap?.width == 320
            await("actual selected PGS track") {
                checkSession()
                engine.playbackState == Player.STATE_READY && selectedPgs()
            }
            Log.i(TAG, "PASS actual production sidecar factory selected PGS track")
            main { engine.play() }
            await("first native bitmap") {
                checkSession()
                engine.isPlaying && engine.currentPosition in 500L..3500L && hasBitmap()
            }
            Log.i(TAG, "PASS first timed bitmap cue reached actual Media3 output")
            await("clear interval") {
                checkSession()
                engine.isPlaying && engine.currentPosition in 4200L..4900L &&
                    selectedPgs() && engine.currentCues.cues.isEmpty()
            }
            Log.i(TAG, "PASS timed PGS clear interval without stopping playback")
            await("second bitmap") {
                checkSession()
                engine.isPlaying && engine.currentPosition in 5250L..8500L && hasBitmap()
            }
            Log.i(TAG, "PASS next timed bitmap cue reached actual Media3 output")
            var before = 0L
            main {
                before = engine.currentPosition
                engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
            await("manual off clears bitmap and audio keeps playing") {
                checkSession()
                engine.isPlaying && !selectedPgs() && engine.currentCues.cues.isEmpty() &&
                    engine.currentPosition >= before + 500L
            }
            Log.i(TAG, "PASS manual PGS off cleared cues and retained advancing item")
        } finally {
            try { main { player?.release() } } finally {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
                media.delete()
                subtitle.delete()
            }
        }
    }

    private companion object { const val TAG = "eRKVISION.ExoPgs" }
}
