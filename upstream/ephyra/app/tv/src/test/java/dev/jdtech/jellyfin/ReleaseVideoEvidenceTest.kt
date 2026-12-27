package dev.jdtech.jellyfin

import android.util.Log
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseVideoEvidenceTest {
    private val tag = "eRKVISION.VideoEvidence"

    @Test
    fun onlyStructuredVideoObservationsAreAllowedAtInfo() {
        for (message in listOf("decoder_initialized name=c2.android.avc.decoder",
            "decoder_input size=1280x720", "reported_video_size size=640x360",
            "decoder_input size=unknown", "first_frame_observed")) {
            assertTrue(releaseVideoEvidenceAllowed(tag, Log.INFO, message))
        }
    }

    @Test
    fun generalInfoAndOtherPrioritiesRemainExcluded() {
        assertFalse(releaseVideoEvidenceAllowed("other", Log.INFO, "first_frame_observed"))
        assertFalse(releaseVideoEvidenceAllowed(null, Log.INFO, "first_frame_observed"))
        assertFalse(releaseVideoEvidenceAllowed(tag, Log.DEBUG, "first_frame_observed"))
        assertFalse(releaseVideoEvidenceAllowed(tag, Log.INFO, "session started"))
    }

    @Test
    fun malformedAndPotentiallySensitiveMessagesAreRejected() {
        for (message in listOf("decoder_initialized name=https://host/path?api_key=synthetic",
            "decoder_initialized name=" + "a".repeat(129), "decoder_input size=0x720",
            "reported_video_size size=1280x720 token=synthetic", "first_frame_observed\nextra",
            "decoder_initialized name=codec\nfirst_frame_observed")) {
            assertFalse(releaseVideoEvidenceAllowed(tag, Log.INFO, message))
        }
    }
}
