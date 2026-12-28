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
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith

/** Actual engine, controlled OkHttp responses, local synthetic audio; no external network. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MpvSubtitleCancellationInstrumentedTest {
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

    private fun writeFixture(file: File) {
        val bytes = 30 * 8_000 * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + bytes)
        header.put("WAVEfmt ".toByteArray()).putInt(16)
        header.putShort(1).putShort(1).putInt(8_000).putInt(16_000)
        header.putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
        file.outputStream().use { out ->
            out.write(header.array())
            repeat(30) { out.write(ByteArray(16_000)) }
        }
    }

    @Test
    fun canceledRequestReentersAndTerminalFailurePublishesBeforeExplicitRecovery() {
        val context = inst.targetContext
        val a = File.createTempFile("subtitle-a-", ".wav", context.cacheDir)
        val b = File.createTempFile("subtitle-b-", ".wav", context.cacheDir)
        val releaseFirst = CountDownLatch(1)
        val releaseDenial = CountDownLatch(1)
        val firstStarted = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val canceled = AtomicInteger()
        val requests = AtomicInteger()
        val unselectedEvents = AtomicInteger()
        val url = "https://subtitle.invalid/fixture.srt"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.toString() != url) throw IOException("Unexpected fixture request")
            val attempt = requests.incrementAndGet()
            when (attempt) {
                1 -> {
                    firstStarted.countDown()
                    if (!releaseFirst.await(90, TimeUnit.SECONDS)) throw IOException("First gate timeout")
                    if (chain.call().isCanceled()) canceled.incrementAndGet()
                    throw IOException("Controlled cancellation")
                }
                2 -> {
                    secondStarted.countDown()
                    if (!releaseDenial.await(90, TimeUnit.SECONDS)) throw IOException("Denial gate timeout")
                }
                3 -> Unit
                else -> throw IOException("Unexpected repeated request")
            }
            val code = if (attempt == 2) 403 else 200
            val body = if (code == 200) "1\n00:00:00,000 --> 00:00:25,000\nİstanbul ışık\n" else ""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message(if (code == 200) "OK" else "Forbidden")
                .body(body.toResponseBody("application/x-subrip".toMediaType())).build()
        }.build()
        var player: MPVPlayer? = null
        fun external(tracks: Tracks) = tracks.groups.firstOrNull {
            it.type == C.TRACK_TYPE_TEXT && it.getTrackFormat(0).id == "file:0"
        }
        try {
            writeFixture(a)
            writeFixture(b)
            val itemA = MediaItem.Builder().setMediaId("A").setUri(Uri.fromFile(a))
                .setSubtitleConfigurations(listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(url))
                        .setLanguage("tur").setMimeType(MimeTypes.APPLICATION_SUBRIP)
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build(),
                )).build()
            val itemB = MediaItem.Builder().setMediaId("B").setUri(Uri.fromFile(b)).build()
            main {
                player = MPVPlayer(context, handleAudioFocus = false,
                    trackSelectionParameters = TrackSelectionParameters.Builder(context)
                        .setPreferredTextLanguage("tr-TR").build(),
                    videoOutput = "null", audioOutput = "audiotrack", hwDec = "no",
                    subtitleHttpClient = client)
                requireNotNull(player).addListener(object : Player.Listener {
                    override fun onTracksChanged(tracks: Tracks) {
                        if (external(tracks)?.isSelected == false) unselectedEvents.incrementAndGet()
                    }
                })
            }
            val engine = requireNotNull(player)
            fun load(item: MediaItem) = main {
                engine.setMediaItems(mutableListOf(item), 0, 0L)
                engine.playWhenReady = false
                engine.prepare()
            }
            fun ready(id: String): Boolean {
                check(engine.playerError == null)
                return engine.currentMediaItem?.mediaId == id &&
                    engine.playbackState == Player.STATE_READY &&
                    engine.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }
            }
            load(itemA)
            check(firstStarted.await(20, TimeUnit.SECONDS))
            await("A ready with pending subtitle") { ready("A") && external(engine.currentTracks)?.isSelected == true }
            load(itemB)
            await("B ready without A subtitle") { ready("B") && external(engine.currentTracks) == null }
            load(itemA)
            await("A reopened while first callback blocked") { ready("A") && external(engine.currentTracks)?.isSelected == true }
            check(requests.get() == 1)
            Log.i(TAG, "PASS A B A reentry before canceled callback")
            releaseFirst.countDown()
            check(secondStarted.await(20, TimeUnit.SECONDS)) { "Wanted request was not re-admitted" }
            check(canceled.get() == 1 && requests.get() == 2)
            Log.i(TAG, "PASS canceled callback re-admitted wanted request exactly once")
            var before = 0
            main {
                check(external(engine.currentTracks)?.isSelected == true)
                before = unselectedEvents.get()
            }
            releaseDenial.countDown()
            await("terminal denial clears published selection") {
                ready("A") && external(engine.currentTracks)?.isSelected == false &&
                    unselectedEvents.get() > before
            }
            check(requests.get() == 2)
            Log.i(TAG, "PASS terminal denial published unselected external track")
            main {
                val group = requireNotNull(external(engine.currentTracks)).mediaTrackGroup
                engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(group, 0)).build()
            }
            await("explicit retry selects actual native subtitle") {
                val group = external(engine.currentTracks)
                ready("A") && group?.isSelected == true &&
                    group.getTrackFormat(0).codecs == "subrip"
            }
            check(requests.get() == 3)
            Log.i(TAG, "PASS explicit retry loaded and selected native subtitle")
        } finally {
            releaseFirst.countDown()
            releaseDenial.countDown()
            try { main { player?.release() } } finally {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
                a.delete()
                b.delete()
            }
        }
    }

    private companion object { const val TAG = "eRKVISION.MpvSubtitleCancel" }
}
