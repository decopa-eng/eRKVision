package dev.jdtech.jellyfin.player.local.engine.exo

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.port.DeviceCodecs
import dev.jdtech.jellyfin.player.local.engine.EngineDefaults
import dev.jdtech.jellyfin.player.local.engine.LocalVideoTelemetry
import dev.jdtech.jellyfin.player.local.engine.EnginePlayer
import dev.jdtech.jellyfin.player.local.engine.PlayerEngine
import dev.jdtech.jellyfin.player.local.engine.PlayerEngineConfig
import dev.jdtech.jellyfin.player.local.engine.SessionAudioProcessing
import dev.jdtech.jellyfin.player.local.engine.SessionAudioDelayPreview
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import javax.inject.Inject

/** ExoPlayer, with the platform decoders first and ffmpeg behind them (#764). */
class ExoEngine
@Inject
constructor(
    private val application: Application,
    private val appPreferences: AppPreferences,
    private val deviceCodecs: DeviceCodecs,
) : PlayerEngine {
    override val id = PlayerEngineId.EXOPLAYER

    override fun create(config: PlayerEngineConfig): EnginePlayer {
        require(config.audioDelayPreview == SessionAudioDelayPreview.DISABLED) {
            "Audio delay preview is not supported by ExoPlayer"
        }
        val trackSelector = EngineDefaults.trackSelector(application, appPreferences)
        val enhancement = when (config.audioProcessing) {
            SessionAudioProcessing.PRESERVE_OUTPUT -> null
            SessionAudioProcessing.PCM_NIGHT -> StereoEnhancementAudioProcessor(StereoEnhancement.NIGHT, false)
            SessionAudioProcessing.PCM_CENTRE -> StereoEnhancementAudioProcessor(StereoEnhancement.CENTRE_EMPHASIS, false)
        }
        if (enhancement != null) {
            // PCM processing must not compete with hardware-tunneled playback.
            trackSelector.setParameters(trackSelector.buildUponParameters().setTunnelingEnabled(false))
        }
        val audioDecoderFallback =
            AudioDecoderFallback(
                build = Build.FINGERPRINT,
                broken = appPreferences.getValue(appPreferences.playerBrokenAudioDecoders),
                isTv = application.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK),
                onBrokenChanged = {
                    appPreferences.setValue(appPreferences.playerBrokenAudioDecoders, it)
                },
            )
        val audioAttributes = EngineDefaults.audioAttributes()

        // ON (not PREFER) so the platform MediaCodec decodes audio ahead of the
        // bundled ffmpeg extension: only the platform pipeline does Atmos spatial
        // audio and E-AC-3/Atmos passthrough over HDMI, and it costs less battery.
        // ffmpeg always decodes to PCM. It picks up what no platform decoder
        // handles, and what a broken one fails on, see AudioDecoderFallback.
        val renderersFactory =
            object : DefaultRenderersFactory(application) {
                    override fun buildAudioSink(
                        context: Context,
                        enableFloatOutput: Boolean,
                        enableAudioOutputPlaybackParams: Boolean,
                    ): AudioSink? {
                        // Preserve the exact upstream sink for every existing caller.
                        val processor = enhancement ?: return super.buildAudioSink(
                            context, enableFloatOutput, enableAudioOutputPlaybackParams,
                        )
                        return DefaultAudioSink.Builder(context)
                            .setEnableFloatOutput(enableFloatOutput)
                            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                            .setAudioProcessors(arrayOf(processor))
                            .build()
                    }

                    override fun buildTextRenderers(
                        context: Context,
                        output: TextOutput,
                        outputLooper: Looper,
                        extensionRendererMode: Int,
                        out: ArrayList<Renderer>,
                    ) {
                        val startIndex = out.size
                        super.buildTextRenderers(
                            context,
                            output,
                            outputLooper,
                            extensionRendererMode,
                            out,
                        )
                        for (index in startIndex until out.size) {
                            out[index] =
                                SubtitleOffsetRenderer(
                                    baseRenderer = out[index],
                                    subtitleDelayUsProvider = config.subtitleDelayUs,
                                    itemDurationUsProvider = config.itemDurationUs,
                                )
                        }
                    }

                    // CE (#1024): a tunneled mkv gets the server's frame rate to vote with.
                    override fun buildVideoRenderers(
                        context: Context,
                        extensionRendererMode: Int,
                        mediaCodecSelector: MediaCodecSelector,
                        enableDecoderFallback: Boolean,
                        eventHandler: Handler,
                        eventListener: VideoRendererEventListener,
                        allowedVideoJoiningTimeMs: Long,
                        out: ArrayList<Renderer>,
                    ) {
                        val startIndex = out.size
                        super.buildVideoRenderers(
                            context,
                            extensionRendererMode,
                            mediaCodecSelector,
                            enableDecoderFallback,
                            eventHandler,
                            eventListener,
                            allowedVideoJoiningTimeMs,
                            out,
                        )
                        for (index in startIndex until out.size) {
                            val renderer = out[index]
                            if (renderer is MediaCodecVideoRenderer) {
                                out[index] = TunneledFrameRateRenderer(renderer)
                            }
                        }
                    }
                }
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setMediaCodecSelector(audioDecoderFallback)
        // Keep ExoPlayer's default frame rate strategy (ONLY_IF_SEAMLESS): it hints
        // the surface with the video frame rate so the OS can drop a 120Hz phone
        // panel to a multiple of 24fps, as upstream does. Forcing it OFF when the
        // TV-only "match refresh rate" setting is unset left phones at their
        // maximum rate for the whole playback (#338). The TV setting only drives
        // the non-seamless mode switch in DisplayRefreshRateManager.
        val player =
            ExoPlayer.Builder(application, renderersFactory)
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .setMediaSourceFactory(
                    SubtitleDelayMediaSource.Factory(
                        buildMediaSourceFactory(
                            application,
                            config.httpClient,
                            ::playsDolbyVisionProfile7,
                            localDocumentOnly = config.localDocumentOnly,
                        ),
                        config.subtitleDelayUsFor,
                    ),
                )
                .setTrackSelector(trackSelector)
                .setSeekBackIncrementMs(appPreferences.getValue(appPreferences.playerSeekBackInc))
                .setSeekForwardIncrementMs(
                    appPreferences.getValue(appPreferences.playerSeekForwardInc),
                )
                .setPauseAtEndOfMediaItems(true)
                .build()
        // One observer at the common engine boundary, for both Jellyfin and
        // local documents. Never selects a codec, track or display mode.
        player.addAnalyticsListener(LocalVideoTelemetry())
        val tunnelingFallback =
            TunnelingFallback(
                tunnelingEnabled = { enhancement == null && trackSelector.parameters.tunnelingEnabled },
                setTunnelingEnabled = { enabled ->
                    trackSelector.setParameters(
                        trackSelector.buildUponParameters().setTunnelingEnabled(enabled && enhancement == null),
                    )
                },
            )
        return ExoEnginePlayer(player, audioDecoderFallback, tunnelingFallback, enhancement)
    }

    /**
     * Whether a Dolby Vision profile 7 track plays as Dolby Vision, under the same rule the device
     * profile direct-plays it by (`JellyfinDeviceProfiles`): the setting is on, a decoder takes
     * profile 7 and the display takes Dolby Vision. Otherwise [DolbyVisionBaseLayer] plays its
     * HDR10 base layer.
     */
    private fun playsDolbyVisionProfile7(format: Format): Boolean {
        if (!appPreferences.getValue(appPreferences.playerDirectPlayDolbyVision)) return false
        val limit = deviceCodecs.probedCodecsSnapshot().dolbyVisionProfiles[7] ?: return false
        return DolbyVisionBaseLayer.withinReportedLimit(format, limit) &&
            deviceCodecs.displaySupportsDolbyVision()
    }
}

private class ExoEnginePlayer(
    override val player: ExoPlayer,
    private val audioDecoderFallback: AudioDecoderFallback,
    private val tunnelingFallback: TunnelingFallback,
    private val enhancement: StereoEnhancementAudioProcessor?,
) : EnginePlayer {
    override val stereoPcmProcessedSinceFlush: Boolean get() = enhancement?.processedSinceFlush == true

    init {
        player.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    tunnelingFallback.onMediaItemTransition(mediaItem?.mediaId)
                }
            },
        )
    }

    /** [SubtitleOffsetRenderer] reads the delay through [PlayerEngineConfig.subtitleDelayUs]. */
    override fun setSubtitleDelayMs(delayMs: Int) = Unit

    override fun isCurrentVideoDecoderFailure(error: PlaybackException): Boolean =
        isCurrentExoVideoDecoderFailure(player, error)

    override fun onPlayerError(error: PlaybackException): Boolean =
        audioDecoderFallback.onPlayerError(error) ||
            tunnelingFallback.onPlayerError(error.errorCode, player.currentMediaItem?.mediaId)
}
