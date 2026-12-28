package dev.jdtech.jellyfin.player.local.engine

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.port.DeviceCodecs
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission
import dev.jdtech.jellyfin.player.local.engine.exo.ExoEngine
import dev.jdtech.jellyfin.player.local.engine.mpv.MpvEngine
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import dev.jdtech.jellyfin.player.local.presentation.AndroidPlayerMediaSessions
import dev.jdtech.jellyfin.player.local.presentation.EngineChangeTransaction
import dev.jdtech.jellyfin.player.local.presentation.PlaybackCallbackOwner
import dev.jdtech.jellyfin.player.local.presentation.PlaybackEngineOwner
import dev.jdtech.jellyfin.player.local.presentation.PlaybackSurfaceOwner
import dev.jdtech.jellyfin.player.local.presentation.hasSilentVideoInventory
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber

/**
 * One disposable loopback Main10 SDR fixture. Actual production engine factories,
 * transaction, staging/readback, surface, listener and MediaSession ownership.
 * The catalog and ViewModel are not instantiated: source negotiation and UI refresh
 * are fixture ports. No physical display/audio or general fallback acceptance.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class EngineHandoffInstrumentedTest {
    @Test fun actualDecoderErrorThroughStagedHandoff(): Unit = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as Application
        val prefs = AppPreferences(app.getSharedPreferences("engine-handoff-fixture", Context.MODE_PRIVATE))
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).build()
        val config = PlayerEngineConfig(client, { 0L }, { 0L }, { 0L }, sessionScope)
        val window = inst.startActivitySync(Intent(inst.targetContext, DisplayFixtureActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DisplayFixtureActivity
        val worker = HandlerThread("handoff-pixelcopy").apply { start() }
        val surface = PlaybackSurfaceOwner<Player>()
        val callbacks = PlaybackCallbackOwner(object : Player.Listener {})
        val sessions = AndroidPlayerMediaSessions(app)
        var owner: PlaybackEngineOwner? = null
        var session: MediaSession? = null
        var view: SurfaceView? = null
        var cleaned = false
        fun cleanup() {
            if (cleaned) return
            cleaned = true
            try {
                surface.close()
            } finally {
                try {
                    callbacks.close()
                } finally {
                    try {
                        session?.release()
                    } finally {
                        owner?.close()
                    }
                }
            }
        }
        val nativeLines = AtomicInteger()
        val stageLog = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (tag == "EngineStage") Log.i(TAG, message)
                // Synthetic loopback only; bound diagnostic volume and preserve native reasons.
                if (tag == "mpv" && nativeLines.getAndIncrement() < 200) {
                    Log.i(TAG, "NATIVE " + message.take(320))
                }
            }
        }
        Timber.plant(stageLog)
        try {
            withContext(Dispatchers.Main) {
                prefs.setValue(prefs.playerMpvVo, "gpu-next")
                prefs.setValue(prefs.playerMpvAo, "audiotrack")
                prefs.setValue(prefs.playerMpvHwdec, "mediacodec")
                val active = PlaybackEngineOwner(EngineLifetime.create(
                    ExoEngine(app, prefs, DeviceCodecs.NONE), config))
                owner = active
                val original = active.player
                session = sessions.create(original)
                check(callbacks.bind(original))
                val v = SurfaceView(window)
                view = v
                var attached: Player? = null
                check(surface.bind(v, original) { next ->
                    attached?.clearVideoSurfaceView(v)
                    attached = next
                    next?.setVideoSurfaceView(v)
                })
                window.setContentView(v)
            }
            withTimeout(15_000) {
                while (!withContext(Dispatchers.Main) {
                    window.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        view!!.holder.surface.isValid && view!!.width > 0 && view!!.height > 0
                }) delay(50)
            }
            val media = MediaItem.Builder().setMediaId("handoff-main10")
                .setUri("http://127.0.0.1:18765/media.mp4").build()
            val active = requireNotNull(owner)
            val original = active.player
            withContext(Dispatchers.Main) {
                original.setMediaItem(media, 4_000L)
                original.playWhenReady = false
                original.prepare()
            }
            val error = withTimeout(30_000) {
                while (true) {
                    val failure = withContext(Dispatchers.Main) { original.playerError }
                    if (failure != null) return@withTimeout failure
                    check(withContext(Dispatchers.Main) { original.playbackState != Player.STATE_READY }) {
                        "Diagnostic source played on primary; measured gap not reproduced"
                    }
                    delay(50)
                }
                error("unreachable")
            }
            Log.i(TAG, "OBSERVED primary_error=${error.errorCode}")
            val token = requireNotNull(session).token
            withContext(Dispatchers.Main) {
                check(active.enginePlayer.isCurrentVideoDecoderFailure(error)) { "No admitted video renderer failure" }
                check(hasSilentVideoInventory(original, candidate = false)) { "Primary inventory absent after error" }
                Log.i(TAG, "PASS primary decoder and inventory admission")
                val identity = EngineChangeAdmission.Identity(media.mediaId, "synthetic-source", 1)
                val admission = EngineChangeAdmission()
                check(admission.bind(identity))
                val snapshot = requireNotNull(EngineChangePlaybackState.capture(original, identity, 0, true))
                var refreshed = false
                val outcome = EngineChangeTransaction(admission).execute(
                    original, snapshot, EngineChangeAdmission.Eligibility(
                        PlayerEngineId.EXOPLAYER, true, true, true, true, true, true, false),
                    observed = { identity.takeIf { active.player === original && original.playerError === error } },
                    policyStillValid = { active.player === original && original.playerError === error &&
                        hasSilentVideoInventory(original, candidate = false) },
                    resolve = { media },
                    prepare = { attempt, captured, expected ->
                        EngineChangeStaging().prepare(admission, attempt, captured, expected,
                            MpvEngine(app, prefs), config, { identity },
                            { hasSilentVideoInventory(it, candidate = true) }, 1000L).also {
                            if (it != null) Log.i(TAG, "PASS native paused staging and readback")
                        }
                    },
                    transfer = { lifetime, valid ->
                        active.transferPaused(original, lifetime, callbacks, surface, sessions,
                            requireNotNull(session), valid)
                    },
                    refresh = { expected, player ->
                        refreshed = active.player === player && active.players.value === player &&
                            requireNotNull(session).player === player &&
                            requireNotNull(session).token == token &&
                            player.currentMediaItem == expected && !player.playWhenReady
                        refreshed
                    },
                    canResume = { false },
                    closeSession = ::cleanup,
                )
                check(outcome == EngineChangeTransaction.Outcome.Committed && refreshed) {
                    "Handoff outcome: $outcome"
                }
                check(active.engineId == PlayerEngineId.MPV)
                check(!active.player.isPlaying && !active.player.playWhenReady)
                Log.i(TAG, "PASS same session token and paused publication")
                active.player.play()
            }
            var nextObservation = 0L
            withTimeout(20_000) {
                while (!withContext(Dispatchers.Main) {
                    val player = active.player
                    check(player.playerError == null) { "Replacement playback error" }
                    val now = SystemClock.elapsedRealtime()
                    if (now >= nextObservation) {
                        nextObservation = now + 2_000L
                        Log.i(TAG, "RESUME state=${player.playbackState} intent=${player.playWhenReady} " +
                            "playing=${player.isPlaying} suppression=${player.playbackSuppressionReason} " +
                            "position=${player.currentPosition} surface=${view!!.holder.surface.isValid}")
                    }
                    player.isPlaying && player.currentPosition >= 6_000L
                }) delay(100)
            }
            val v = requireNotNull(view)
            val handler = Handler(worker.looper)
            val end = SystemClock.elapsedRealtime() + 15_000
            var rendered = false
            while (SystemClock.elapsedRealtime() < end && !rendered) {
                val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
                val done = CountDownLatch(1)
                var result = PixelCopy.ERROR_UNKNOWN
                PixelCopy.request(v, bitmap, { result = it; done.countDown() }, handler)
                if (done.await(2, TimeUnit.SECONDS)) {
                    if (result == PixelCopy.SUCCESS) {
                        var colored = 0
                        val colors = mutableSetOf<Int>()
                        for (y in 8 until 82 step 8) for (x in 8 until 152 step 8) {
                            val c = bitmap.getPixel(x, y)
                            val rgb = listOf(Color.red(c), Color.green(c), Color.blue(c))
                            if (rgb.max() - rgb.min() >= 40) colored++
                            colors += c and 0x00f0f0f0
                        }
                        rendered = colored >= 12 && colors.size >= 6
                    }
                    bitmap.recycle()
                }
                if (!rendered) delay(100)
            }
            check(rendered) { "No colored replacement frame" }
            Log.i(TAG, "PASS explicit play advances and renders replacement")
            // Inject focus notifications into the actual player; these are not OS focus-denial
            // events. Read native volume after the queued setters and verify public state.
            withContext(Dispatchers.Main) {
                val player = active.player as MPVPlayer
                val initialVolume = player.volume
                check(initialVolume > 0f && initialVolume <= 1f)
                player.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
                player.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
                check(kotlin.math.abs(player.volume - initialVolume * 0.5f) <= 0.02f) {
                    "Duplicate duck changed native volume twice"
                }
                player.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                player.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
                check(player.playWhenReady && !player.isPlaying)
                check(player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
                player.pause()
                player.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                player.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                check(!player.playWhenReady && !player.isPlaying)
                check(player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE)
                check(kotlin.math.abs(player.volume - initialVolume) <= 0.02f) {
                    "Native volume not restored exactly once"
                }
                player.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                player.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                check(!player.playWhenReady && !player.isPlaying)
                Log.i(TAG, "PASS injected focus interruptions restore native volume and preserve explicit pause")
            }
        } finally {
            try {
                withContext(Dispatchers.Main) {
                    try { cleanup() } finally { window.finish() }
                }
            } finally {
                sessionScope.cancel()
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                worker.quitSafely()
                worker.join(5000)
                prefs.sharedPreferences.edit().clear().commit()
                Timber.uproot(stageLog)
            }
        }
    }

    private companion object { const val TAG = "eRKVISION.EngineHandoff" }
}
