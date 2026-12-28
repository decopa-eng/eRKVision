package dev.jdtech.jellyfin.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.application.server.port.ServerCredentialKeys
import dev.jdtech.jellyfin.database.StoredCredentialKeyAccess
import javax.inject.Singleton

/** Compose Room's database admission with the device-owned Keystore adapter. */
@Module
@InstallIn(SingletonComponent::class)
object StoredCredentialModule {
    @Singleton @Provides
    fun provideStoredCredentialKeyAccess(keys: ServerCredentialKeys): StoredCredentialKeyAccess =
        StoredCredentialKeyAccess(keys::requireExisting, keys::provisionForEmptyOrLegacyDatabase)
}
