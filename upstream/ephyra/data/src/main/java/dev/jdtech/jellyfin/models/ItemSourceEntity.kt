package dev.jdtech.jellyfin.models

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.downloads.rule.videoHeight
import java.io.File

@Entity(tableName = "sources", indices = [Index("itemId")])
data class ItemSourceEntity(
    @PrimaryKey val id: MediaSourceId,
    val itemId: ItemId,
    val name: String,
    val type: ItemSourceType,
    val path: String,
    val downloadId: Long? = null,
    /**
     * The download-quality bitrate cap (bits/sec) this source was requested with, or null for
     * original quality. Persisted so a resume after process death re-resolves the *same* URL kind —
     * resuming a partial transcode with an original-file URL (or vice versa) would append
     * mismatched bytes.
     */
    val downloadMaxBitrate: Int? = null,
    /** Epoch ms at which the download finished; null while in flight and for older rows. */
    val downloadedAt: Long? = null,
    /**
     * True when Smart Downloads queued this download itself, which is the only kind it may delete
     * later. Rows from before the column existed default to false (user-owned).
     */
    @ColumnInfo(defaultValue = "0") val smartQueued: Boolean = false,
    /**
     * CE (#1294): the height and the bitrate of the version taken, and whether the server converted
     * it. Null for a row from before schema 27. The next download of the series finds the version
     * most like this one with them, and the Downloads screen says what was taken.
     */
    @ColumnInfo(defaultValue = "NULL") val videoHeight: Int? = null,
    @ColumnInfo(defaultValue = "NULL") val bitrate: Int? = null,
    @ColumnInfo(defaultValue = "NULL") val transcoded: Boolean? = null,
    /**
     * CE (#1294): the version this download was meant to be like, when it took its version after an
     * earlier download of the series: that download's name, height and bitrate, or what that one
     * was itself meant to be like. All null for a download whose version was named or was the
     * rule's own pick, and for a row from before schema 27. The next download is compared with
     * these before [videoHeight] and [bitrate], so an episode that lacks the version chosen and
     * takes another does not change what the rest of the series follows.
     */
    @ColumnInfo(defaultValue = "NULL") val likeName: String? = null,
    @ColumnInfo(defaultValue = "NULL") val likeHeight: Int? = null,
    @ColumnInfo(defaultValue = "NULL") val likeBitrate: Int? = null,
)

fun ItemSource.toItemSourceEntity(itemId: ItemId, path: String): ItemSourceEntity {
    return ItemSourceEntity(
        id = id,
        itemId = itemId,
        name = name,
        type = ItemSourceType.LOCAL,
        path = path,
        videoHeight = videoHeight,
        bitrate = bitrate,
        transcoded = transcoded,
    )
}

suspend fun ItemSourceEntity.toItemSource(serverDatabaseDao: ServerDatabaseDao): ItemSource =
    toItemSource(serverDatabaseDao.getMediaStreamsBySourceId(id))

/** Maps with already-fetched [streams], so a list of sources costs no query per source. */
fun ItemSourceEntity.toItemSource(streams: List<MediaStreamEntity>): ItemSource {
    return ItemSource(
        id = id,
        name = name,
        type = type,
        path = path,
        size = storedSourceSize(path, type),
        mediaStreams = streams.map { it.toMediaStream() },
        downloadId = downloadId,
    )
}

/** A final filename is not proof that the file still exists or contains playable bytes. */
private fun storedSourceSize(path: String, type: ItemSourceType): Long = try {
    val file = File(path)
    if (type == ItemSourceType.LOCAL && (!file.isAbsolute || !file.isFile || !file.canRead())) {
        0L
    } else {
        file.length()
    }
} catch (_: SecurityException) {
    0L
}

/**
 * The downloaded (local) sources of every item in [itemIds], keyed by item id, in two queries
 * however long the list is (none when it is empty). Items without a download are absent.
 */
suspend fun ServerDatabaseDao.getLocalSourcesForItems(
    itemIds: Collection<ItemId>,
): Map<ItemId, List<ItemSource>> = localSourcesForItems(itemIds) { ids -> getSourcesForItems(ids) }

/**
 * CE (#718): [getLocalSourcesForItems], only the downloads stored for [serverId]: another server's
 * download of the same item id is not this server's item downloaded.
 */
suspend fun ServerDatabaseDao.getLocalSourcesForItems(
    itemIds: Collection<ItemId>,
    serverId: ServerId,
): Map<ItemId, List<ItemSource>> =
    localSourcesForItems(itemIds) { ids -> getSourcesForItemsOfServer(ids, serverId) }

private suspend fun ServerDatabaseDao.localSourcesForItems(
    itemIds: Collection<ItemId>,
    read: suspend (List<ItemId>) -> List<ItemSourceEntity>,
): Map<ItemId, List<ItemSource>> {
    if (itemIds.isEmpty()) return emptyMap()
    val dtos = itemIds.distinct().chunked(SQL_CHUNK).flatMap { read(it) }
    if (dtos.isEmpty()) return emptyMap()
    val streams =
        dtos
            .map { it.id }
            .chunked(SQL_CHUNK)
            .flatMap { getMediaStreamsForSources(it) }
            .groupBy { it.sourceId }
    return dtos
        .groupBy { it.itemId }
        .mapValues { (_, sources) -> sources.map { it.toItemSource(streams[it.id].orEmpty()) } }
}

// Stays under SQLite's historical limit of 999 bound variables per statement.
private const val SQL_CHUNK = 500
