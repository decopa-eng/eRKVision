package dev.jdtech.jellyfin.device.di

import android.app.Application
import android.content.SharedPreferences
import dev.jdtech.jellyfin.application.ratings.port.RatingsCredentialStore
import dev.jdtech.jellyfin.device.AndroidRatingsCredentialStore
import dev.jdtech.jellyfin.application.server.port.ServerCredentialKeys
import dev.jdtech.jellyfin.device.AndroidServerCredentialKeys
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.profiles.port.HouseholdKeyVault
import dev.jdtech.jellyfin.application.profiles.port.HouseholdPeerDiscovery
import dev.jdtech.jellyfin.device.HouseholdAndroidKeyVault
import dev.jdtech.jellyfin.device.HouseholdNsdDiscoveryImpl
import dev.jdtech.jellyfin.application.device.port.NetworkSignals
import dev.jdtech.jellyfin.application.device.port.RuntimePermissions
import dev.jdtech.jellyfin.application.device.port.StorageVolumes
import dev.jdtech.jellyfin.device.NetworkSignalsImpl
import dev.jdtech.jellyfin.device.RuntimePermissionsImpl
import dev.jdtech.jellyfin.device.StorageVolumesImpl
import dev.jdtech.jellyfin.domain.playback.port.DeviceCodecs
import dev.jdtech.jellyfin.player.DeviceCodecProbe
import dev.jdtech.jellyfin.utils.NetworkConnectivityImpl
import javax.inject.Singleton

/**
 * The adapters over the device (#965): the codec probe, moved from `data`'s
 * `MediaRepositoryModule`, and the connectivity check, moved from `core`'s `NetworkModule`.
 * Since #998 also the network callbacks and the permission states; since #969 the storage of the
 * downloads.
 */
@Module
@InstallIn(SingletonComponent::class)
object DeviceModule {
    @Singleton @Provides
    fun provideRatingsCredentialStore(preferences: SharedPreferences): RatingsCredentialStore =
        AndroidRatingsCredentialStore(preferences)

    @Singleton @Provides
    fun provideServerCredentialKeys(): ServerCredentialKeys = AndroidServerCredentialKeys()

    @Singleton @Provides
    fun provideHouseholdKeyVault(application:Application):HouseholdKeyVault = HouseholdAndroidKeyVault(application)

    @Singleton @Provides
    fun provideHouseholdPeerDiscovery(application: Application): HouseholdPeerDiscovery = HouseholdNsdDiscoveryImpl(application)

    @Singleton
    @Provides
    fun provideDeviceCodecs(application: Application): DeviceCodecs = DeviceCodecProbe(application)

    @Singleton
    @Provides
    fun provideNetworkConnectivity(impl: NetworkConnectivityImpl): NetworkConnectivity = impl

    @Singleton @Provides fun provideNetworkSignals(impl: NetworkSignalsImpl): NetworkSignals = impl

    @Singleton
    @Provides
    fun provideRuntimePermissions(impl: RuntimePermissionsImpl): RuntimePermissions = impl

    @Singleton @Provides fun provideStorageVolumes(impl: StorageVolumesImpl): StorageVolumes = impl
}
