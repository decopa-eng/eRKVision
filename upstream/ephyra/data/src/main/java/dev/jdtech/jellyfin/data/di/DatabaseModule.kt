package dev.jdtech.jellyfin.data.di

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.application.catalog.port.StoredItemLists
import dev.jdtech.jellyfin.application.catalog.port.StoredItemSources
import dev.jdtech.jellyfin.application.catalog.port.StoredItems
import dev.jdtech.jellyfin.application.downloads.port.DownloadList
import dev.jdtech.jellyfin.application.downloads.port.DownloadMediaStreams
import dev.jdtech.jellyfin.application.downloads.port.DownloadSegmentsAndTrickplay
import dev.jdtech.jellyfin.application.downloads.port.DownloadSources
import dev.jdtech.jellyfin.application.downloads.port.DownloadUserData
import dev.jdtech.jellyfin.application.downloads.port.DownloadedFiles
import dev.jdtech.jellyfin.application.downloads.port.DownloadedItemRows
import dev.jdtech.jellyfin.application.downloads.port.QueuedDownloads
import dev.jdtech.jellyfin.application.playback.port.StoredTrackPreferences
import dev.jdtech.jellyfin.application.profiles.port.UserLocks
import dev.jdtech.jellyfin.application.profiles.service.ProfileLock
import dev.jdtech.jellyfin.application.server.port.ServerAddresses
import dev.jdtech.jellyfin.application.server.port.StoredServers
import dev.jdtech.jellyfin.application.server.port.StoredUsers
import dev.jdtech.jellyfin.application.userdata.port.PendingUserDataStore
import dev.jdtech.jellyfin.data.files.DownloadedFilesOnDisk
import dev.jdtech.jellyfin.database.MIGRATION_6_7
import dev.jdtech.jellyfin.database.StoredTokenCipher
import dev.jdtech.jellyfin.database.StoredCredentialKeyAccess
import dev.jdtech.jellyfin.database.jellyfinCredentialAdmission
import dev.jdtech.jellyfin.database.jellyfinCredentialMigration
import dev.jdtech.jellyfin.database.RoomDownloadStore
import dev.jdtech.jellyfin.database.RoomPendingUserDataStore
import dev.jdtech.jellyfin.database.RoomServerStore
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import java.io.File
import javax.inject.Singleton

/**
 * The Room database and the store ports over it (#899). In `data` since part C1, like
 * `JellyfinServerModule` in `server/jellyfin`: only the apps depend on this module, so only they
 * see the DAO.
 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Singleton
    @Provides
    fun provideServerDatabase(@ApplicationContext app: Context, keys: StoredCredentialKeyAccess): ServerDatabase =
        Room.databaseBuilder(app.applicationContext, ServerDatabase::class.java, "servers")
            .setDriver(AndroidSQLiteDriver())
            .addMigrations(
                MIGRATION_6_7,
                jellyfinCredentialMigration(StoredTokenCipher(keys.requireExisting)) { keys.provisionForEmptyOrLegacyDatabase() },
            )
            .addCallback(jellyfinCredentialAdmission(
                provision = { keys.provisionForEmptyOrLegacyDatabase() },
                requireExisting = { keys.requireExisting() },
            ))
            // Version 1 predates the supported migrations. Newer databases must stay intact.
            .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1)
            .build()

    @Provides
    fun provideServerDatabaseDao(database: ServerDatabase): ServerDatabaseDao =
        database.getServerDatabaseDao()

    /** #899: what the user data sync reads and writes in Room. */
    @Singleton
    @Provides
    fun providePendingUserDataStore(database: ServerDatabaseDao, keys: StoredCredentialKeyAccess): PendingUserDataStore =
        RoomPendingUserDataStore(database, StoredTokenCipher(keys.requireExisting))

    /**
     * #899: the saved servers, addresses and users. #967: one store, bound as each of its roles.
     */
    @Singleton
    @Provides
    fun provideRoomServerStore(database: ServerDatabaseDao, keys: StoredCredentialKeyAccess): RoomServerStore =
        RoomServerStore(database, StoredTokenCipher(keys.requireExisting))

    @Provides fun provideStoredServers(store: RoomServerStore): StoredServers = store

    @Provides fun provideServerAddresses(store: RoomServerStore): ServerAddresses = store

    @Provides fun provideStoredUsers(store: RoomServerStore): StoredUsers = store

    @Provides fun provideUserLocks(store: RoomServerStore): UserLocks = store

    @Provides
    fun provideStoredTrackPreferences(store: RoomServerStore): StoredTrackPreferences = store

    // CE (#299): one per process, so an unlocked profile stays unlocked across screens.
    @Singleton
    @Provides
    fun provideProfileLock(storedUsers: StoredUsers, userLocks: UserLocks): ProfileLock =
        ProfileLock(storedUsers, userLocks)

    // #899: the download rows, for the downloader, the queue, Smart Downloads and the screens.
    // #967:
    // one store, bound as each of its roles.
    @Singleton
    @Provides
    fun provideRoomDownloadStore(database: ServerDatabaseDao): RoomDownloadStore =
        RoomDownloadStore(database)

    @Provides fun provideDownloadList(store: RoomDownloadStore): DownloadList = store

    @Provides fun provideDownloadedItemRows(store: RoomDownloadStore): DownloadedItemRows = store

    @Provides fun provideDownloadSources(store: RoomDownloadStore): DownloadSources = store

    @Provides
    fun provideDownloadMediaStreams(store: RoomDownloadStore): DownloadMediaStreams = store

    @Provides
    fun provideDownloadSegmentsAndTrickplay(
        store: RoomDownloadStore,
    ): DownloadSegmentsAndTrickplay = store

    @Provides fun provideDownloadUserData(store: RoomDownloadStore): DownloadUserData = store

    @Provides fun provideQueuedDownloads(store: RoomDownloadStore): QueuedDownloads = store

    // #966: what the repository's stored fallback reads.
    @Provides fun provideStoredItems(store: RoomDownloadStore): StoredItems = store

    @Provides fun provideStoredItemSources(store: RoomDownloadStore): StoredItemSources = store

    @Provides fun provideStoredItemLists(store: RoomDownloadStore): StoredItemLists = store

    /** #966: the images and trickplay sheets a download keeps in the app's files directory. */
    @Provides
    fun provideDownloadedFiles(@ApplicationContext context: Context): DownloadedFiles =
        DownloadedFilesOnDisk(context)
}
