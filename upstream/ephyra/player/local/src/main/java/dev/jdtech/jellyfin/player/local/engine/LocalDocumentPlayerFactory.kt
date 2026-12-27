package dev.jdtech.jellyfin.player.local.engine

import android.app.Application
import android.net.Uri
import android.view.Window
import androidx.lifecycle.Lifecycle
import dev.jdtech.jellyfin.application.settings.port.PlayerSettings
import android.provider.OpenableColumns
import androidx.media3.common.Player
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.local.archive.AndroidZipSubtitleImport
import dev.jdtech.jellyfin.player.local.archive.ManualZipSubtitleSession
import java.util.function.BooleanSupplier
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleCopy
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleImport
import dev.jdtech.jellyfin.player.local.mapping.mimeType
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Reuse the native engine without the Jellyfin network client or credentials. */
class LocalDocumentPlayerFactory @Inject constructor(
    private val engines: Map<PlayerEngineId, @JvmSuppressWildcards PlayerEngine>,
    private val application: Application,
    private val settings: PlayerSettings,
) {
    /** Caller owns a unique, private session cache directory and its cleanup. */
    suspend fun importSubtitle(uri: Uri, root: File, preferTurkishLegacy: Boolean): ExternalSubtitle? = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        val name = runCatching {
            application.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull() ?: "subtitle"
        when (val result = DeviceSubtitleImport(root).import(name, preferTurkishLegacy) {
            application.contentResolver.openInputStream(uri) ?: throw FileNotFoundException("Subtitle unavailable")
        }) {
            is DeviceSubtitleCopy.Copied -> ExternalSubtitle(
                title = "",
                language = "",
                uri = Uri.fromFile(File(result.subtitle.path)),
                mimeType = result.subtitle.format.mimeType,
            )
            is DeviceSubtitleCopy.Failed -> null
        }
    }

    /**
     * Explicit archive route, separate from importSubtitle. The caller owns
     * the private playback root and must recheck current immediately before
     * attaching the returned sidecar; no automatic format/episode choice.
     */
    suspend fun prepareZipSubtitle(
        uri: Uri,
        root: File,
        encoding: ManualZipSubtitleSession.Encoding,
        runtimeMs: Long,
        current: BooleanSupplier,
        select: suspend (List<ManualZipSubtitleSession.Choice>) -> ManualZipSubtitleSession.Choice?,
    ): ExternalSubtitle? = AndroidZipSubtitleImport(application).prepare(uri, root, encoding, runtimeMs, current, select)

    /** Debug UI adapter keeps player-local implementation types out of the core UI module. */
    suspend fun prepareManualZipSubtitle(
        uri: Uri,
        root: File,
        current: BooleanSupplier,
        select: suspend (List<String>) -> Int?,
    ): ExternalSubtitle? = prepareZipSubtitle(uri, root, ManualZipSubtitleSession.Encoding.AUTO, 0L, current) { choices ->
        select(choices.map { it.name })?.let { index ->
            require(index in choices.indices) { "Invalid archive selection" }
            choices[index]
        }
    }

    fun hasTranslationModel(): Boolean = LocalSrtTranslation.available(application)

    suspend fun translateLocalSubtitle(source: ExternalSubtitle,root: File,progress:(Int,Int)->Unit): ExternalSubtitle? =
        LocalSrtTranslation.translate(application,source,root,progress)

    suspend fun correctLocalSubtitleDrift(uri:Uri,source:ExternalSubtitle,tracks:androidx.media3.common.Tracks,durationMs:Long,root:File,progress:(Int,Int)->Unit):ExternalSubtitle? = LocalSubtitleDrift.correct(application,uri,source,tracks,durationMs,root,progress)
    fun hasSubtitleDriftModel():Boolean=hasSubtitleAnalysisModel()
    fun hasSubtitleAnalysisModel(): Boolean = runCatching {
        application.assets.list("erkvision")?.contains("silero_vad_16k_op15.onnx") == true
    }.getOrDefault(false)

    suspend fun proposeSubtitleDelay(uri: Uri,subtitle: ExternalSubtitle,
        tracks: androidx.media3.common.Tracks,positionMs: Long,durationMs: Long):
        dev.jdtech.jellyfin.player.core.domain.models.LocalSubtitleProposal? =
        LocalSubtitleAnalysis.propose(application,uri,subtitle,tracks,positionMs,durationMs)

    /** The TV composition owns this binding and closes it before player release. */
    fun bindDisplay(player: Player, window: Window, lifecycle: Lifecycle): AutoCloseable =
        bindLocalDisplaySession(player, window, lifecycle, settings)

    fun create(scope: CoroutineScope, subtitleDelayUs: () -> Long, durationUs: () -> Long): Player =
        createWithAudioProcessing(scope, subtitleDelayUs, durationUs, SessionAudioProcessing.PRESERVE_OUTPUT)

    fun createWithAudioProcessing(scope: CoroutineScope, subtitleDelayUs: () -> Long, durationUs: () -> Long, audioProcessing: SessionAudioProcessing): Player =
        createAudioSession(scope, subtitleDelayUs, durationUs, audioProcessing).player

    fun createAudioSession(scope: CoroutineScope, subtitleDelayUs: () -> Long, durationUs: () -> Long, audioProcessing: SessionAudioProcessing): EnginePlayer {
        // Reuse only the dedicated, credential-free network-denying client.
        // Every player still gets a fresh engine and its own playback state.
        val player = engines.getValue(PlayerEngineId.EXOPLAYER).create(
            PlayerEngineConfig(
                httpClient = LocalDocumentNetworkClient.instance,
                localDocumentOnly = true,
                subtitleDelayUs = subtitleDelayUs,
                itemDurationUs = durationUs,
                subtitleDelayUsFor = { subtitleDelayUs() },
                scope = scope,
                audioProcessing = audioProcessing,
            ),
        )
        // The common ExoEngine owns the sole video telemetry observer.
        return player
    }
}

/** Shared only by local-document playback; derived media clients inherit the denial interceptor. */
internal object LocalDocumentNetworkClient {
    val instance: OkHttpClient by lazy {
        OkHttpClient.Builder().addInterceptor {
            throw IOException("Network media is disabled in local document preview")
        }.build()
    }
}
