package dev.jdtech.jellyfin.player.local.engine.mpv

import androidx.media3.common.MimeTypes
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class MpvSubtitleRequestTest {
    private fun files(url: String) = MpvSubtitleFiles().apply {
        reset(
            listOf(MpvSubtitleFiles.SubtitleFile(
                url = url,
                title = "Fixture",
                language = "tur",
                mimeType = MimeTypes.APPLICATION_SUBRIP,
                forced = false,
                default = true,
            )),
            preferredLanguage = null,
        )
    }

    @Test
    fun `invalid remote URLs terminate without leaving a pending download`() {
        for (url in listOf("http://", "https://example.invalid:99999/sub.srt", "http://[::1")) {
            val files = files(url)
            assertEquals(listOf(url), files.toFetch())
            assertTrue(files.isWaitingFor(0))
            assertNull(MPVPlayer.admitSubtitleRequest(url, files))
            assertFalse(files.isWaitingFor(0))
            assertEquals(emptyList(), files.toFetch())
            files.select(files.id(0))
            assertEquals(listOf(url), files.toFetch(), "explicit pick clears the terminal state")
            assertNull(MPVPlayer.admitSubtitleRequest(url, files))
            assertFalse(files.isWaitingFor(0))
            assertEquals(emptyList(), files.toFetch())
        }
    }

    @Test
    fun `valid request preserves its URL and becomes in flight only after admission`() {
        val url = "https://example.invalid/sub.srt?fixture=a%2Fb"
        val files = files(url)
        val request = assertNotNull(MPVPlayer.admitSubtitleRequest(url, files))
        assertEquals(url, request.url.toString())
        assertEquals("GET", request.method)
        assertEquals(emptyList(), files.toFetch())
        assertTrue(files.isWaitingFor(0))
        files.downloadCanceled(url)
        assertEquals(listOf(url), files.toFetch(), "cancel releases in-flight admission")
    }
}
