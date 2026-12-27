package dev.jdtech.jellyfin.player.local.engine

import android.graphics.ImageFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.exo.buildMediaSourceFactory
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith

/** Actual HTTP via ADB reverse, fixed synthetic VOD only. No external network or DRM. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class SegmentedHttpInstrumentedTest {
    @Test fun actualHttpHlsAndDashDecodeSeekAndResume(): Unit = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val drain = HandlerThread("http-segmented-drain").apply { start() }
        var reader: ImageReader? = null
        var player: ExoPlayer? = null
        val images = AtomicInteger()
        val requests = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url
                if (request.method != "GET" || url.scheme != "http" ||
                    url.host != "127.0.0.1" || url.port != 18765 ||
                    !url.encodedPath.matches(Regex("/(hls|dash)/[A-Za-z0-9._-]+")) ||
                    url.query != null) {
                    throw IOException("Unexpected fixture request")
                }
                val response = chain.proceed(request)
                if (response.isSuccessful) requests.add(url.encodedPath)
                response
            }.build()
        try {
            val sink = ImageReader.newInstance(640, 360, ImageFormat.PRIVATE, 4)
            reader = sink
            sink.setOnImageAvailableListener({ source ->
                source.acquireLatestImage()?.use { images.incrementAndGet() }
            }, Handler(drain.looper))
            for ((kind, manifest) in listOf("hls" to "stream.m3u8", "dash" to "stream.mpd")) {
                val before = images.get()
                inst.runOnMainSync {
                    player = ExoPlayer.Builder(context)
                        .setMediaSourceFactory(buildMediaSourceFactory(context, client, playsDolbyVisionProfile7 = { false }))
                        .build().apply {
                            setVideoSurface(sink.surface)
                            setMediaItem(MediaItem.fromUri(Uri.parse("http://127.0.0.1:18765/$kind/$manifest")))
                            playWhenReady = true
                            prepare()
                        }
                }
                val engine = requireNotNull(player)
                suspend fun awaitPosition(min: Long, baseline: Int) {
                    withTimeout(35_000L) {
                        while (true) {
                            var matched = false
                            inst.runOnMainSync {
                                check(engine.playerError == null) {
                                    "$kind HTTP playback error: ${engine.playerError?.errorCodeName}"
                                }
                                check(engine.playbackState != Player.STATE_ENDED)
                                matched = engine.isPlaying && engine.videoSize.width == 640 &&
                                    engine.videoSize.height == 360 && engine.currentPosition >= min &&
                                    images.get() - baseline >= 5
                            }
                            if (matched) break
                            delay(100)
                        }
                    }
                }
                awaitPosition(1000, before)
                var afterSeek = 0
                inst.runOnMainSync {
                    check(engine.isCurrentMediaItemSeekable)
                    check(engine.duration in 15_900L..16_100L)
                    engine.seekTo(8000L)
                    afterSeek = images.get()
                }
                awaitPosition(9000, afterSeek)
                inst.runOnMainSync { engine.release(); player = null }
                val fetched = requests.filter { it.startsWith("/$kind/") }.toSet()
                check("/$kind/$manifest" in fetched)
                if (kind == "hls") {
                    check(fetched.count { it.endsWith(".ts") } >= 2)
                } else {
                    check(fetched.any { it.startsWith("/dash/init-") && it.endsWith(".m4s") })
                    check(fetched.count { it.startsWith("/dash/chunk-") && it.endsWith(".m4s") } >= 2)
                }
                android.util.Log.i("eRKVISION.SegmentedHttpFixture",
                    "PASS $kind HTTP manifest and segments decoded 640x360; seek resumed beyond 9000ms")
            }
        } finally {
            inst.runOnMainSync { player?.release() }
            reader?.setOnImageAvailableListener(null, null)
            drain.quitSafely()
            drain.join(5000)
            reader?.close()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
