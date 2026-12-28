package dev.jdtech.jellyfin

import android.app.ActivityManager
import android.app.Application
import android.os.Process
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import dev.jdtech.jellyfin.application.log.service.PlaybackLog
import dev.jdtech.jellyfin.application.ratings.port.RatingsCredentialStore
import dev.jdtech.jellyfin.ce.watchnext.WatchNextSync
import dev.jdtech.jellyfin.core.session.ServerSessionKeeper
import dev.jdtech.jellyfin.core.session.UserDataPushListener
import dev.jdtech.jellyfin.database.ServerDatabaseStartup
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.JellyfinImageCacheStrategy
import dev.jdtech.jellyfin.utils.JellyfinImageSizeInterceptor
import dev.jdtech.jellyfin.utils.PlaybackLogTree
import javax.inject.Inject
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.launch
import okio.Path.Companion.toOkioPath
import timber.log.Timber

@HiltAndroidApp
class BaseApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var ratingsCredentials: Lazy<RatingsCredentialStore>

    @Inject lateinit var playbackLog: PlaybackLog

    @Inject lateinit var workerFactory: HiltWorkerFactory

    @Inject lateinit var serverSessionKeeper: Lazy<ServerSessionKeeper>
    @Inject lateinit var userDataPushListener: Lazy<UserDataPushListener>

    @Inject lateinit var watchNextSync: WatchNextSync

    @Inject lateinit var databaseStartup: ServerDatabaseStartup

    internal lateinit var databaseReady: Deferred<Boolean>
        private set

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        // Hilt's generated superclass injects application-wide dependencies
        // before returning. Isolated archive workers have no app preferences,
        // database, network or background-work authority. Application.onCreate
        // is otherwise a no-op; skip the Hilt path only in an OS-isolated process.
        if (Process.isIsolated()) return
        super.onCreate()

        // Admit or migrate the optional legacy key even when ratings are switched off.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try { ratingsCredentials.get().read() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { Timber.w("Ratings credential storage unavailable") }
        }

        // CE: warnings and errors (such as "Player error") reach logcat in every build, so a
        // playback error on a TV box can be read with adb. Debug builds log everything.
        Timber.plant(if (BuildConfig.DEBUG) Timber.DebugTree() else WarningTree())
        // CE (#961): every build, for the playback log in About.
        Timber.plant(PlaybackLogTree(playbackLog))

        // Issue #52: correct an "aaudio" value left in preferences by the old default.
        appPreferences.migrateMpvAudioOutput()
        // CE (#271): the old media segment switches become one action per segment type.
        appPreferences.migrateMediaSegmentActions()
        // CE (#281): the Offline Mode setting is gone; its stored value goes too.
        appPreferences.removeOfflineMode()
        appPreferences.useTvImageCacheSize()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        databaseReady = scope.async {
            databaseStartup.canOpen().also { ready ->
                if (ready) {
                    watchNextSync.start()
                    serverSessionKeeper.get().start()
                    userDataPushListener.get().start()
                } else {
                    scope.launch(Dispatchers.IO) { watchNextSync.requestRecoveryCleanup() }
                }
            }
        }
    }

    @OptIn(ExperimentalCoilApi::class, ExperimentalTime::class)
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(
                    JellyfinImageSizeInterceptor {
                        appPreferences.getValue(appPreferences.imageDisplaySize)
                    },
                )
                add(OkHttpNetworkFetcherFactory(cacheStrategy = { JellyfinImageCacheStrategy() }))
                add(SvgDecoder.Factory())
            }
            .memoryCache {
                val memoryClassMb = getSystemService(ActivityManager::class.java).memoryClass
                MemoryCache.Builder().maxSizeBytes(imageMemoryCacheBytes(memoryClassMb)).build()
            }
            .diskCachePolicy(
                if (appPreferences.getValue(appPreferences.imageCache)) CachePolicy.ENABLED
                else CachePolicy.DISABLED,
            )
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(
                        appPreferences.getValue(appPreferences.imageCacheSize) * 1024L * 1024,
                    )
                    .build()
            }
            .crossfade(true)
            .build()
    }
}

/**
 * The TV image memory cache: [MEMORY_CACHE_PERCENT] of the app's memory, at most
 * [MEMORY_CACHE_MAX_MB]. More than Coil's default, so the Home hero's prefetched backdrops (#155),
 * about 4 MB each at 1080p, fit next to the posters on screen without pushing them out. The cap
 * keeps a box with a large heap from holding on to more than it needs.
 */
internal fun imageMemoryCacheBytes(memoryClassMb: Int): Long =
    minOf(memoryClassMb * MEMORY_CACHE_PERCENT / 100, MEMORY_CACHE_MAX_MB) * 1024L * 1024

/**
 * Sets the image disk cache to [TV_IMAGE_CACHE_SIZE_MB] while the user hasn't picked a size. The
 * Home hero prefetches screen-sized backdrops (#155), which fill the phone's 20 MB default within
 * minutes and push the posters out, so they come over the network again after a restart. Written to
 * the preference, not only used, so Settings shows the size in use.
 */
internal fun AppPreferences.useTvImageCacheSize() {
    if (!sharedPreferences.contains(imageCacheSize.backendName)) {
        setValue(imageCacheSize, TV_IMAGE_CACHE_SIZE_MB)
    }
}

internal const val TV_IMAGE_CACHE_SIZE_MB = 100

/**
 * Release diagnostics allow only the bounded, non-identifying video callback
 * records at INFO. General INFO/debug logs remain excluded from logcat.
 */
private const val VIDEO_EVIDENCE_TAG = "eRKVISION.VideoEvidence"
private val videoDecoderEvidence = Regex("decoder_initialized name=[A-Za-z0-9._-]{1,128}")
private val videoSizeEvidence = Regex("(decoder_input|reported_video_size) size=(unknown|[1-9][0-9]{0,4}x[1-9][0-9]{0,4})")

internal fun releaseVideoEvidenceAllowed(tag: String?, priority: Int, message: String): Boolean =
    priority == Log.INFO && tag == VIDEO_EVIDENCE_TAG &&
        (message == "first_frame_observed" || videoDecoderEvidence.matches(message) || videoSizeEvidence.matches(message))

/**
 * Keep warnings/errors redacted as before. Only fixed-shape video observations
 * may be sent at INFO; never send general log lines or throwable text via this exception.
 */
private class WarningTree : Timber.DebugTree() {
    override fun isLoggable(tag: String?, priority: Int): Boolean =
        priority >= Log.WARN || (priority == Log.INFO && tag == VIDEO_EVIDENCE_TAG)

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        if (priority >= Log.WARN) {
            super.log(priority, tag, PlaybackLog.redact(message), t)
        } else if (t == null && releaseVideoEvidenceAllowed(tag, priority, message)) {
            super.log(priority, tag, message, null)
        }
    }
}

private const val MEMORY_CACHE_PERCENT = 30
private const val MEMORY_CACHE_MAX_MB = 96
