package dev.jdtech.jellyfin.player.local.engine

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith

/** Actual libmpv external PGS track admission and manual selection, not rendered bitmap pixels. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MpvExternalPgsInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }

    private fun await(stage: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 45_000L
        while (SystemClock.elapsedRealtime() < end) {
            var passed = false
            main { passed = predicate() }
            if (passed) return
            Thread.sleep(50)
        }
        error("Timeout: $stage")
    }

    @Test
    fun actualExternalPgsNativeAdmissionAndManualSelection() {
        val context = inst.targetContext
        val audio = File.createTempFile("mpv-pgs-", ".wav", context.cacheDir)
        val payload = context.assets.open("exo-pgs-fixture.sup").use { it.readBytes() }
        check(payload.size == 7584)
        val url = "https://subtitle.invalid/fixture.sup"
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.toString() != url) throw IOException("Unexpected fixture URL")
            check(requests.incrementAndGet() == 1) { "Unexpected duplicate download" }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(payload.toResponseBody("application/octet-stream".toMediaType())).build()
        }.build()
        var player: MPVPlayer? = null
        try {
            context.assets.open("exo-pgs-audio.wav").use { input ->
                audio.outputStream().use { input.copyTo(it) }
            }
            main {
                player = MPVPlayer(
                    context,
                    handleAudioFocus = false,
                    trackSelectionParameters = TrackSelectionParameters.Builder(context)
                        .setPreferredTextLanguage("tr-TR").build(),
                    videoOutput = "null", audioOutput = "audiotrack", hwDec = "no",
                    subtitleHttpClient = client,
                )
                val engine = requireNotNull(player)
                engine.setMediaItems(mutableListOf(
                    MediaItem.Builder().setMediaId("mpv-pgs-fixture").setUri(Uri.fromFile(audio))
                        .setSubtitleConfigurations(listOf(
                            MediaItem.SubtitleConfiguration.Builder(Uri.parse(url))
                                .setMimeType(MimeTypes.APPLICATION_PGS).setLanguage("tur")
                                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build(),
                        )).build(),
                ), 0, 0L)
                engine.playWhenReady = false
                engine.prepare()
            }
            val engine = requireNotNull(player)
            fun external() = engine.currentTracks.groups.firstOrNull {
                it.type == C.TRACK_TYPE_TEXT && it.getTrackFormat(0).id == "file:0"
            }
            fun nativePgs() = external()?.getTrackFormat(0)?.codecs == "hdmv_pgs_subtitle"
            fun ready(): Boolean {
                check(engine.playerError == null)
                return engine.currentMediaItem?.mediaId == "mpv-pgs-fixture" &&
                    engine.playbackState == Player.STATE_READY
            }
            await("native libmpv PGS selected, not pending projection") {
                ready() && nativePgs() && external()?.isSelected == true
            }
            check(requests.get() == 1)
            Log.i(TAG, "PASS downloaded PGS admitted as actual libmpv codec and selected")
            main { engine.playWhenReady = true }
            await("same item advances with native PGS selected") {
                ready() && engine.isPlaying && nativePgs() && external()?.isSelected == true &&
                    engine.currentPosition >= 500L
            }
            Log.i(TAG, "PASS playback advances with actual native PGS selected")
            var before = 0L
            main {
                before = engine.currentPosition
                engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
            await("manual PGS off, same item advances") {
                ready() && engine.isPlaying && nativePgs() && external()?.isSelected == false &&
                    engine.currentPosition >= before + 500L
            }
            Log.i(TAG, "PASS manual PGS off retains native track and advancing item")
            main {
                val group = requireNotNull(external()).mediaTrackGroup
                engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(group, 0)).build()
            }
            await("manual PGS reselect from cached native track") {
                ready() && engine.isPlaying && nativePgs() && external()?.isSelected == true
            }
            check(requests.get() == 1)
            Log.i(TAG, "PASS explicit PGS reselection uses existing native track without download")
        } finally {
            try { main { player?.release() } } finally {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
                audio.delete()
            }
        }
    }

    private companion object { const val TAG = "eRKVISION.MpvPgs" }
}
