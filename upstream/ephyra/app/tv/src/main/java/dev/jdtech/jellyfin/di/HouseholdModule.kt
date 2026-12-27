package dev.jdtech.jellyfin.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.application.profiles.port.HouseholdKeyVault
import dev.jdtech.jellyfin.application.metadata.port.LocalMetadataBindings
import dev.jdtech.jellyfin.application.profiles.port.HouseholdPairingControls
import dev.jdtech.jellyfin.application.profiles.port.HouseholdProfileStore
import dev.jdtech.jellyfin.application.profiles.service.HouseholdMigratingStore
import dev.jdtech.jellyfin.application.profiles.service.HouseholdPairingController
import dev.jdtech.jellyfin.application.profiles.service.HouseholdProfileService
import dev.jdtech.jellyfin.database.FileHouseholdProfileStore
import dev.jdtech.jellyfin.database.FileProfilePinAttemptStore
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/** App composition root: combines the existing local data adapter and device key vault. */
@Module
@InstallIn(SingletonComponent::class)
object HouseholdModule {
    @Singleton
    @Provides
    fun provideMigratingHouseholdStore(@ApplicationContext context:Context,
        vault:Provider<HouseholdKeyVault>):HouseholdMigratingStore {
        val root=File(context.noBackupFilesDir,"household")
        return HouseholdMigratingStore(FileHouseholdProfileStore(File(root,"profiles.json")),{vault.get()},root)
    }
    @Provides
    fun provideHouseholdProfileStore(store:HouseholdMigratingStore):HouseholdProfileStore=store
    @Singleton @Provides
    fun provideHouseholdPairingControls(store:HouseholdMigratingStore):HouseholdPairingControls=HouseholdPairingController(store)
    @Singleton @Provides
    fun provideHouseholdProfileService(@ApplicationContext context:Context,
        store:HouseholdProfileStore, bindings:LocalMetadataBindings):HouseholdProfileService =
        HouseholdProfileService(store, metadataBindings=bindings,
            pinAttempts=FileProfilePinAttemptStore(File(context.noBackupFilesDir,"household-pin-attempts")))
}
