package dev.jdtech.jellyfin.film.presentation.home

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.domain.catalog.model.CollectionType
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.Movie
import dev.jdtech.jellyfin.domain.catalog.model.Show
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.film.R as FilmR
import dev.jdtech.jellyfin.models.HomeItem
import dev.jdtech.jellyfin.models.HomeSection
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.models.View
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * The last Home rows per server and user, in a JSON file (#251), so a cold start shows them at once
 * and the network only refreshes them. Only what the cards draw is kept: movies, shows and episodes
 * with their ids, names, image links, progress and numbers. Sources, people and the like come with
 * the refresh.
 */
@Singleton
open class HomeCache internal constructor(
    private val dir: File,
    private val maxFileBytes: Int = MAX_FILE_BYTES,
) {
    init {
        require(maxFileBytes in 1..MAX_FILE_BYTES)
    }

    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "home-cache"))

    // This singleton owns all cache file operations. Never block the main dispatcher
    // or let concurrent refreshes and clear operations share a partially written file.
    private val diskLock = Mutex()

    private suspend fun <T> onDisk(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { diskLock.withLock { block() } }

    private fun file(serverId: ServerId, userId: UserId) =
        File(dir, "${serverId.asString()}_${userId.asString()}.json")

    /** What Home needs to show the rows: the sections, the library rows and their order. */
    class Rows(
        val suggestions: HomeItem.Suggestions?,
        val resume: HomeItem.Section?,
        val nextUp: HomeItem.Section?,
        val views: List<HomeItem.ViewItem>,
        val rowOrder: List<String>,
    )

    open suspend fun read(serverId: ServerId, userId: UserId): Rows? =
        onDisk {
            try {
                val file = file(serverId, userId)
                if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return@onDisk null
                val length = file.length()
                if (length !in 1L..maxFileBytes.toLong()) return@onDisk null
                val bytes = ByteArray(length.toInt())
                Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                    var offset = 0
                    while (offset < bytes.size) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(bytes, offset, bytes.size - offset)
                        if (count <= 0 || count > bytes.size - offset) return@onDisk null
                        offset += count
                    }
                    if (input.read() != -1) return@onDisk null
                }
                val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
                if (json.optInt("version") != VERSION) return@onDisk null
                Rows(
                    suggestions =
                        json.optJSONObject("suggestions")?.let { obj ->
                            HomeItem.Suggestions(obj.getString("id").toItemId(), items(obj))
                        },
                    resume =
                        json.optJSONObject("resume")?.let {
                            section(it, FilmR.string.ce_continue_watching)
                        },
                    nextUp =
                        json.optJSONObject("nextUp")?.let { section(it, FilmR.string.next_up) },
                    views =
                        json.getJSONArray("views").objects().map { obj ->
                            HomeItem.ViewItem(
                                View(
                                    id = obj.getString("id").toItemId(),
                                    name = obj.getString("name"),
                                    items = items(obj),
                                    type = CollectionType.valueOf(obj.getString("type")),
                                ),
                            )
                        },
                    rowOrder = json.getJSONArray("rowOrder").strings(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A file that doesn't parse is a cache miss, not an error.
                Timber.w(e, "Home cache unreadable")
                null
            }
        }

    open suspend fun write(serverId: ServerId, userId: UserId, state: HomeState) =
        onDisk {
            try {
                val json =
                    JSONObject()
                        .put("version", VERSION)
                        .put("rowOrder", JSONArray(state.rowOrder))
                        .put(
                            "views",
                            JSONArray(
                                state.views.map { item ->
                                    JSONObject()
                                        .put("id", item.view.id.asString())
                                        .put("name", item.view.name)
                                        .put("type", item.view.type.name)
                                        .put("items", items(item.view.items))
                                },
                            ),
                        )
                state.suggestionsSection?.let {
                    json.put(
                        "suggestions",
                        JSONObject().put("id", it.id.asString()).put("items", items(it.items)),
                    )
                }
                state.resumeSection?.let { json.put("resume", sectionJson(it)) }
                state.nextUpSection?.let { json.put("nextUp", sectionJson(it)) }
                // This is a disposable startup snapshot, not the live catalogue.
                // Keep a previous valid snapshot if a refresh exceeds the cap.
                val encoded = json.toString()
                if (encoded.length > maxFileBytes) return@onDisk
                val bytes = encoded.encodeToByteArray()
                if (bytes.size > maxFileBytes) return@onDisk
                currentCoroutineContext().ensureActive()
                dir.mkdirs()
                val target = file(serverId, userId)
                val temp = File.createTempFile("home-", ".tmp", dir)
                try {
                    temp.writeBytes(bytes)
                    currentCoroutineContext().ensureActive()
                    if (!temp.renameTo(target)) {
                        Timber.w("Home cache replacement failed")
                    }
                } finally {
                    temp.delete()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Home cache not written")
            }
        }

    /**
     * Drops every server's and user's rows: the Clear cache row in settings, or the setting off.
     */
    open suspend fun clear() =
        onDisk {
            dir.listFiles()?.forEach { file -> file.delete() }
            Unit
        }

    private fun sectionJson(section: HomeItem.Section) =
        JSONObject()
            .put("id", section.homeSection.id.asString())
            .put("items", items(section.homeSection.items))

    private fun section(obj: JSONObject, nameRes: Int): HomeItem.Section =
        HomeItem.Section(
            HomeSection(
                id = obj.getString("id").toItemId(),
                name = UiText.StringResource(nameRes),
                items = items(obj),
            ),
        )

    private fun items(list: List<Item>): JSONArray =
        JSONArray(list.mapNotNull { runCatching { item(it) }.getOrNull() })

    private fun item(item: Item): JSONObject? {
        val obj =
            JSONObject()
                .put("id", item.id.asString())
                .put("name", item.name)
                .put("overview", item.overview.take(OVERVIEW_MAX))
                .put("played", item.played)
                .put("favorite", item.favorite)
                .put("canPlay", item.canPlay)
                .put("canDownload", item.canDownload)
                .put("runtime", item.runtimeTicks)
                .put("position", item.playbackPositionTicks)
                .put("unplayed", item.unplayedItemCount ?: JSONObject.NULL)
                .put("images", images(item.images))
        when (item) {
            // CE (#1076): "movieKind" is the Movie.kind; a cache written before it has none.
            is Movie ->
                obj.put("kind", "movie")
                    .put("year", item.productionYear ?: JSONObject.NULL)
                    .put("movieKind", item.kind.serialName)
            is Show -> obj.put("kind", "show").put("year", item.productionYear ?: JSONObject.NULL)
            is Episode ->
                obj.put("kind", "episode")
                    .put("index", item.indexNumber)
                    .put("indexEnd", item.indexNumberEnd ?: JSONObject.NULL)
                    .put("parentIndex", item.parentIndexNumber)
                    .put("seriesId", item.seriesId.asString())
                    .put("seriesName", item.seriesName)
                    .put("seasonId", item.seasonId.asString())
                    .put("seasonName", item.seasonName ?: JSONObject.NULL)
            else -> return null
        }
        return obj
    }

    private fun items(parent: JSONObject): List<Item> =
        parent.getJSONArray("items").objects().mapNotNull { runCatching { item(it) }.getOrNull() }

    private fun item(obj: JSONObject): Item? {
        val id = obj.getString("id").toItemId()
        val images = images(obj.getJSONObject("images"))
        val unplayed = obj.optIntOrNull("unplayed")
        val year = obj.optIntOrNull("year")
        return when (obj.getString("kind")) {
            "movie" ->
                Movie(
                    id = id,
                    name = obj.getString("name"),
                    originalTitle = null,
                    overview = obj.getString("overview"),
                    sources = emptyList(),
                    played = obj.getBoolean("played"),
                    favorite = obj.getBoolean("favorite"),
                    canPlay = obj.getBoolean("canPlay"),
                    canDownload = obj.getBoolean("canDownload"),
                    runtimeTicks = obj.getLong("runtime"),
                    playbackPositionTicks = obj.getLong("position"),
                    premiereDate = null,
                    people = emptyList(),
                    genres = emptyList(),
                    communityRating = null,
                    officialRating = null,
                    status = "",
                    productionYear = year,
                    endDate = null,
                    trailer = null,
                    unplayedItemCount = unplayed,
                    images = images,
                    chapters = emptyList(),
                    trickplayInfo = null,
                    kind =
                        Movie.MOVIE_KINDS.firstOrNull {
                            it.serialName == obj.optString("movieKind")
                        } ?: ItemKind.MOVIE,
                )
            "show" ->
                Show(
                    id = id,
                    name = obj.getString("name"),
                    originalTitle = null,
                    overview = obj.getString("overview"),
                    sources = emptyList(),
                    seasons = emptyList(),
                    played = obj.getBoolean("played"),
                    favorite = obj.getBoolean("favorite"),
                    canPlay = obj.getBoolean("canPlay"),
                    canDownload = obj.getBoolean("canDownload"),
                    playbackPositionTicks = obj.getLong("position"),
                    unplayedItemCount = unplayed,
                    genres = emptyList(),
                    people = emptyList(),
                    runtimeTicks = obj.getLong("runtime"),
                    communityRating = null,
                    officialRating = null,
                    status = "",
                    productionYear = year,
                    endDate = null,
                    trailer = null,
                    images = images,
                )
            "episode" ->
                Episode(
                    id = id,
                    name = obj.getString("name"),
                    originalTitle = null,
                    overview = obj.getString("overview"),
                    indexNumber = obj.getInt("index"),
                    indexNumberEnd = obj.optIntOrNull("indexEnd"),
                    parentIndexNumber = obj.getInt("parentIndex"),
                    sources = emptyList(),
                    played = obj.getBoolean("played"),
                    favorite = obj.getBoolean("favorite"),
                    canPlay = obj.getBoolean("canPlay"),
                    canDownload = obj.getBoolean("canDownload"),
                    runtimeTicks = obj.getLong("runtime"),
                    playbackPositionTicks = obj.getLong("position"),
                    premiereDate = null,
                    seriesId = obj.getString("seriesId").toItemId(),
                    seriesName = obj.getString("seriesName"),
                    seasonId = obj.getString("seasonId").toItemId(),
                    seasonName =
                        if (obj.isNull("seasonName")) null else obj.getString("seasonName"),
                    communityRating = null,
                    people = emptyList(),
                    unplayedItemCount = unplayed,
                    images = images,
                    chapters = emptyList(),
                    trickplayInfo = null,
                )
            else -> null
        }
    }

    private fun images(images: ItemImages) =
        JSONObject()
            .put("primary", images.primary ?: JSONObject.NULL)
            .put("backdrop", images.backdrop ?: JSONObject.NULL)
            .put("logo", images.logo ?: JSONObject.NULL)
            .put("showPrimary", images.showPrimary ?: JSONObject.NULL)
            .put("showBackdrop", images.showBackdrop ?: JSONObject.NULL)
            .put("showLogo", images.showLogo ?: JSONObject.NULL)
            .put("thumb", images.thumb ?: JSONObject.NULL)
            .put("showThumb", images.showThumb ?: JSONObject.NULL)

    private fun images(obj: JSONObject): ItemImages {
        fun uri(key: String): String? = if (obj.isNull(key)) null else obj.getString(key)
        return ItemImages(
            primary = uri("primary"),
            backdrop = uri("backdrop"),
            logo = uri("logo"),
            showPrimary = uri("showPrimary"),
            showBackdrop = uri("showBackdrop"),
            showLogo = uri("showLogo"),
            // Absent in a cache written before #608: isNull is true for a missing key.
            thumb = uri("thumb"),
            showThumb = uri("showThumb"),
        )
    }

    private fun JSONObject.optIntOrNull(key: String): Int? = if (isNull(key)) null else getInt(key)

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

    private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

    private companion object {
        const val VERSION = 2
        const val OVERVIEW_MAX = 400
        const val MAX_FILE_BYTES = 4 * 1024 * 1024
    }
}
