package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import dev.jdtech.jellyfin.player.local.engine.mpv.MpvSubtitleFiles
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@OptIn(ExperimentalCoroutinesApi::class)
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class EngineChangeLiveTest {
    private val hevc = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265)
        .setWidth(1920).setHeight(1080).build()

    private fun group(format: Format, selected: Boolean = true, supported: Boolean = true) =
        Tracks.Group(TrackGroup(format), false, intArrayOf(if (supported) C.FORMAT_HANDLED
            else C.FORMAT_UNSUPPORTED_TYPE), booleanArrayOf(selected))

    private fun player(tracks: Tracks): Player = Proxy.newProxyInstance(
        Player::class.java.classLoader, arrayOf(Player::class.java),
    ) { _, method, _ ->
        if (method.name == "getCurrentTracks") tracks else error("Unexpected player method")
    } as Player

    @Test fun originalInventoryRejectsMissingVideoAudioSubtitlesAndOtherDimensions() {
        assertTrue(hasSilentVideoInventory(player(Tracks(listOf(group(hevc, false)))), false))
        for (tracks in listOf(Tracks.EMPTY,
            Tracks(listOf(group(hevc), group(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()))),
            Tracks(listOf(group(hevc), group(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()))),
            Tracks(listOf(group(hevc.buildUpon().setWidth(3840).build()))))) {
            assertFalse(hasSilentVideoInventory(player(tracks), false))
        }
    }

    @Test fun actualMpvParserMustExposeExactlyOneSelectedSupportedHevcVideo() {
        val video = """{"id":1,"type":"video","codec":"hevc","selected":true,"demux-w":1920,"demux-h":1080}"""
        fun parsed(json: String) = player(MPVPlayer.getTracks(json, MpvSubtitleFiles()))
        assertTrue(hasSilentVideoInventory(parsed("[$video]"), true))
        assertFalse(hasSilentVideoInventory(parsed("[${video.replace("true", "false")}]"), true))
        assertFalse(hasSilentVideoInventory(parsed("[${video.replace("hevc", "h264")}]"), true))
        assertFalse(hasSilentVideoInventory(parsed("""[$video,{"id":2,"type":"audio","codec":"aac"}]"""), true))
        val format = hevc.buildUpon().setSampleMimeType("video/hevc").build()
        assertFalse(hasSilentVideoInventory(player(Tracks(listOf(group(format, supported = false)))), true))
    }

    @Test fun sharedMediaItemBuilderPreservesDirectAndTranscodeTransport() {
        val item = PlayerItem("Movie", "0f8fad5b-d9cb-469f-a165-70867728950e".toItemId(), "source".toMediaSourceId(), 0L,
            mediaSourceUri = "https://example.test/video", videoFrameRate = 24f)
        val direct = item.buildPlaybackMediaItem(null, emptyList())
        assertEquals(item.itemId.asString(), direct.mediaId)
        assertEquals(item.mediaSourceUri, direct.localConfiguration?.uri.toString())
        assertEquals(null, direct.localConfiguration?.mimeType)
        val subtitle = MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse("file:///tmp/sub.srt"))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP).build()
        val hls = item.copy(isTranscoded = true).buildPlaybackMediaItem(null, listOf(subtitle))
        assertEquals(MimeTypes.APPLICATION_M3U8, hls.localConfiguration?.mimeType)
        assertEquals(subtitle, hls.localConfiguration?.subtitleConfigurations?.singleOrNull())
    }

    private fun failure() = PlaybackException("fixture", null, PlaybackException.ERROR_CODE_DECODING_FAILED)

    @Test fun cancelledRecoveryReportsCurrentErrorOnceAfterCleanup() = runTest {
        val live = EngineChangeLive(this, StandardTestDispatcher(testScheduler))
        val order = mutableListOf<String>()
        val intercepted = failure()
        assertTrue(live.launchRecovery(intercepted, { true }, { order += "report" }) {
            try { awaitCancellation() } finally { order += "cleanup" }
        })
        runCurrent()
        live.invalidate()
        live.invalidate()
        assertFalse(live.launchRecovery(intercepted, { true }, { order += "duplicate" }) {
            error("Duplicate recovery must not start")
        })
        runCurrent()
        assertEquals(listOf("cleanup", "report"), order)
        live.close()
    }

    @Test fun cancellationBeforeRecoveryStartsStillReportsButNotAfterSessionClose() = runTest {
        val live = EngineChangeLive(this, StandardTestDispatcher(testScheduler))
        var reports = 0
        assertTrue(live.launchRecovery(failure(), { true }, { reports++ }) {
            error("Cancelled work must not start")
        })
        live.invalidate()
        runCurrent()
        assertEquals(1, reports)
        assertTrue(live.launchRecovery(failure(), { true }, { reports++ }) {
            awaitCancellation()
        })
        live.close()
        runCurrent()
        assertEquals(1, reports)
    }

    @Test fun supersededErrorAndSuccessfulOrClosedTransferDoNotReport() = runTest {
        val live = EngineChangeLive(this, StandardTestDispatcher(testScheduler))
        var reports = 0
        assertTrue(live.launchRecovery(failure(), { false }, { reports++ }) {
            EngineChangeTransaction.Outcome.Superseded
        })
        runCurrent()
        for (result in listOf(EngineChangeTransaction.Outcome.Committed,
            EngineChangeTransaction.Outcome.SessionClosed)) {
            assertTrue(live.launchRecovery(failure(), { true }, { reports++ }) { result })
            runCurrent()
        }
        assertEquals(0, reports)
        assertTrue(live.launchRecovery(failure(), { true }, { reports++ }) {
            EngineChangeTransaction.Outcome.Superseded
        })
        runCurrent()
        assertEquals(1, reports)
        live.close()
    }
}
