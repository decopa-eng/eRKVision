package dev.jdtech.jellyfin.player.local.engine.mpv

import android.app.Application
import android.os.Build
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.player.local.engine.EngineDefaults
import dev.jdtech.jellyfin.player.local.engine.EngineChangeNativeReadback
import dev.jdtech.jellyfin.player.local.engine.EngineChangeReadbackProvider
import dev.jdtech.jellyfin.player.local.engine.EnginePlayer
import dev.jdtech.jellyfin.player.local.engine.PlayerEngine
import dev.jdtech.jellyfin.player.local.engine.PlayerEngineConfig
import dev.jdtech.jellyfin.player.local.engine.SessionAudioProcessing
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import javax.inject.Inject
import kotlinx.coroutines.launch
import timber.log.Timber

/** libmpv through [MPVPlayer] (#764). */
class MpvEngine
@Inject
constructor(private val application: Application, private val appPreferences: AppPreferences) :
    PlayerEngine {
    override val id = PlayerEngineId.MPV

    override fun create(config: PlayerEngineConfig): EnginePlayer {
        config.requireLocalTransportSupport(id)
        require(config.audioProcessing == SessionAudioProcessing.PRESERVE_OUTPUT) {
            "Explicit PCM enhancement is not supported by MPV"
        }
        val trackSelector = EngineDefaults.trackSelector(application, appPreferences)
        val audioAttributes = EngineDefaults.audioAttributes()

        // CE (#1073): a mode known to be broken on this device is replaced (MpvDeviceRules). The
        // setting keeps its value, and `hwdec` in mpv.conf still overrides what is passed here.
        val hwdecSetting = appPreferences.getValue(appPreferences.playerMpvHwdec)
        val hwdec =
            MpvDeviceRules.hwdec(
                hwdecSetting,
                manufacturer = Build.MANUFACTURER.orEmpty(),
                model = Build.MODEL.orEmpty(),
            )
        // Only a debug build shows this line: release builds log warnings and up (TV) or nothing.
        if (hwdec != hwdecSetting) {
            Timber.i(
                "mpv: hwdec '%s' is known to be broken on %s %s, using '%s' (#1073)",
                hwdecSetting,
                Build.MANUFACTURER,
                Build.MODEL,
                hwdec,
            )
        }

        val player =
            MPVPlayer.Builder(application)
                .setAudioAttributes(audioAttributes, true)
                .setDeferInitialAudioFocus(config.deferInitialAudioFocus)
                .setTrackSelectionParameters(trackSelector.parameters)
                .setSeekBackIncrementMs(appPreferences.getValue(appPreferences.playerSeekBackInc))
                .setSeekForwardIncrementMs(
                    appPreferences.getValue(appPreferences.playerSeekForwardInc),
                )
                .setPauseAtEndOfMediaItems(true)
                .setVideoOutput(appPreferences.getValue(appPreferences.playerMpvVo))
                .setAudioOutput(appPreferences.getValue(appPreferences.playerMpvAo))
                .setHwDec(hwdec)
                .setMatchRefreshRate(
                    appPreferences.getValue(appPreferences.playerTvMatchRefreshRate),
                )
                .setSubtitleOptions(appPreferences.mpvSubtitleOptions())
                // CE (#711): the subtitle files go over the API's client, as on ExoPlayer.
                .setSubtitleHttpClient(config.httpClient)
                .setAudioDelayPreview(config.audioDelayPreview)
                .build()

        // CE (#300, #308): mpv takes a subtitle setting changed while it plays (from the settings,
        // with the player in picture-in-picture). ExoPlayer's SubtitleView is styled when the
        // player screen opens.
        config.scope.launch {
            appPreferences.mpvSubtitleOptionChanges().collect { player.updateSubtitleOptions(it) }
        }
        return MpvEnginePlayer(player)
    }
}

/** All calls on the main thread, as from `PlayerViewModel`. */
private class MpvEnginePlayer(private val mpvPlayer: MPVPlayer) : EnginePlayer, EngineChangeReadbackProvider {
    override val player: Player
        get() = mpvPlayer

    override fun beginEngineChangeStaging(): Boolean = mpvPlayer.beginEngineChangeStaging()

    override fun requestEngineChangeReadback(expected: MediaItem, result: (EngineChangeNativeReadback?) -> Unit): Boolean =
        mpvPlayer.requestEngineChangeReadback(expected, result)

    override fun requestAudioDelayPreview(mediaId: String, delayMs: Int, result: (Int?) -> Unit): Boolean =
        mpvPlayer.requestAudioDelayPreview(mediaId, delayMs, result)

    // CE (#870): mpv reports a transition only when the item changes (#453, MpvItemTransitions).
    override val transitionsOnReplacedPlaylist: Boolean
        get() = false

    /** The delay last set, which mpv drops when it loads a file. */
    private var subtitleDelayMs = 0

    override fun setSubtitleDelayMs(delayMs: Int) {
        subtitleDelayMs = delayMs
        mpvPlayer.setSubtitleDelayMs(delayMs)
    }

    // CE (#619): mpv sets sub-delay back to 0 whenever it loads a file, also a reload
    // of the same item that keeps the delay.
    override fun onItemReady() {
        if (subtitleDelayMs != 0) {
            mpvPlayer.setSubtitleDelayMs(subtitleDelayMs)
        }
    }

    override fun setZoomMode(enabled: Boolean): Boolean {
        mpvPlayer.updateZoomMode(enabled)
        return true
    }

    // CE (#853): added to the file that plays, with no reload: the same file loaded again lost its
    // duration and seekability in MPVPlayer (see MPVPlayer.addSubtitleFile).
    override fun addSubtitleFile(subtitle: MediaItem.SubtitleConfiguration): Boolean {
        mpvPlayer.addSubtitleFile(subtitle)
        return true
    }
}
