package dev.jdtech.jellyfin.di

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.application.catalog.port.NextUpMaxDays
import dev.jdtech.jellyfin.application.downloads.port.DownloadSettings
import dev.jdtech.jellyfin.application.ratings.port.ExternalRatingsSettings
import dev.jdtech.jellyfin.application.ratings.port.RatingsCredentialStore
import dev.jdtech.jellyfin.application.server.port.CurrentServerId
import dev.jdtech.jellyfin.application.server.port.CurrentServerSelection
import dev.jdtech.jellyfin.application.server.port.NetworkTimeouts
import dev.jdtech.jellyfin.application.settings.port.DetailPageSettings
import dev.jdtech.jellyfin.application.settings.port.DetailSections
import dev.jdtech.jellyfin.application.settings.port.HomeSettings
import dev.jdtech.jellyfin.application.settings.port.InterfaceSettings
import dev.jdtech.jellyfin.application.settings.port.LibrarySettings
import dev.jdtech.jellyfin.application.settings.port.MediaSegmentSettings
import dev.jdtech.jellyfin.application.settings.port.PlayerSettings
import dev.jdtech.jellyfin.application.settings.port.SignedInUser
import dev.jdtech.jellyfin.application.settings.port.StillWatchingSettings
import dev.jdtech.jellyfin.application.userdata.port.ResumeThresholdsStore
import dev.jdtech.jellyfin.core.settings.SharedPreferencesResumeThresholdsStore
import dev.jdtech.jellyfin.domain.catalog.model.PosterSize
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.playback.model.AutoPlayNextSetting
import dev.jdtech.jellyfin.domain.playback.model.QualityNetwork
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.Constants
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** #918: [DownloadSettings] over the preferences, each value read from them on every call. */
@Singleton
class AppPreferencesDownloadSettings @Inject constructor(private val preferences: AppPreferences) :
    DownloadSettings {
    override val maxConcurrentDownloads: Int
        get() = preferences.getValue(preferences.maxConcurrentDownloads)

    override val downloadStorageIndex: String?
        get() = preferences.getValue(preferences.downloadStorageIndex)

    override val downloadTranscodeDolbyVision: Boolean
        get() = preferences.getValue(preferences.downloadTranscodeDolbyVision)

    override val downloadOverMobileData: Boolean
        get() = preferences.getValue(preferences.downloadOverMobileData)

    override val downloadWhenRoaming: Boolean
        get() = preferences.getValue(preferences.downloadWhenRoaming)

    override val smartDownloads: Boolean
        get() = preferences.getValue(preferences.smartDownloads)

    override var smartDownloadsSince: Long
        get() = preferences.getValue(preferences.smartDownloadsSince)
        set(value) = preferences.setValue(preferences.smartDownloadsSince, value)

    override val smartDownloadsKeepReady: Int
        get() = preferences.getValue(preferences.smartDownloadsKeepReady)
}

/**
 * #918: [CurrentServerId] from the `currentServer` preference, read on every call. Since #969 also
 * the [CurrentServerSelection] of the screens, over the same preference.
 */
@Singleton
class AppPreferencesCurrentServerId @Inject constructor(private val preferences: AppPreferences) :
    CurrentServerSelection {
    override fun get(): ServerId? = preferences.currentServerId()

    override fun observe(): Flow<ServerId?> = preferences.observeCurrentServerId()

    override fun select(id: ServerId?) = preferences.setCurrentServerId(id)
}

/** #918: [NextUpMaxDays] from the home screen's Next Up preference, read on every call. */
@Singleton
class AppPreferencesNextUpMaxDays @Inject constructor(private val preferences: AppPreferences) :
    NextUpMaxDays {
    override fun get(): Int = preferences.getValue(preferences.homeNextUpMaxDays)
}

/**
 * #918: [NetworkTimeouts] from the network preferences, read on every call. The Jellyfin adapter
 * reads them once, when it makes its client.
 */
@Singleton
class AppPreferencesNetworkTimeouts @Inject constructor(private val preferences: AppPreferences) :
    NetworkTimeouts {
    override fun requestTimeout(): Long = preferences.getValue(preferences.requestTimeout)

    override fun connectTimeout(): Long = preferences.getValue(preferences.connectTimeout)

    override fun socketTimeout(): Long = preferences.getValue(preferences.socketTimeout)
}

/** CE (#331): [ExternalRatingsSettings] from the ratings switch and key, read on every call. */
@Singleton
class AppPreferencesExternalRatingsSettings
@Inject
constructor(private val preferences: AppPreferences, private val credentials: RatingsCredentialStore) : ExternalRatingsSettings {
    override val enabled: Boolean
        get() = preferences.getValue(preferences.externalRatings)

    override val apiKey: String?
        get() = try { credentials.read() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
}

/** #969: [PlayerSettings] from the player preferences, read on every call; the cap written too. */
@Singleton
class AppPreferencesPlayerSettings @Inject constructor(private val preferences: AppPreferences) :
    PlayerSettings {
    override val backend: String
        get() = preferences.getValue(preferences.playerBackend)

    override val backgroundAudio: Boolean
        get() = preferences.getValue(preferences.playerBackgroundAudio)

    override val autoPlayNext: AutoPlayNextSetting
        get() = autoPlayNextSetting(preferences.getValue(preferences.playerAutoPlayNext))

    override val upNextCard: Boolean
        get() = preferences.getValue(preferences.playerUpNextCard)

    override val trickplay: Boolean
        get() = preferences.getValue(preferences.playerTrickplay)

    override val matchRefreshRate: Boolean
        get() = preferences.getValue(preferences.playerTvMatchRefreshRate)

    override val matchDisplayResolution: Boolean
        get() = preferences.getValue(preferences.playerTvMatchDisplayResolution)

    override val directPlayDolbyVision: Boolean
        get() = preferences.getValue(preferences.playerDirectPlayDolbyVision)

    override val preferredAudioLanguage: String?
        get() =
            preferences.getValue(preferences.preferredAudioLanguage).takeUnless {
                it == AppPreferences.ORIGINAL_LANGUAGE
            }

    override val preferOriginalAudioLanguage: Boolean
        get() =
            preferences.getValue(preferences.preferredAudioLanguage) ==
                AppPreferences.ORIGINAL_LANGUAGE

    override fun maxBitrate(network: QualityNetwork): Int =
        preferences.getValue(preferences.maxBitrate(network))

    override fun setMaxBitrate(network: QualityNetwork, bitrate: Int) =
        preferences.setValue(preferences.maxBitrate(network), bitrate)
}

/**
 * The stored "Play next episode automatically" value as the setting. Unset and unknown values
 * follow the server, as they did when the player read the string itself.
 */
internal fun autoPlayNextSetting(value: String?): AutoPlayNextSetting =
    when (value) {
        Constants.PlayerAutoPlayNext.ON -> AutoPlayNextSetting.ON
        Constants.PlayerAutoPlayNext.OFF -> AutoPlayNextSetting.OFF
        else -> AutoPlayNextSetting.SERVER
    }

/** #969: [StillWatchingSettings] from the prompt's preferences, read on every call. */
@Singleton
class AppPreferencesStillWatchingSettings
@Inject
constructor(private val preferences: AppPreferences) : StillWatchingSettings {
    override val enabled: Boolean
        get() = preferences.getValue(preferences.stillWatchingEnabled)

    override val afterEpisodes: Int
        get() = preferences.getValue(preferences.stillWatchingAfterEpisodes)

    override val afterMinutes: Int
        get() = preferences.getValue(preferences.stillWatchingAfterMinutes)

    override val promptTimeoutSeconds: Int
        get() = preferences.getValue(preferences.stillWatchingPromptTimeoutSeconds)
}

/** #969: [MediaSegmentSettings] from the media segment preferences, read on every call. */
@Singleton
class AppPreferencesMediaSegmentSettings
@Inject
constructor(private val preferences: AppPreferences) : MediaSegmentSettings {
    override val actions: Map<String, String>
        get() =
            preferences.playerMediaSegmentsActions.mapValues { (_, preference) ->
                preferences.getValue(preference)
            }

    override val skipButtonDurationSeconds: Long
        get() = preferences.getValue(preferences.playerMediaSegmentsSkipButtonDuration)

    override val nextEpisodeThresholdMs: Long
        get() = preferences.getValue(preferences.playerMediaSegmentsNextEpisodeThreshold)

    override val autoSkipMode: String
        get() = preferences.getValue(preferences.playerMediaSegmentsAutoSkipMode)

    override val onSeekBar: Boolean
        get() = preferences.getValue(preferences.playerMediaSegmentsOnSeekBar)
}

/** #969: [InterfaceSettings] as flows of the interface preferences. */
@Singleton
class AppPreferencesInterfaceSettings @Inject constructor(private val preferences: AppPreferences) :
    InterfaceSettings {
    override val dynamicColors: Flow<Boolean>
        get() = preferences.observe(preferences.dynamicColors)

    override val showFavoritesTab: Flow<Boolean>
        get() = preferences.observe(preferences.showFavoritesTab)

    override val hideSpoilers: Flow<Boolean>
        get() = preferences.observe(preferences.hideSpoilers)

    override val sideBackdrop: Flow<Boolean>
        get() = preferences.observe(preferences.sideBackdrop)

    override val askUserOnStart: Flow<Boolean>
        get() = preferences.observe(preferences.askUserOnStart)

    override val posterSize: Flow<PosterSize>
        get() = preferences.observe(preferences.posterSize).map(PosterSize::fromStored)
}

/** #969: [DetailPageSettings] from the detail page preferences, read on every call. */
@Singleton
class AppPreferencesDetailPageSettings
@Inject
constructor(private val preferences: AppPreferences) : DetailPageSettings {
    override val castAndCrew: Boolean
        get() = preferences.getValue(preferences.displayCastAndCrew)

    override val credits: Boolean
        get() = preferences.getValue(preferences.detailCredits)

    override val sections: DetailSections
        get() =
            DetailSections(
                criticRating = preferences.getValue(preferences.detailCriticRating),
                tagline = preferences.getValue(preferences.detailTagline),
                studios = preferences.getValue(preferences.detailStudios),
                airSchedule = preferences.getValue(preferences.detailAirSchedule),
                watchHistory = preferences.getValue(preferences.detailWatchHistory),
                externalLinks = preferences.getValue(preferences.detailExternalLinks),
                extras = preferences.getValue(preferences.detailExtras),
                collections = preferences.getValue(preferences.detailCollections),
                similar = preferences.getValue(preferences.detailSimilar),
            )

    override val themeMusic: Boolean
        get() = preferences.getValue(preferences.tvThemeMusic)
}

/** #969: [HomeSettings] from the home preferences, read on every call. */
@Singleton
class AppPreferencesHomeSettings @Inject constructor(private val preferences: AppPreferences) :
    HomeSettings {
    override val episodeImages: Boolean
        get() = preferences.getValue(preferences.homeEpisodeImages)

    override val cacheRows: Boolean
        get() = preferences.getValue(preferences.homeCache)
}

/** #969: [LibrarySettings] over the sort and filter preferences, read and written on every call. */
@Singleton
class AppPreferencesLibrarySettings @Inject constructor(private val preferences: AppPreferences) :
    LibrarySettings {
    override var sortBy: String
        get() = preferences.getValue(preferences.sortBy)
        set(value) = preferences.setValue(preferences.sortBy, value)

    override var sortOrder: String
        get() = preferences.getValue(preferences.sortOrder)
        set(value) = preferences.setValue(preferences.sortOrder, value)

    override var filterWatched: Boolean
        get() = preferences.getValue(preferences.filterWatched)
        set(value) = preferences.setValue(preferences.filterWatched, value)
}

/** #969: [SignedInUser] as a flow of the saved session's user. */
@Singleton
class AppPreferencesSignedInUser @Inject constructor(private val preferences: AppPreferences) :
    SignedInUser {
    override fun observe(): Flow<UserId?> =
        preferences.observe(preferences.sessionUserId).map { it?.toUserId() }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AppPreferencesPortsModule {
    @Binds abstract fun bindDownloadSettings(impl: AppPreferencesDownloadSettings): DownloadSettings

    @Binds abstract fun bindCurrentServerId(impl: AppPreferencesCurrentServerId): CurrentServerId

    @Binds
    abstract fun bindCurrentServerSelection(
        impl: AppPreferencesCurrentServerId,
    ): CurrentServerSelection

    @Binds abstract fun bindNextUpMaxDays(impl: AppPreferencesNextUpMaxDays): NextUpMaxDays

    @Binds abstract fun bindNetworkTimeouts(impl: AppPreferencesNetworkTimeouts): NetworkTimeouts

    @Binds
    abstract fun bindExternalRatingsSettings(
        impl: AppPreferencesExternalRatingsSettings,
    ): ExternalRatingsSettings

    @Binds abstract fun bindPlayerSettings(impl: AppPreferencesPlayerSettings): PlayerSettings

    @Binds
    abstract fun bindStillWatchingSettings(
        impl: AppPreferencesStillWatchingSettings,
    ): StillWatchingSettings

    @Binds
    abstract fun bindMediaSegmentSettings(
        impl: AppPreferencesMediaSegmentSettings,
    ): MediaSegmentSettings

    @Binds
    abstract fun bindInterfaceSettings(impl: AppPreferencesInterfaceSettings): InterfaceSettings

    @Binds
    abstract fun bindDetailPageSettings(impl: AppPreferencesDetailPageSettings): DetailPageSettings

    @Binds abstract fun bindHomeSettings(impl: AppPreferencesHomeSettings): HomeSettings

    @Binds abstract fun bindLibrarySettings(impl: AppPreferencesLibrarySettings): LibrarySettings

    @Binds abstract fun bindSignedInUser(impl: AppPreferencesSignedInUser): SignedInUser

    companion object {
        /**
         * CE (#637), #918: the resume settings of each server, in the preferences' own file under
         * the keys `data` used.
         */
        @Singleton
        @Provides
        fun provideResumeThresholdsStore(preferences: AppPreferences): ResumeThresholdsStore =
            SharedPreferencesResumeThresholdsStore(preferences.sharedPreferences)
    }
}
