package dev.jdtech.jellyfin.player.local.engine

import android.graphics.ImageFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.exo.buildMediaSourceFactory
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Local synthetic VOD manifests through the production media-source factory.
 * No external network, adaptive bitrate, DRM, live or physical-output claim.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class SegmentedVideoInstrumentedTest {
    @Test fun actualHlsAndDashDecodeSeekAndResume(): Unit = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val root = File(context.cacheDir, "segmented-" + java.util.UUID.randomUUID())
        val drain = HandlerThread("segmented-image-drain").apply { start() }
        var reader: ImageReader? = null
        var player: ExoPlayer? = null
        val images = AtomicInteger()
        val networkAttempts = AtomicInteger()
        try {
            val client = OkHttpClient.Builder().addInterceptor {
                networkAttempts.incrementAndGet()
                throw IOException("Network forbidden in synthetic fixture")
            }.build()
            val sink = ImageReader.newInstance(640, 360, ImageFormat.PRIVATE, 4)
            reader = sink
            sink.setOnImageAvailableListener({ source ->
                source.acquireLatestImage()?.use { images.incrementAndGet() }
            }, Handler(drain.looper))
            for ((kind, filename) in listOf("hls" to "stream.m3u8", "dash" to "stream.mpd")) {
                val dir = File(root, kind)
                check(dir.mkdirs())
                val names = requireNotNull(inst.context.assets.list("segmented/$kind"))
                check(filename in names && names.size >= 5)
                for (name in names) {
                    require(name.matches(Regex("[A-Za-z0-9._-]+")) && name != "." && name != "..")
                    inst.context.assets.open("segmented/$kind/$name").use { src ->
                        File(dir, name).outputStream().use { dst -> src.copyTo(dst) }
                    }
                }
                val before = images.get()
                inst.runOnMainSync {
                    val factory = buildMediaSourceFactory(context, client, playsDolbyVisionProfile7 = { false })
                    assertTrue(C.CONTENT_TYPE_HLS in factory.supportedTypes)
                    assertTrue(C.CONTENT_TYPE_DASH in factory.supportedTypes)
                    player = ExoPlayer.Builder(context).setMediaSourceFactory(factory).build().apply {
                        setVideoSurface(sink.surface)
                        setMediaItem(MediaItem.fromUri(Uri.fromFile(File(dir, filename))))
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
                                    "$kind playback error: ${engine.playerError?.errorCodeName}"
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
                assertTrue(networkAttempts.get() == 0)
                android.util.Log.i("eRKVISION.SegmentedFixture",
                    "PASS $kind decoded 640x360 and seek resumed beyond 9000ms")
            }
        } finally {
            inst.runOnMainSync { player?.release() }
            reader?.setOnImageAvailableListener(null, null)
            drain.quitSafely()
            drain.join(5000)
            reader?.close()
            root.deleteRecursively()
        }
    }
}
