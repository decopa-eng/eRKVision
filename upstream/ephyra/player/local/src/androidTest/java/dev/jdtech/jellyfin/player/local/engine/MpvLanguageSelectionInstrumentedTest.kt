package dev.jdtech.jellyfin.player.local.engine

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.domain.playback.rule.normalizeLanguage
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith

/** Actual embedded native track selection. No synthetic track-list injection or video rendering claim. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MpvLanguageSelectionInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }

    private fun await(stage: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 60_000
        while (SystemClock.elapsedRealtime() < end) {
            var passed = false
            main { passed = predicate() }
            if (passed) return
            Thread.sleep(100)
        }
        error("Timeout: $stage")
    }

    @Test
    fun actualRegionalTurkishSelectionAndManualOff() {
        val context = inst.targetContext
        val file = File.createTempFile("mpv-language-", ".mkv", context.cacheDir)
        var player: MPVPlayer? = null
        try {
            context.assets.open("mpv-language.mkv").use { source ->
                file.outputStream().use { source.copyTo(it) }
            }
            main {
                val parameters = TrackSelectionParameters.Builder(context)
                    .setPreferredAudioLanguage("tr-TR")
                    .setPreferredTextLanguage("tr-TR")
                    .build()
                player = MPVPlayer(context, handleAudioFocus = false,
                    trackSelectionParameters = parameters, videoOutput = "null",
                    audioOutput = "audiotrack", hwDec = "no")
                requireNotNull(player).apply {
                    setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaId("language-fixture").build())
                    playWhenReady = true
                    prepare()
                }
            }
            val engine = requireNotNull(player)
            fun available(type: Int): List<String?> = engine.currentTracks.groups
                .filter { it.type == type }
                .flatMap { group -> (0 until group.length).map { normalizeLanguage(group.getTrackFormat(it).language) } }
            fun selected(type: Int): List<String?> = engine.currentTracks.groups
                .filter { it.type == type }
                .flatMap { group -> (0 until group.length).filter { group.isTrackSelected(it) }
                    .map { normalizeLanguage(group.getTrackFormat(it).language) } }
            await("real embedded English and Turkish track inventory") {
                check(engine.playerError == null)
                available(C.TRACK_TYPE_AUDIO).sortedBy { it } == listOf("eng", "tur") &&
                    available(C.TRACK_TYPE_TEXT).sortedBy { it } == listOf("eng", "tur")
            }
            Log.i(TAG, "PASS actual embedded audio and subtitle inventory eng,tur")
            await("native Turkish audio and text selection with advancing playback") {
                check(engine.playerError == null)
                engine.playbackState == Player.STATE_READY && engine.isPlaying &&
                    engine.currentMediaItem?.mediaId == "language-fixture" && engine.currentPosition >= 1000L &&
                    selected(C.TRACK_TYPE_AUDIO) == listOf("tur") &&
                    selected(C.TRACK_TYPE_TEXT) == listOf("tur")
            }
            Log.i(TAG, "PASS regional preference selected native Turkish audio and subtitles")
            var start = 0L
            main {
                start = engine.currentPosition
                engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
            await("manual subtitles off with Turkish audio and same playback") {
                check(engine.playerError == null)
                engine.playbackState == Player.STATE_READY && engine.isPlaying &&
                    engine.currentMediaItem?.mediaId == "language-fixture" &&
                    selected(C.TRACK_TYPE_AUDIO) == listOf("tur") &&
                    selected(C.TRACK_TYPE_TEXT).isEmpty() &&
                    engine.currentPosition >= start + 500L
            }
            Log.i(TAG, "PASS manual subtitle off retained Turkish audio and advancing same item")
        } finally {
            main { player?.release() }
            file.delete()
        }
    }

    private companion object { const val TAG = "eRKVISION.MpvLanguage" }
}
