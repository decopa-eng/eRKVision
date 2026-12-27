package dev.jdtech.jellyfin.player.local.mapping

import androidx.media3.common.PlaybackException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/** #970 (step 18): the codes `NetworkRecovery` held itself before R27, unchanged. */
class PlaybackErrorsTest {
    @Test
    fun `a failed connection and a timeout are the network errors`() {
        assertEquals(
            setOf(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            ),
            NETWORK_ERROR_CODES,
        )
    }
    @Test fun onlyVerifiedVideoDecoderFailuresAreEngineChangeCandidates() {
        for (code in listOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED)) {
            assertTrue(isEngineChangeDecoderCandidate(code, true))
            assertFalse(isEngineChangeDecoderCandidate(code, false))
        }
        for (code in listOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_UNSPECIFIED)) {
            assertFalse(isEngineChangeDecoderCandidate(code, true))
        }
    }
}
