package dev.jdtech.jellyfin.player.local.mapping

import androidx.media3.common.PlaybackException

/**
 * CE (#450): media3's error codes of a lost connection, the ones `NetworkRecovery` waits for the
 * network on. They were the rule's own set until #970 (step 18) moved them here, so the rule
 * imports no media3 (R27).
 */
val NETWORK_ERROR_CODES: Set<Int> =
    setOf(
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    )

/**
 * Only the reproduced decoder initialization/decoding failures are eligible candidates.
 * The engine adapter must independently establish that this is a VIDEO renderer error;
 * the generic Media3 code is also used by audio decoders.
 */
internal fun isEngineChangeDecoderCandidate(errorCode: Int, videoRendererVerified: Boolean): Boolean =
    videoRendererVerified && errorCode in setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
    )
