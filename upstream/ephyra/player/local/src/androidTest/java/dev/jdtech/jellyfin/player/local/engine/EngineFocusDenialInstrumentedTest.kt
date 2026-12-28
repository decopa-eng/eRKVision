package dev.jdtech.jellyfin.player.local.engine

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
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
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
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
import kotlinx.coroutines.CompletableDeferred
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
class EngineFocusDenialInstrumentedTest {
    @Test fun actualPlatformDenialAndExplicitRetry(): Unit = runBlocking {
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
                val identity = EngineChangeAdmission.Identity(media.mediaId.toItemId(), "synthetic-source".toMediaSourceId(), 1)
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
            }
            // The OS, not a mock or a callback injection, rejects the real request. Limit
            // AppOps writes to this disposable instrumentation package and restore in finally.
            check(android.os.Build.VERSION.SDK_INT == 35)
            check(app.applicationInfo.uid == Process.myUid())
            val pkg = app.packageName
            check(pkg == "dev.jdtech.jellyfin.player.local.test")
            suspend fun shell(command: String): String = withContext(Dispatchers.IO) {
                ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
                    .bufferedReader().use { it.readText().trim() }
            }
            suspend fun mode(): String {
                val output = shell("cmd appops get --user 0 $pkg TAKE_AUDIO_FOCUS")
                val lines = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                // The actual API35 runner reports foreground on this operation.
                // Preserve the reported baseline mode, not a guessed allow policy.
                if (lines.size == 2 && lines[0] == "No operations.") {
                    return Regex("""^Default mode: (allow|foreground)$""")
                        .matchEntire(lines[1])?.groupValues?.get(1) ?: error("Unexpected default: $output")
                }
                check(lines.size == 1) { "Unexpected AppOps scope: $output" }
                return Regex("""^TAKE_AUDIO_FOCUS: (allow|foreground|ignore)(?:;.*)?$""")
                    .matchEntire(lines.single())?.groupValues?.get(1) ?: error("Unexpected AppOps mode: $output")
            }
            suspend fun setMode(value: String) {
                check(value in setOf("allow", "foreground", "ignore"))
                check(shell("cmd appops set --user 0 $pkg TAKE_AUDIO_FOCUS $value").isEmpty())
            }
            suspend fun focusProbe(): Int = withContext(Dispatchers.Main) {
                val manager = requireNotNull(app.getSystemService(AudioManager::class.java))
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setOnAudioFocusChangeListener { }.build()
                val status = manager.requestAudioFocus(request)
                if (status == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) manager.abandonAudioFocusRequest(request)
                status
            }
            val mpv = active.player as MPVPlayer
            suspend fun pausedNative(): EngineChangeNativeReadback = withTimeout(10_000) {
                // Display rebinding may still be settling. Do not relax production readback
                // admission, mistake a refused request for a sample, or permit play/error.
                var lastState: Int? = null
                while (true) {
                    val pending = CompletableDeferred<EngineChangeNativeReadback?>()
                    val accepted = withContext(Dispatchers.Main) {
                        check(active.player === mpv && mpv.currentMediaItem == media)
                        check(mpv.playerError == null && !mpv.playWhenReady && !mpv.isPlaying)
                        val state = mpv.playbackState
                        check(state == Player.STATE_READY || state == Player.STATE_BUFFERING) {
                            "Unexpected paused playback state=$state"
                        }
                        if (lastState != state) {
                            Log.i(TAG, "READBACK_WAIT state=$state position=${mpv.currentPosition}")
                            lastState = state
                        }
                        state == Player.STATE_READY &&
                            mpv.requestEngineChangeReadback(media) { pending.complete(it) }
                    }
                    if (accepted) {
                        val sample = pending.await()
                        if (sample != null) {
                            check(sample.paused && !sample.seeking && !sample.ended &&
                                sample.positionSeconds.isFinite())
                            return@withTimeout sample
                        }
                    }
                    delay(100)
                }
                error("unreachable")
            }
            val initialMode = mode()
            check(initialMode in setOf("allow", "foreground"))
            check(focusProbe() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "Baseline foreground focus not granted" }
            Log.i(TAG, "PASS baseline platform focus granted mode=$initialMode")
            val before = pausedNative()
            Log.i(TAG, "PASS baseline native paused readback after surface handoff")
            val publishedPlay = AtomicInteger()
            val listener = object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (playWhenReady) publishedPlay.incrementAndGet()
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) publishedPlay.incrementAndGet()
                }
            }
            withContext(Dispatchers.Main) { mpv.addListener(listener) }
            try {
                setMode("ignore")
                check(mode() == "ignore")
                val actualDenial = focusProbe()
                check(actualDenial == AudioManager.AUDIOFOCUS_REQUEST_FAILED)
                Log.i(TAG, "PASS real platform focus probe denied")
                withContext(Dispatchers.Main) {
                    mpv.play()
                    check(!mpv.playWhenReady && !mpv.isPlaying && mpv.playerError == null)
                }
                delay(500)
                val after = pausedNative()
                check(kotlin.math.abs(after.positionSeconds - before.positionSeconds) <= 0.25)
                check(publishedPlay.get() == 0)
                Log.i(TAG, "PASS denied explicit play preserves native pause and public intent")
            } finally {
                // Restoration also runs on cancellation/failure; a disposable emulator is the
                // outer isolation boundary. No production permission code is changed.
                withContext(kotlinx.coroutines.NonCancellable) {
                    try {
                        setMode(initialMode)
                        check(mode() == initialMode)
                        Log.i(TAG, "PASS original focus AppOps mode restored mode=$initialMode")
                    } finally {
                        withContext(Dispatchers.Main) { mpv.removeListener(listener) }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                check(!mpv.playWhenReady && !mpv.isPlaying)
                mpv.play()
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
