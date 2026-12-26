package dev.jdtech.jellyfin.core.presentation.household

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Android route prediction and selected track UI, not a physical route transition. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class LocalAudioDiagnosticsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun waitText(value: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(value).performScrollTo().assertIsDisplayed()
    }

    @Test fun actualSelectionAndRoutePanelReopen() {
        val context = inst.targetContext
        val file = File.createTempFile("audio-diagnostic-", ".mka", context.cacheDir)
        var player: ExoPlayer? = null
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        try {
            inst.context.assets.open("audio-diagnostic.mka").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            inst.runOnMainSync {
                player = ExoPlayer.Builder(context).build().apply {
                    playWhenReady = false
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                    prepare()
                }
            }
            val engine = requireNotNull(player)
            compose.waitUntil(25_000) {
                var ready = false
                inst.runOnMainSync {
                    check(engine.playerError == null)
                    ready = engine.playbackState == Player.STATE_READY &&
                        engine.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.sumOf { it.length } == 2
                }
                ready
            }
            fun select(channels: Int) {
                inst.runOnMainSync {
                    val choices = engine.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { g ->
                        (0 until g.length).filter { g.getTrackFormat(it).channelCount == channels && g.isTrackSupported(it) }
                            .map { g to it }
                    }
                    val (group, index) = choices.single()
                    engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
                }
                compose.waitUntil(15_000) {
                    var selected = false
                    inst.runOnMainSync {
                        check(engine.playerError == null)
                        selected = selectedAudioFormat(engine.currentTracks)?.channelCount == channels
                    }
                    selected
                }
            }
            select(2)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            compose.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    ErkHouseholdTheme {
                        Surface {
                            Column(Modifier.verticalScroll(rememberScrollState())) { LocalAudioDiagnostics(engine) }
                        }
                    }
                }
            }
            val show = context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_show)
            val hide = context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_hide)
            val warning = context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_not_verified)
            fun selectedText(channels: Int) = context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_selected,
                "audio/flac · $channels ch · 48000 Hz")
            fun routeText(): String {
                val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val attributes = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build()
                val types = runCatching { manager.getAudioDevicesForAttributes(attributes).map { it.type } }.getOrNull()
                val labels = anticipatedRouteLabels(types)
                return context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_anticipated_route,
                    labels?.joinToString(", ") ?: context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_unknown))
            }
            compose.onNodeWithText(show).performClick()
            waitText(selectedText(2))
            waitText(routeText())
            waitText(warning)
            waitText(context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_direct_unknown))
            Log.i(TAG, "PASS actual open stereo selected and separate predicted route; AVR unverified")
            select(6)
            waitText(selectedText(6))
            compose.onNodeWithText(selectedText(2)).assertDoesNotExist()
            Log.i(TAG, "PASS actual selected track changed while panel open")
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.CREATED }
            val unknownSelection = context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_selected,
                context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_unknown))
            val unknownRoute = context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_anticipated_route,
                context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_unknown))
            waitText(unknownSelection)
            waitText(unknownRoute)
            waitText(context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_inventory_unknown))
            compose.onNodeWithText(selectedText(6)).assertDoesNotExist()
            select(2)
            // Cross the periodic route refresh interval while the lifecycle remains stopped.
            Thread.sleep(2200)
            compose.waitForIdle()
            compose.onNodeWithText(unknownRoute).assertExists()
            compose.onNodeWithText(context.getString(dev.jdtech.jellyfin.core.R.string.erk_audio_inventory_unknown)).assertExists()
            compose.onNodeWithText(unknownSelection).assertExists()
            compose.onNodeWithText(selectedText(2)).assertDoesNotExist()
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            waitText(selectedText(2))
            waitText(routeText())
            compose.onNodeWithText(unknownSelection).assertDoesNotExist()
            Log.i(TAG, "PASS stopped lifecycle clears evidence and restart refreshes selected track")
            select(6)
            waitText(selectedText(6))
            compose.onNodeWithText(hide).performScrollTo().performClick()
            compose.onNodeWithText(warning).assertDoesNotExist()
            compose.onNodeWithText(selectedText(6)).assertDoesNotExist()
            select(2)
            compose.onNodeWithText(show).performScrollTo().performClick()
            waitText(selectedText(2))
            waitText(routeText())
            waitText(warning)
            compose.onNodeWithText(selectedText(6)).assertDoesNotExist()
            compose.onNodeWithText(hide).performScrollTo().performClick()
            Log.i(TAG, "PASS actual closed selection change and reopen without stale format")
        } finally {
            inst.runOnMainSync {
                if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                    owner.lifecycle.currentState = Lifecycle.State.DESTROYED
                }
                player?.release()
            }
            file.delete()
        }
    }

    private companion object { const val TAG = "eRKVISION.AudioPanel" }
}
