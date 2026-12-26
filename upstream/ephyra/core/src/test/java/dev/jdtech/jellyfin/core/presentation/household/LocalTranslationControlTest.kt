package dev.jdtech.jellyfin.core.presentation.household

import android.app.Application
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@OptIn(UnstableApi::class)
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class LocalTranslationControlTest {
    private val video=Uri.parse("content://fixture/video")
    private val subtitle=Uri.parse("file:///fixture/original.srt")
    private val source=ExternalSubtitle("Original","en",subtitle,MimeTypes.APPLICATION_SUBRIP)
    private fun config(id:String="erkvision-local-sidecar",uri:Uri=subtitle,mime:String=MimeTypes.APPLICATION_SUBRIP)=
        MediaItem.SubtitleConfiguration.Builder(uri).setId(id).setMimeType(mime).build()
    private fun item(vararg tracks:MediaItem.SubtitleConfiguration,uri:Uri=video,id:String="media")=
        MediaItem.Builder().setUri(uri).setMediaId(id).setSubtitleConfigurations(tracks.toList()).build()

    @Test fun exactCapturedItemAndOriginalSrtAreAccepted() {
        val captured=item(config())
        assertTrue(localTranslationTargetMatches(captured,captured.buildUpon().build(),video,source))
    }

    @Test fun changedOrMissingMediaSelectionIsRejected() {
        val captured=item(config())
        assertFalse(localTranslationTargetMatches(captured,item(config(),uri=Uri.parse("content://fixture/other")),video,source))
        assertFalse(localTranslationTargetMatches(captured,item(config(),id="other"),video,source))
        assertFalse(localTranslationTargetMatches(captured,null,video,source))
        assertFalse(localTranslationTargetMatches(null,captured,video,source))
        assertFalse(localTranslationTargetMatches(captured,captured,Uri.parse("content://fixture/other"),source))
    }

    @Test fun missingDuplicateOrChangedOriginalTrackIsRejected() {
        for (candidate in listOf(item(),item(config(),config()),item(config(uri=Uri.parse("file:///fixture/other.srt"))),
            item(config(mime=MimeTypes.TEXT_VTT)),item(config(id="other")))) {
            assertFalse(localTranslationTargetMatches(candidate,candidate,video,source))
        }
    }

    @Test fun alreadyTranslatedOrChangedTrackConfigurationIsRejected() {
        val captured=item(config())
        val changed=item(config(),config(id="erkvision-drift-corrected"))
        val translated=item(config(),config(id="erkvision-translated-tr"))
        assertFalse(localTranslationTargetMatches(captured,changed,video,source))
        assertFalse(localTranslationTargetMatches(translated,translated,video,source))
    }
}
