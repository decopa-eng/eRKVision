package dev.jdtech.jellyfin

import android.app.Application
import android.os.Process
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import com.google.android.material.color.DynamicColors
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import dev.jdtech.jellyfin.application.downloads.service.DownloadQueue
import dev.jdtech.jellyfin.application.log.service.PlaybackLog
import dev.jdtech.jellyfin.application.ratings.port.RatingsCredentialStore
import dev.jdtech.jellyfin.core.presentation.downloader.SmartDownloads
import dev.jdtech.jellyfin.core.reachability.ServerReachability
import dev.jdtech.jellyfin.core.session.ServerSessionKeeper
import dev.jdtech.jellyfin.core.session.UserDataPushListener
import dev.jdtech.jellyfin.database.ServerDatabaseStartup
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.JellyfinImageCacheStrategy
import dev.jdtech.jellyfin.utils.JellyfinImageSizeInterceptor
import dev.jdtech.jellyfin.utils.PlaybackLogTree
import dev.jdtech.jellyfin.work.MpvCleanupWorker
import dev.jdtech.jellyfin.work.OrphanSweepWorker
import dev.jdtech.jellyfin.work.UserDataSync
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import okio.Path.Companion.toOkioPath
import timber.log.Timber

@HiltAndroidApp
class BaseApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var ratingsCredentials: Lazy<RatingsCredentialStore>

    @Inject lateinit var playbackLog: PlaybackLog

    @Inject lateinit var workerFactory: HiltWorkerFactory

    // Session restoration may open Room during injection when no preference snapshot exists.
    @Inject lateinit var serverSessionKeeper: Lazy<ServerSessionKeeper>
    @Inject lateinit var userDataPushListener: Lazy<UserDataPushListener>

    @Inject lateinit var downloadQueue: Lazy<DownloadQueue>

    @Inject lateinit var smartDownloads: Lazy<SmartDownloads>

    @Inject lateinit var userDataSync: Lazy<UserDataSync>

    @Inject lateinit var serverReachability: Lazy<ServerReachability>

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

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        // CE (#961): every build, for the playback log in About.
        Timber.plant(PlaybackLogTree(playbackLog))

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val mode =
                when (appPreferences.getValue(appPreferences.theme)) {
                    "system" -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            AppCompatDelegate.setDefaultNightMode(mode)
        }

        if (appPreferences.getValue(appPreferences.dynamicColors)) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }

        // Issue #52: correct an "aaudio" value left in preferences by the old default.
        appPreferences.migrateMpvAudioOutput()
        // CE (#271): the old media segment switches become one action per segment type.
        appPreferences.migrateMediaSegmentActions()
        // CE (#281): the Offline Mode setting is gone; its stored value goes too.
        appPreferences.removeOfflineMode()
        // CE (#837): the one streaming quality becomes the one for Wi-Fi and for mobile data.
        appPreferences.migrateMaxBitratePerNetwork()

        databaseReady =
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).async {
                databaseStartup.canOpen().also { if (it) startBackgroundServices() }
            }
    }

    private fun startBackgroundServices() {
        // Smart Downloads reacts to the player reporting a stop, which can happen at any time.
        smartDownloads.get().start()

        // CE (#334): keep the session list on the server in step with the app.
        serverSessionKeeper.get().start()
        // CE (#660): open pages follow what the server pushes about the user's watch data.
        userDataPushListener.get().start()

        // CE (#281): know while the app runs whether the server answers, for the banner that
        // points at Downloads. Takes over the network callback the sync below had.
        serverReachability.get().start()

        // CE (#552): send progress watched offline as soon as the server can be reached again.
        userDataSync.get().start()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // CE (#250): WorkManager is set up here, off the main thread, rather than in onCreate.
            val workManager = WorkManager.getInstance(applicationContext)

            // CE (#250): leave the first seconds to the Home screen's own requests.
            userDataSync.get().request(initialDelaySeconds = SYNC_INITIAL_DELAY_SECONDS)

            if (!appPreferences.getValue(appPreferences.mpvMigrated)) {
                scheduleMpvCleanup(workManager)
            }

            // Daily sweep of DB rows and files left behind by crashes or external deletions. It
            // no longer also runs at every start (#250): restoring does not need it, a partial
            // whose file is gone is downloaded again from the start.
            workManager.enqueueUniquePeriodicWork(
                "orphan-sweep",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<OrphanSweepWorker>(1, TimeUnit.DAYS).build(),
            )

            // Re-attach any downloads that were in-flight before process death. The OkHttp
            // engine is in-process and does not survive, so partials are resumed via Range.
            try {
                downloadQueue.get().restoreAll()
            } catch (e: Exception) {
                Timber.e(e, "Failed to restore active downloads")
            }
        }
    }

    @OptIn(ExperimentalCoilApi::class, ExperimentalTime::class)
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(context)
            .components {
                add(
                    JellyfinImageSizeInterceptor {
                        appPreferences.getValue(appPreferences.imageDisplaySize)
                    },
                )
                add(OkHttpNetworkFetcherFactory(cacheStrategy = { JellyfinImageCacheStrategy() }))
                add(SvgDecoder.Factory())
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

    private fun scheduleMpvCleanup(workManager: WorkManager) {
        val cleanupRequest = OneTimeWorkRequestBuilder<MpvCleanupWorker>().build()

        workManager.enqueueUniqueWork(
            uniqueWorkName = "mpv_cleanup",
            existingWorkPolicy = ExistingWorkPolicy.KEEP,
            request = cleanupRequest,
        )
    }
}

private const val SYNC_INITIAL_DELAY_SECONDS = 10L
