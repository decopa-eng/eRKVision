package dev.jdtech.jellyfin.database

import androidx.room3.AutoMigration
import androidx.room3.ColumnTypeConverters
import androidx.room3.Database
import androidx.room3.DeleteTable
import androidx.room3.RoomDatabase
import androidx.room3.migration.AutoMigrationSpec
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import dev.jdtech.jellyfin.models.EpisodeEntity
import dev.jdtech.jellyfin.models.ItemSourceEntity
import dev.jdtech.jellyfin.models.ItemTrickplayInfoEntity
import dev.jdtech.jellyfin.models.MediaStreamEntity
import dev.jdtech.jellyfin.models.MovieEntity
import dev.jdtech.jellyfin.models.PendingDownloadDto
import dev.jdtech.jellyfin.models.SeasonEntity
import dev.jdtech.jellyfin.models.SegmentEntity
import dev.jdtech.jellyfin.models.SeriesTrackPreferenceDto
import dev.jdtech.jellyfin.models.ServerAddressEntity
import dev.jdtech.jellyfin.models.ServerEntity
import dev.jdtech.jellyfin.models.ShowEntity
import dev.jdtech.jellyfin.models.UserDataEntity
import dev.jdtech.jellyfin.models.UserEntity

@Database(
    entities =
        [
            ServerEntity::class,
            ServerAddressEntity::class,
            UserEntity::class,
            MovieEntity::class,
            ShowEntity::class,
            SeasonEntity::class,
            EpisodeEntity::class,
            ItemSourceEntity::class,
            MediaStreamEntity::class,
            UserDataEntity::class,
            ItemTrickplayInfoEntity::class,
            SegmentEntity::class,
            PendingDownloadDto::class,
            SeriesTrackPreferenceDto::class,
        ],
    version = 28,
    autoMigrations =
        [
            AutoMigration(from = 2, to = 3),
            AutoMigration(from = 3, to = 4),
            AutoMigration(from = 4, to = 5, spec = ServerDatabase.TrickplayMigration::class),
            AutoMigration(from = 5, to = 6, spec = ServerDatabase.IntrosMigration::class),
            AutoMigration(from = 7, to = 8),
            AutoMigration(from = 8, to = 9),
            AutoMigration(from = 9, to = 10),
            AutoMigration(from = 10, to = 11),
            AutoMigration(from = 11, to = 12),
            AutoMigration(from = 12, to = 13),
            AutoMigration(from = 13, to = 14),
            AutoMigration(from = 14, to = 15),
            AutoMigration(from = 15, to = 16),
            AutoMigration(from = 16, to = 17),
            AutoMigration(from = 17, to = 18),
            AutoMigration(from = 18, to = 19, spec = ServerDatabase.LastPlayedDateMigration::class),
            AutoMigration(from = 19, to = 20, spec = ServerDatabase.SegmentsKeyMigration::class),
            AutoMigration(from = 20, to = 21),
            // CE (#1076): movies.kind, "Movie" for the rows there are.
            AutoMigration(from = 21, to = 22),
            AutoMigration(from = 22, to = 23),
            // CE (#1215): originalLanguage of movies, shows and episodes, null for the rows there
            // are.
            AutoMigration(from = 23, to = 24),
            // CE (#1167): the order of a server's addresses and its automatic switch.
            AutoMigration(from = 24, to = 25, spec = ServerDatabase.AddressOrderMigration::class),
            // CE (#1294): the version a queued download asks for, null for the rows there are.
            AutoMigration(from = 25, to = 26),
            // CE (#1294): what version a download took (sources.videoHeight, bitrate, transcoded)
            // and what it was meant to be like (likeName, likeHeight, likeBitrate).
            AutoMigration(from = 26, to = 27),
        ],
)
@ColumnTypeConverters(Converters::class)
abstract class ServerDatabase : RoomDatabase() {
    abstract fun getServerDatabaseDao(): ServerDatabaseDao

    @DeleteTable(tableName = "trickPlayManifests") class TrickplayMigration : AutoMigrationSpec

    @DeleteTable(tableName = "intros") class IntrosMigration : AutoMigrationSpec

    /**
     * CE (#1167): the address each server uses comes first in its order, the others after it, so an
     * upgrade does not move anyone off the address they chose. The others keep the order they are
     * read in between them.
     */
    class AddressOrderMigration : AutoMigrationSpec {
        override suspend fun onPostMigrate(connection: SQLiteConnection) {
            connection.execSQL(
                "UPDATE serverAddresses SET position = 1 WHERE id NOT IN " +
                    "(SELECT currentServerAddressId FROM servers WHERE currentServerAddressId IS NOT NULL)",
            )
        }
    }

    /**
     * CE (#633): rows with playback waiting to be sent from before `lastPlayedDate` existed get the
     * time of the upgrade, so their sync still moves the item up in Continue Watching. Close
     * enough: the playback happened before the upgrade, and usually shortly before.
     */
    class LastPlayedDateMigration : AutoMigrationSpec {
        override suspend fun onPostMigrate(connection: SQLiteConnection) {
            connection.execSQL(
                "UPDATE userdata SET lastPlayedDate = CAST(strftime('%s', 'now') AS INTEGER) * 1000 " +
                    "WHERE toBeSynced = 1 AND (playbackPositionTicks > 0 OR played = 1)",
            )
        }
    }

    /**
     * CE (#693): segments of items that are no longer downloaded go. Deleting a download left them
     * behind, and `getSegments` prefers stored rows over the server's, also online.
     */
    class SegmentsKeyMigration : AutoMigrationSpec {
        override suspend fun onPostMigrate(connection: SQLiteConnection) {
            connection.execSQL(
                "DELETE FROM segments WHERE itemId NOT IN (SELECT itemId FROM sources)",
            )
        }
    }
}

val MIGRATION_6_7 =
    object : Migration(startVersion = 6, endVersion = 7) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL("DROP TABLE segments")
            connection.execSQL(
                "CREATE TABLE segments (`itemId` TEXT NOT NULL, `type` TEXT NOT NULL, `startTicks` INTEGER NOT NULL, `endTicks` INTEGER NOT NULL, PRIMARY KEY(`itemId`, `type`), FOREIGN KEY(`itemId`) REFERENCES `episodes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
        }
    }
