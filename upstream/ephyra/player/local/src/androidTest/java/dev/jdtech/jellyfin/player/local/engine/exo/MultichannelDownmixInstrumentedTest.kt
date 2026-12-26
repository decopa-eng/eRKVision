package dev.jdtech.jellyfin.player.local.engine.exo

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.PI
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit synthetic 5.1 PCM fixture, not a general decoder channel-layout policy. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MultichannelDownmixInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    private class Probe(private val channels: Int) : TeeAudioProcessor.AudioBufferSink {
        private val samples = ShortArray(48000 * channels * 3)
        private var count = 0
        private var valid = false
        @Synchronized override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            valid = sampleRateHz == 48000 && channelCount == channels && encoding == C.ENCODING_PCM_16BIT
            count = 0
        }
        @Synchronized override fun handleBuffer(buffer: ByteBuffer) {
            if (!valid) return
            val source = buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
            val n = minOf(source.remaining(), samples.size - count)
            source.get(samples, count, n)
            count += n
        }
        @Synchronized fun snapshot() = samples.copyOf(count)
    }

    // Independent tone correlation: each channel must contain its expected unique frequency.
    private fun amplitude(samples: ShortArray, channel: Int, frequency: Int): Double {
        val frames = 4800
        var re = 0.0
        var im = 0.0
        for (i in 0 until frames) {
            val angle = 2 * PI * frequency * i / 48000
            val sample = samples[i * 6 + channel].toDouble()
            re += sample * cos(angle)
            im += sample * sin(angle)
        }
        return 2 * kotlin.math.hypot(re, im) / frames
    }

    @Test fun actualSixChannelPcmToStereoMatrix() {
        val context = inst.targetContext
        val file = File.createTempFile("six-channel-", ".wav", context.cacheDir)
        val before = Probe(6)
        val after = Probe(2)
        // Fixture layout only: FL, FR, FC, LFE, BL, BR. Deliberately omit LFE.
        // Dyadic weights have exact binary representation and per-output sum 7/8.
        val matrix = floatArrayOf(.5f, 0f, 0f, .5f, .25f, .25f, 0f, 0f, .125f, 0f, 0f, .125f)
        val processor = ChannelMixingAudioProcessor().apply {
            putChannelMixingMatrix(ChannelMixingMatrix(6, 2, matrix))
        }
        var player: ExoPlayer? = null
        var advancing = false
        try {
            inst.context.assets.open("six-channel-pcm.wav").use { source ->
                file.outputStream().use { source.copyTo(it) }
            }
            val factory = object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                    enableAudioOutputPlaybackParams: Boolean): AudioSink =
                    DefaultAudioSink.Builder(context).setEnableFloatOutput(false)
                        .setAudioProcessors(arrayOf(TeeAudioProcessor(before), processor, TeeAudioProcessor(after))).build()
            }
            inst.runOnMainSync {
                player = ExoPlayer.Builder(context, factory).build().apply {
                    setAudioAttributes(AudioAttributes.DEFAULT, false)
                    addAnalyticsListener(object : AnalyticsListener {
                        override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime,
                            playoutStartSystemTimeMs: Long) { advancing = true }
                    })
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                    playWhenReady = true
                    prepare()
                }
            }
            val engine = requireNotNull(player)
            val deadline = SystemClock.elapsedRealtime() + 20_000
            var complete = false
            while (SystemClock.elapsedRealtime() < deadline) {
                inst.runOnMainSync {
                    check(engine.playerError == null)
                    complete = engine.isPlaying && advancing && engine.currentPosition >= 2000
                }
                if (complete) break
                Thread.sleep(50)
            }
            check(complete)
            inst.runOnMainSync { engine.pause() }
            val src = before.snapshot()
            val dst = after.snapshot()
            val frames = minOf(src.size / 6, dst.size / 2, 48000 * 2)
            check(frames >= 48000)
            val frequencies = intArrayOf(300, 500, 700, 900, 1100, 1300)
            for (channel in frequencies.indices) {
                for (tone in frequencies.indices) {
                    val measured = amplitude(src, channel, frequencies[tone])
                    check(if (channel == tone) measured in 7800.0..8600.0 else measured < 100.0) {
                        "Input channel/tone mismatch: $channel/$tone amplitude=$measured"
                    }
                }
            }
            Log.i(TAG, "PASS six distinct PCM input channel tones")
            var maxError = 0
            var peak = 0
            for (i in 0 until frames) {
                val k = i * 6
                val left = (4 * src[k].toInt() + 2 * src[k + 2].toInt() + src[k + 4].toInt()) / 8
                val right = (4 * src[k + 1].toInt() + 2 * src[k + 2].toInt() + src[k + 5].toInt()) / 8
                maxError = maxOf(maxError, abs(dst[2 * i].toInt() - left), abs(dst[2 * i + 1].toInt() - right))
                peak = maxOf(peak, abs(dst[2 * i].toInt()), abs(dst[2 * i + 1].toInt()))
            }
            check(maxError <= 2 && peak in 1..32766) { "Matrix error=$maxError peak=$peak" }
            Log.i(TAG, "PASS actual stereo matrix frames=$frames max_error=$maxError peak=$peak")
        } finally {
            inst.runOnMainSync { player?.release() }
            file.delete()
        }
    }

    private companion object { const val TAG = "eRKVISION.Downmix" }
}
