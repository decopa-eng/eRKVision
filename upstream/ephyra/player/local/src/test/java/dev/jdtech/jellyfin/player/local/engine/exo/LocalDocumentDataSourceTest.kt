package dev.jdtech.jellyfin.player.local.engine.exo

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@OptIn(UnstableApi::class)
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class LocalDocumentDataSourceTest {
    private val blocked = listOf(
        "http://fixture.invalid/video", "https://fixture.invalid/video",
        "udp://127.0.0.1:12345", "rtmp://fixture.invalid/video",
        "rtsp://fixture.invalid/video", "smb://fixture.invalid/video",
        "data:text/plain,example", "/unqualified/video", "FILE:///video",
    )

    private fun item(uri: String) = MediaItem.fromUri(uri)

    private fun factory(localOnly: Boolean) = buildMediaSourceFactory(
        RuntimeEnvironment.getApplication(), OkHttpClient(), { false }, localDocumentOnly = localOnly,
    )

    @Test fun rejectsEveryNonLocalOpenBeforeDelegation() {
        var opens = 0
        val delegate = object : DataSource by ByteArrayDataSource(byteArrayOf(1)) {
            override fun open(dataSpec: DataSpec): Long {
                opens++
                error("Rejected URI reached delegate")
            }
        }
        val source = LocalDocumentDataSource(delegate)
        for (uri in blocked) {
            assertFailsWith<IOException> { source.open(DataSpec(Uri.parse(uri))) }
            source.close()
        }
        assertEquals(0, opens)
    }

    @Test fun forwardsExactLocalDataSpecAndReadsBytes() {
        for (uri in listOf("content://fixture/video", "file:///private/video")) {
            val backing = ByteArrayDataSource(byteArrayOf(1, 2, 3))
            val spec = DataSpec(Uri.parse(uri))
            val delegate = object : DataSource by backing {
                override fun open(dataSpec: DataSpec): Long {
                    assertSame(spec, dataSpec)
                    return backing.open(dataSpec)
                }
            }
            val source = LocalDocumentDataSource(delegate)
            try {
                assertEquals(3L, source.open(spec))
                val buffer = ByteArray(3)
                assertEquals(3, source.read(buffer, 0, buffer.size))
                assertEquals(listOf<Byte>(1, 2, 3), buffer.toList())
            } finally { source.close() }
        }
    }

    @Test fun sourceFactoryRejectsRemoteMediaAndSidecarBeforeCreation() {
        val local = factory(true)
        for (uri in blocked) {
            assertFailsWith<IllegalArgumentException> { local.createMediaSource(item(uri)) }
        }
        for (uri in blocked) {
            val subtitle = MediaItem.SubtitleConfiguration.Builder(Uri.parse(uri))
                .setMimeType(MimeTypes.APPLICATION_SUBRIP).build()
            val withSubtitle = item("content://fixture/video").buildUpon()
                .setSubtitleConfigurations(listOf(subtitle)).build()
            assertFailsWith<IllegalArgumentException> { local.createMediaSource(withSubtitle) }
        }
    }

    @Test fun sourceFactoryAllowsLocalMediaAndImportedSubtitle() {
        val local = factory(true)
        val subtitle = MediaItem.SubtitleConfiguration.Builder(Uri.parse("file:///private/sidecar.srt"))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP).build()
        val media = item("content://fixture/video.mp4").buildUpon()
            .setSubtitleConfigurations(listOf(subtitle)).build()
        local.createMediaSource(media)
        local.createMediaSource(item("file:///private/video.mp4"))
    }

    @Test fun sourceFactoryRejectsDrmAndAdsEvenOnLocalMedia() {
        val local = factory(true)
        val base = item("content://fixture/video.mp4")
        val drm = MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
            .setLicenseUri("https://fixture.invalid/license").build()
        val ads = MediaItem.AdsConfiguration.Builder(Uri.parse("https://fixture.invalid/ads")).build()
        assertFailsWith<IllegalArgumentException> {
            local.createMediaSource(base.buildUpon().setDrmConfiguration(drm).build())
        }
        assertFailsWith<IllegalArgumentException> {
            local.createMediaSource(base.buildUpon().setAdsConfiguration(ads).build())
        }
    }

    @Test fun ordinaryJellyfinFactoryStillAdmitsHttpMediaAndSubtitles() {
        val network = factory(false)
        val subtitle = MediaItem.SubtitleConfiguration.Builder(Uri.parse("https://fixture.invalid/sub.srt"))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP).build()
        network.createMediaSource(item("https://fixture.invalid/video.mp4").buildUpon()
            .setSubtitleConfigurations(listOf(subtitle)).build())
    }
}
