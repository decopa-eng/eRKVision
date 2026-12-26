package dev.jdtech.jellyfin.player.local.engine

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import dev.jdtech.jellyfin.player.local.engine.mpv.MpvEngine
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Test
import org.junit.runner.RunWith

/** Feasibility probe, not a picker, grant, rendered video or physical timing qualification. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MpvContentUriInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }

    private fun digest(input: InputStream): String = input.use {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val n = it.read(buffer)
            if (n < 0) break
            hash.update(buffer, 0, n)
        }
        hash.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
    }

    private data class Observation(val outcome: String, val position: Long, val error: Int)

    private fun observe(engine: MPVPlayer, id: String): Observation {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        var last = Observation("TIMEOUT", 0, 0)
        var firstReadyPosition: Long? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            main {
                val error = engine.playerError
                val position = engine.currentPosition
                last = Observation("TIMEOUT", position, 0)
                if (error != null) {
                    last = Observation("PLAYER_ERROR", position, error.errorCode)
                } else if (engine.currentMediaItem?.mediaId == id &&
                    engine.playbackState == Player.STATE_READY && engine.isPlaying) {
                    val first = firstReadyPosition
                    if (first == null) firstReadyPosition = position
                    else if (position >= first + 1000L && position >= 1000L) {
                        last = Observation("ADVANCING", position, 0)
                    }
                }
            }
            if (last.outcome != "TIMEOUT") return last
            Thread.sleep(100)
        }
        return last
    }

    @Test fun actualContentProtocolFeasibilityAndFailClosedOffset() {
        val context = inst.targetContext
        val file = File(context.cacheDir, MpvContentFixtureProvider.FILE_NAME)
        val uri = MpvContentFixtureProvider.URI
        val callbacks = AtomicInteger()
        var player: MPVPlayer? = null
        try {
            context.assets.open("mpv-delay.mp4").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val expected = digest(file.inputStream())
            val resolver = context.contentResolver
            check(resolver.getType(uri) == "video/mp4")
            MpvContentFixtureProvider.opens.set(0)
            check(digest(requireNotNull(resolver.openInputStream(uri))) == expected)
            check(MpvContentFixtureProvider.opens.get() > 0)
            Log.i(TAG, "PASS provider control sha256=$expected")
            main {
                player = MPVPlayer.Builder(context)
                    .setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, false)
                    .setVideoOutput("null").setAudioOutput("audiotrack").setHwDec("no")
                    .setAudioDelayPreview(SessionAudioDelayPreview.LOCAL_FILE).build()
            }
            val engine = requireNotNull(player)
            fun load(source: Uri, id: String) {
                main {
                    engine.setMediaItem(MediaItem.Builder().setUri(source).setMediaId(id).build())
                    engine.playWhenReady = true
                    engine.prepare()
                }
            }
            load(Uri.fromFile(file), "file-control")
            val control = observe(engine, "file-control")
            check(control.outcome == "ADVANCING") { "File control failed: ${control.outcome} ${control.error}" }
            Log.i(TAG, "PASS file control advancing")
            val fileResult = LinkedBlockingQueue<OffsetResult>()
            main {
                check(engine.requestAudioDelayPreview("file-control", 125) { fileResult.add(OffsetResult(it)) })
            }
            check(requireNotNull(fileResult.poll(15, TimeUnit.SECONDS)).value == 125)
            Log.i(TAG, "PASS file-only builder admits file offset")
            main {
                engine.stop()
                check(engine.playbackState == Player.STATE_IDLE)
            }
            MpvContentFixtureProvider.opens.set(0)
            load(uri, "content-probe")
            val content = observe(engine, "content-probe")
            val opened = MpvContentFixtureProvider.opens.get()
            main {
                // Existing file-only contract must not widen even if the protocol works.
                check(!engine.requestAudioDelayPreview("content-probe", 300) { callbacks.incrementAndGet() })
            }
            Thread.sleep(750)
            check(callbacks.get() == 0)
            Log.i(TAG, "PASS content offset rejected")
            Log.i(TAG, "CONTENT_PROBE outcome=${content.outcome} opens=$opened position=${content.position} error=${content.error}")
        } finally {
            main { player?.release() }
            file.delete()
        }
    }

    private data class OffsetResult(val value: Int?)

    @Test fun actualOptInContentOffsetReadbackAndReset() {
        val context = inst.targetContext
        val file = File(context.cacheDir, MpvContentFixtureProvider.FILE_NAME)
        val uri = MpvContentFixtureProvider.URI
        var player: MPVPlayer? = null
        val results = LinkedBlockingQueue<OffsetResult>()
        try {
            context.assets.open("mpv-delay.mp4").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val expected = digest(file.inputStream())
            check(digest(requireNotNull(context.contentResolver.openInputStream(uri))) == expected)
            Log.i(TAG, "PASS opt-in provider control sha256=$expected")
            MpvContentFixtureProvider.opens.set(0)
            main {
                player = MPVPlayer.Builder(context)
                    .setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, false)
                    .setVideoOutput("null").setAudioOutput("audiotrack").setHwDec("no")
                    .setAudioDelayPreview(SessionAudioDelayPreview.LOCAL_FILE_AND_CONTENT).build()
            }
            val engine = requireNotNull(player)
            main {
                engine.setMediaItem(MediaItem.Builder().setUri(uri).setMediaId("content-offset").build())
                engine.playWhenReady = true
                engine.prepare()
            }
            check(observe(engine, "content-offset").outcome == "ADVANCING")
            check(MpvContentFixtureProvider.opens.get() > 0)
            main { engine.pause() }

            fun verify(stage: String, expectedMs: Int) {
                val deadline = SystemClock.elapsedRealtime() + 10_000
                var actual: Double? = null
                do {
                    main { actual = engine.readAudioDelayPreviewMs() }
                    if (actual?.let { abs(it - expectedMs) < 0.5 } == true) {
                        Log.i(TAG, "PASS content_stage=$stage expected=$expectedMs readback=$actual")
                        return
                    }
                    Thread.sleep(100)
                } while (SystemClock.elapsedRealtime() < deadline)
                error("Readback failed at $stage")
            }

            fun request(ms: Int) {
                check(results.isEmpty())
                main { check(engine.requestAudioDelayPreview("content-offset", ms) { results.add(OffsetResult(it)) }) }
                check(requireNotNull(results.poll(15, TimeUnit.SECONDS)).value == ms)
            }

            verify("initial", 0)
            request(350)
            verify("positive", 350)
            request(-250)
            verify("negative", -250)
            main {
                check(!engine.requestAudioDelayPreview("foreign", 100) { error("Wrong ID accepted") })
                check(!engine.requestAudioDelayPreview("content-offset", 1001) { error("Wrong range accepted") })
                engine.seekTo(5000)
            }
            val seekDeadline = SystemClock.elapsedRealtime() + 15_000
            var reached = false
            while (!reached && SystemClock.elapsedRealtime() < seekDeadline) {
                main {
                    check(engine.playerError == null)
                    reached = engine.playbackState == Player.STATE_READY &&
                        abs(engine.currentPosition - 5000L) <= 700L
                }
                if (!reached) Thread.sleep(100)
            }
            check(reached)
            verify("seek_retained", -250)
            main {
                check(engine.requestAudioDelayPreview("content-offset", 900) { results.add(OffsetResult(it)) })
                engine.stop()
                check(!engine.requestAudioDelayPreview("content-offset", 100) { error("Stopped accepted") })
            }
            verify("stop_zero", 0)
            check(results.poll(750, TimeUnit.MILLISECONDS) == null)
            main {
                engine.release()
                player = null
                check(engine.readAudioDelayPreviewMs() == null)
                check(!engine.requestAudioDelayPreview("content-offset", 100) { error("Released accepted") })
            }
            Log.i(TAG, "PASS content opt-in seek stop release and stale callback")
        } finally {
            main { player?.release() }
            file.delete()
        }
    }

    /**
     * CI installs an independent, non-exported synthetic provider APK. Its activity
     * grants/revokes exactly one read URI to this test package, never a prefix or write grant.
     * Revocation is checked after stopping; an already-open descriptor need not be invalidated.
     */
    @Test fun actualExternalGrantAndReopenDenial() {
        val context = inst.targetContext
        val uri = Uri.parse("content://dev.jdtech.jellyfin.fixture.external/fixture.mp4")
        val expected = digest(context.assets.open("mpv-delay.mp4"))
        val results = LinkedBlockingQueue<OffsetResult>()
        var player: MPVPlayer? = null

        fun shell(command: String): String =
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                inst.uiAutomation.executeShellCommand(command)
            ).bufferedReader().use { it.readText() }

        fun changeGrant(action: String) {
            check(action == "GRANT" || action == "REVOKE")
            val result = shell("am broadcast --user 0 -n dev.jdtech.jellyfin.fixture.external/.GrantReceiver -a dev.jdtech.jellyfin.fixture.external.$action")
            check(result.contains("Broadcast completed: result=200") &&
                result.contains("ACK_$action")) { "Fixture grant transaction failed: $result" }
            Log.i(TAG, "PASS external fixture acknowledged action=$action")
        }

        fun hasReadGrant(): Boolean =
            context.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED

        // CI independently verifies the installed fixture package/provider and distinct UIDs.
        // A non-exported provider can remain hidden from this app's package queries.
        fun recordProviderVisibility(stage: String) {
            val info = context.packageManager.resolveContentProvider(requireNotNull(uri.authority), 0)
            if (info != null) {
                check(info.packageName == "dev.jdtech.jellyfin.fixture.external")
                check(!info.exported && info.grantUriPermissions)
                check(info.applicationInfo.uid != android.os.Process.myUid())
            }
            Log.i(TAG, "PROVIDER_VISIBILITY stage=$stage resolved=${info != null}")
        }

        fun requireDeniedRead(stage: String) {
            recordProviderVisibility(stage)
            check(!hasReadGrant())
            val denial = try {
                requireNotNull(context.contentResolver.openFileDescriptor(uri, "r")).use { }
                error("Ungranted fixture read succeeded")
            } catch (_: SecurityException) {
                "SECURITY_EXCEPTION"
            } catch (missing: FileNotFoundException) {
                // No generic missing-file error is accepted. Independent installed-provider
                // evidence and subsequent granted byte/open checks are mandatory in CI.
                check(missing.message?.startsWith("No content provider:") == true)
                check(!hasReadGrant())
                "INACCESSIBLE_PROVIDER"
            }
            Log.i(TAG, "PASS external denial stage=$stage reason=$denial")
        }

        fun awaitGrant(granted: Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (hasReadGrant() == granted) return
                Thread.sleep(100)
            }
            error("Grant state did not change")
        }

        try {
            changeGrant("REVOKE")
            awaitGrant(false)
            requireDeniedRead("before_grant")
            Log.i(TAG, "PASS external provider denies ungranted read")
            changeGrant("GRANT")
            awaitGrant(true)
            recordProviderVisibility("granted")
            check(digest(requireNotNull(context.contentResolver.openInputStream(uri))) == expected)
            Log.i(TAG, "PASS external grant bytes sha256=$expected")
            main {
                player = MPVPlayer(context, handleAudioFocus = false, videoOutput = "null",
                    audioOutput = "audiotrack", hwDec = "no", enableAudioDelayPreview = true,
                    enableContentAudioDelayPreview = true)
            }
            val engine = requireNotNull(player)
            fun load() = main {
                engine.setMediaItem(MediaItem.Builder().setUri(uri).setMediaId("external-offset").build())
                engine.playWhenReady = true
                engine.prepare()
            }
            fun request(ms: Int) {
                check(results.isEmpty())
                main {
                    check(engine.requestAudioDelayPreview("external-offset", ms) { results.add(OffsetResult(it)) })
                }
                check(requireNotNull(results.poll(15, TimeUnit.SECONDS)).value == ms)
                var actual: Double? = null
                main { actual = engine.readAudioDelayPreviewMs() }
                check(actual?.let { abs(it - ms) < 0.5 } == true)
                Log.i(TAG, "PASS external_stage expected=$ms readback=$actual")
            }
            load()
            check(observe(engine, "external-offset").outcome == "ADVANCING")
            main { engine.pause() }
            request(300)
            request(-200)
            main { engine.stop() }
            // Stop is asynchronous on the native queue; a readback confirms prior queued reset.
            val deadline = SystemClock.elapsedRealtime() + 10_000
            var zero = false
            while (!zero && SystemClock.elapsedRealtime() < deadline) {
                main { zero = engine.readAudioDelayPreviewMs()?.let { abs(it) < 0.5 } == true }
                if (!zero) Thread.sleep(100)
            }
            check(zero)
            Log.i(TAG, "PASS external stop reset")
            changeGrant("REVOKE")
            awaitGrant(false)
            requireDeniedRead("after_revoke")
            load()
            val deniedLoad = observe(engine, "external-offset")
            check(deniedLoad.outcome == "PLAYER_ERROR") { "Expected denied reopen error, got ${deniedLoad.outcome}" }
            main {
                check(!engine.requestAudioDelayPreview("external-offset", 100) { error("Denied load accepted") })
            }
            Log.i(TAG, "PASS external revoked grant denies native reopen error=${deniedLoad.error}")
            // Positive recovery distinguishes a missing/broken fixture from actual permission denial.
            main { engine.stop() }
            changeGrant("GRANT")
            awaitGrant(true)
            recordProviderVisibility("regranted")
            check(digest(requireNotNull(context.contentResolver.openInputStream(uri))) == expected)
            load()
            check(observe(engine, "external-offset").outcome == "ADVANCING")
            main { engine.pause() }
            request(125)
            Log.i(TAG, "PASS external regrant restores native reopen")
        } finally {
            try {
                main { player?.release() }
            } finally {
                changeGrant("REVOKE")
            }
        }
    }

    @Test fun actualMpvEngineFactoryAudioDelayContract() {
        val app = inst.targetContext.applicationContext as Application
        val prefsName = "mpv-delay-factory-fixture"
        val prefs = AppPreferences(app.getSharedPreferences(prefsName, Context.MODE_PRIVATE))
        val file = File(app.cacheDir, MpvContentFixtureProvider.FILE_NAME)
        val uri = MpvContentFixtureProvider.URI
        var activity: DisplayFixtureActivity? = null
        try {
            app.assets.open("mpv-delay.mp4").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val expected = digest(file.inputStream())
            check(digest(requireNotNull(app.contentResolver.openInputStream(uri))) == expected)
            Log.i(TAG, "PASS factory fixture sha256=$expected")
            val window = inst.startActivitySync(Intent(app, DisplayFixtureActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DisplayFixtureActivity
            activity = window
            val deadline = SystemClock.elapsedRealtime() + 15_000
            var focused = false
            while (!focused && SystemClock.elapsedRealtime() < deadline) {
                main { focused = window.lifecycle.currentState == Lifecycle.State.RESUMED && window.hasWindowFocus() }
                if (!focused) Thread.sleep(50)
            }
            check(focused)
            main {
                prefs.setValue(prefs.playerMpvVo, "null")
                prefs.setValue(prefs.playerMpvAo, "audiotrack")
                prefs.setValue(prefs.playerMpvHwdec, "no")
            }
            for (mode in SessionAudioDelayPreview.entries) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                var session: EnginePlayer? = null
                val results = LinkedBlockingQueue<OffsetResult>()
                try {
                    main {
                        val config = PlayerEngineConfig(
                            OkHttpClient.Builder().addInterceptor { error("Synthetic local fixture only") }.build(),
                            { 0L }, { 20_000_000L }, { 0L }, scope,
                        )
                        if (mode == SessionAudioDelayPreview.DISABLED) {
                            for (pcm in listOf(SessionAudioProcessing.PCM_NIGHT, SessionAudioProcessing.PCM_CENTRE)) {
                                check(runCatching { MpvEngine(app, prefs).create(config.copy(audioProcessing = pcm)) }
                                    .exceptionOrNull() is IllegalArgumentException)
                            }
                            Log.i(TAG, "PASS factory rejects unsupported PCM modes")
                        }
                        session = MpvEngine(app, prefs).create(config.copy(audioDelayPreview = mode))
                    }
                    val engine = requireNotNull(session)
                    val player = engine.player as MPVPlayer
                    fun load(source: Uri, id: String) {
                        main {
                            player.setMediaItem(MediaItem.Builder().setUri(source).setMediaId(id).build())
                            player.playWhenReady = true
                            player.prepare()
                        }
                        check(observe(player, id).outcome == "ADVANCING")
                        main { player.pause() }
                    }
                    fun request(id: String, ms: Int, expectedAdmission: Boolean) {
                        check(results.isEmpty())
                        main {
                            check(engine.requestAudioDelayPreview(id, ms) { results.add(OffsetResult(it)) } == expectedAdmission)
                        }
                        if (expectedAdmission) {
                            check(requireNotNull(results.poll(15, TimeUnit.SECONDS)).value == ms)
                            var actual: Double? = null
                            main { actual = player.readAudioDelayPreviewMs() }
                            check(actual?.let { abs(it - ms) < 0.5 } == true)
                        } else check(results.poll(750, TimeUnit.MILLISECONDS) == null)
                    }
                    load(Uri.fromFile(file), "factory-file")
                    request("factory-file", 125, mode != SessionAudioDelayPreview.DISABLED)
                    main { player.stop() }
                    MpvContentFixtureProvider.opens.set(0)
                    load(uri, "factory-content")
                    check(MpvContentFixtureProvider.opens.get() > 0)
                    request("factory-content", -175, mode == SessionAudioDelayPreview.LOCAL_FILE_AND_CONTENT)
                    main { player.stop() }
                    Log.i(TAG, "PASS factory mode=$mode file=${mode != SessionAudioDelayPreview.DISABLED} content=${mode == SessionAudioDelayPreview.LOCAL_FILE_AND_CONTENT}")
                } finally {
                    main { scope.cancel(); session?.player?.release() }
                }
            }
        } finally {
            main { activity?.finish() }
            file.delete()
            app.deleteSharedPreferences(prefsName)
        }
    }

    private companion object { const val TAG = "eRKVISION.MpvContent" }
}
