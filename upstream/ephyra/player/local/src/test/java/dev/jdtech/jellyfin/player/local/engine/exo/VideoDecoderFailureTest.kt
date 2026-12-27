package dev.jdtech.jellyfin.player.local.engine.exo

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import dev.jdtech.jellyfin.player.local.engine.EnginePlayer
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class VideoDecoderFailureTest {
    private val video = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build()
    private val audio = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()
    private val decoderCode = PlaybackException.ERROR_CODE_DECODING_FAILED

    private fun rendererError(
        format: Format? = video,
        index: Int = 0,
        code: Int = decoderCode,
    ): ExoPlaybackException = ExoPlaybackException.createForRenderer(
        IllegalStateException("fixture"), "fixture-renderer", index, format,
        C.FORMAT_HANDLED, null, false, code,
    )

    private fun player(
        current: ExoPlaybackException?,
        types: List<Int> = listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO),
    ): ExoPlayer = Proxy.newProxyInstance(
        ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getPlayerError" -> current
            "getRendererCount" -> types.size
            "getRendererType" -> types[(args ?: error("missing index"))[0] as Int]
            else -> error("Unexpected player method: ${method.name}")
        }
    } as ExoPlayer

    @Test fun currentVideoRendererDecoderErrorsAreCandidates() {
        for (code in listOf(decoderCode, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)) {
            val error = rendererError(code = code)
            assertTrue(isCurrentExoVideoDecoderFailure(player(error), error))
        }
    }

    @Test fun staleOrAbsentPlayerErrorIsRejected() {
        val old = rendererError()
        assertFalse(isCurrentExoVideoDecoderFailure(player(rendererError()), old))
        assertFalse(isCurrentExoVideoDecoderFailure(player(null), old))
    }

    @Test fun audioMissingFormatAndInconsistentRendererTypeAreRejected() {
        for (error in listOf(rendererError(audio, 1), rendererError(null),
            rendererError(video, 1), rendererError(audio, 0))) {
            assertFalse(isCurrentExoVideoDecoderFailure(player(error), error))
        }
    }

    @Test fun invalidRendererIndicesAreRejectedWithoutLookup() {
        for (index in listOf(-1, 2, Int.MAX_VALUE)) {
            val error = rendererError(index = index)
            assertFalse(isCurrentExoVideoDecoderFailure(player(error), error))
        }
    }

    @Test fun nonDecoderAndNonRendererErrorsAreRejected() {
        for (code in listOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)) {
            val error = rendererError(code = code)
            assertFalse(isCurrentExoVideoDecoderFailure(player(error), error))
        }
        val source = ExoPlaybackException.createForSource(IOException("fixture"), decoderCode)
        assertFalse(isCurrentExoVideoDecoderFailure(player(source), source))
    }

    @Test fun otherEnginesFailClosedWithoutReadingPlayer() {
        val engine = object : EnginePlayer {
            override val player: Player get() = error("Unexpected player access")
            override fun setSubtitleDelayMs(delayMs: Int) = Unit
        }
        assertFalse(engine.isCurrentVideoDecoderFailure(rendererError()))
    }
}
