package dev.jdtech.jellyfin.metadata.tmdb

import dev.jdtech.jellyfin.domain.metadata.model.*
import dev.jdtech.jellyfin.domain.metadata.port.MetadataCatalog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** No credentials in URLs, redirects, logs, persisted metadata or exceptions. */
class TmdbFailure(val code: Int) : IOException("TMDB request failed (status $code)")

class TmdbCatalog(
    private val readToken: () -> String?,
    // Test-only injection of a transport interceptor; no endpoint override.
    client: OkHttpClient = OkHttpClient(),
    private val clock: () -> Long = System::nanoTime,
) : MetadataCatalog {
    private val http = client.newBuilder()
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
        .build()
    private data class Entry(val value: JsonObject, val storedAt: Long)
    private val cache = LinkedHashMap<HttpUrl, Entry>(16, 0.75f, true)
    private val lock = Any()
    private var cacheToken: String? = null
    private var generation = 0L
    private data class Session(val token: String, val generation: Long) {
        // One operation may resolve artwork for many rows. Even an unusable configuration
        // is fetched at most once in that operation, but must not poison later operations.
        var imageConfiguration: JsonObject? = null
    }
    private val ttl = TimeUnit.MINUTES.toNanos(30)
    private val maxBytes = 512L * 1024L

    fun clearCache() = synchronized(lock) { cache.clear(); cacheToken = null; generation++ }

    private fun token(): String? = readToken()?.trim()?.takeIf { it.isNotEmpty() && it.length <= 4096 &&
        it.all { c -> c.code in 33..126 } }

    private fun session(): Session = synchronized(lock) {
        val value = token()
        if (cacheToken != value) {
            cache.clear()
            cacheToken = value
            generation++
        }
        Session(value ?: throw TmdbFailure(401), generation)
    }

    // Called under lock. Clearing or changing credentials invalidates the
    // entire multi-request operation, not just its last cache insertion.
    private fun requireCurrent(session: Session) {
        if (generation != session.generation || cacheToken != session.token || token() != session.token) {
            throw TmdbFailure(409)
        }
    }

    private suspend fun <T> operation(block: suspend (Session) -> T): T = withContext(Dispatchers.IO) {
        val session = session()
        val result = block(session)
        currentCoroutineContext().ensureActive()
        synchronized(lock) { requireCurrent(session) }
        result
    }

    private fun url(vararg path: String): HttpUrl.Builder =
        HttpUrl.Builder().scheme("https").host("api.themoviedb.org").addPathSegment("3")
            .apply { path.forEach { addPathSegment(it) } }

    private suspend fun request(
        session: Session,
        url: HttpUrl,
        cacheIf: (JsonObject) -> Boolean = { true },
        validate: (JsonObject) -> Unit = {},
    ): JsonObject {
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            requireCurrent(session)
            cache[url]?.takeIf { clock() - it.storedAt in 0..ttl }?.let {
                validate(it.value)
                return it.value
            }
        }
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${session.token}")
            .header("Accept", "application/json").get().build()
        val value = suspendCancellableCoroutine<JsonObject> { continuation ->
            val call = http.newCall(req)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(TmdbFailure(503)))
                }

                override fun onResponse(call: Call, response: Response) {
                    val parsed = try {
                        response.use {
                            if (!it.isSuccessful) throw TmdbFailure(it.code)
                            val body = it.body ?: throw TmdbFailure(502)
                            if (body.contentLength() > maxBytes) throw TmdbFailure(413)
                            val source = body.source()
                            if (source.request(maxBytes + 1)) throw TmdbFailure(413)
                            Result.success(Json.parseToJsonElement(source.readUtf8()).jsonObject)
                        }
                    } catch (e: TmdbFailure) { Result.failure(e) }
                    catch (_: IOException) { Result.failure(TmdbFailure(503)) }
                    catch (_: IllegalArgumentException) { Result.failure(TmdbFailure(502)) }
                    catch (_: IllegalStateException) { Result.failure(TmdbFailure(502)) }
                    continuation.resumeWith(parsed)
                }
            })
        }
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            requireCurrent(session)
            // Reject endpoint-specific identity mismatches before retaining
            // the response; a later valid response must be able to recover.
            validate(value)
            if (cacheIf(value)) {
                cache[url] = Entry(value, clock())
                while (cache.size > 24) cache.remove(cache.keys.first())
            }
        }
        return value
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.takeIf { it.isNotBlank() && it.length <= 16000 && it.none { c -> c.isISOControl() && c !in "\n\r\t" } }
    private fun JsonObject.number(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
    private fun JsonObject.rows(key: String): List<JsonObject> =
        (get(key) as? JsonArray)?.take(100)?.mapNotNull { it as? JsonObject }.orEmpty()
    private fun kindPath(kind: MetadataKind) = if (kind == MetadataKind.MOVIE) "movie" else "tv"

    private fun imageWidths(config: JsonObject, key: String): List<String> =
        (config[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .orEmpty().filter { Regex("w[0-9]{2,4}").matches(it) }

    private fun validImageConfiguration(envelope: JsonObject): Boolean {
        val config = envelope.obj("images") ?: return false
        return config.string("secure_base_url") == "https://image.tmdb.org/t/p/" &&
            listOf("poster_sizes", "backdrop_sizes", "still_sizes").all { imageWidths(config, it).isNotEmpty() }
    }

    /** Only paths supplied by TMDB, and supported configuration size strings. No arbitrary URLs. */
    private suspend fun image(session: Session, path: String?, size: String, sizeKey: String): String? {
        if (path == null || !Regex("/[A-Za-z0-9_-]{1,150}\\.(jpg|jpeg|png|webp)").matches(path)) return null
        val envelope = session.imageConfiguration ?: request(session, url("configuration").build(),
            cacheIf = { validImageConfiguration(it) }).also { session.imageConfiguration = it }
        val config = envelope.obj("images") ?: return null
        if (config.string("secure_base_url") != "https://image.tmdb.org/t/p/") return null
        val sizes = imageWidths(config, sizeKey)
        val selected = if (size in sizes) size else sizes
            .minByOrNull { kotlin.math.abs(it.drop(1).toInt() - size.drop(1).toInt()) } ?: return null
        return "https://image.tmdb.org/t/p/$selected$path"
    }

    private suspend fun match(session: Session, row: JsonObject, kind: MetadataKind): MetadataMatch? {
        val id = row.number("id")?.takeIf { it > 0 } ?: return null
        val movie = kind == MetadataKind.MOVIE
        if ((row["adult"] as? JsonPrimitive)?.booleanOrNull == true) return null
        val title = row.string(if (movie) "title" else "name") ?: return null
        return MetadataMatch(
            MetadataId(kind, id), title, row.string(if (movie) "original_title" else "original_name"),
            row.string(if (movie) "release_date" else "first_air_date")?.take(4)?.toIntOrNull(),
            image(session, row.string("poster_path"), "w500", "poster_sizes"),
        )
    }

    override suspend fun search(title: String, kind: MetadataKind, year: Int?): List<MetadataMatch> = operation { session ->
        val query = title.trim()
        require(query.isNotEmpty() && query.length <= 180 && query.none { it.isISOControl() })
        require(year == null || year in 1870..2100)
        val movie = kind == MetadataKind.MOVIE
        val endpoint = url("search", kindPath(kind)).addQueryParameter("query", query)
            .addQueryParameter("language", "tr-TR").addQueryParameter("include_adult", "false")
            .addQueryParameter("page", "1")
        if (year != null) endpoint.addQueryParameter(if (movie) "year" else "first_air_date_year", year.toString())
        val row = request(session, endpoint.build()) {
            // A missing or malformed collection is not a genuine empty result.
            if (it["results"] !is JsonArray) throw TmdbFailure(502)
        }
        row.rows("results").take(20).mapNotNull { match(session, it, kind) }
    }

    override suspend fun details(id: MetadataId): MetadataDetails = operation { session ->
        val endpoint = url(kindPath(id.kind), id.id.toString())
            .addQueryParameter("language", "tr-TR").addQueryParameter("append_to_response", "credits,recommendations")
        val row = request(session, endpoint.build()) {
            val titleKey = if (id.kind == MetadataKind.MOVIE) "title" else "name"
            if (it.number("id") != id.id || it.string(titleKey) == null ||
                (it["adult"] as? JsonPrimitive)?.booleanOrNull == true) throw TmdbFailure(502)
        }
        val item = match(session, row, id.kind)?.takeIf { it.id == id } ?: throw TmdbFailure(502)
        val credits = row.obj("credits")
        MetadataDetails(
            item, row.string("overview"), image(session, row.string("backdrop_path"), "w1280", "backdrop_sizes"),
            (row["vote_average"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it in 0.0..10.0 },
            row.rows("genres").mapNotNull { it.string("name") }.take(20),
            credits?.rows("cast")?.mapNotNull { it.string("name") }?.take(20).orEmpty(),
            credits?.rows("crew")?.filter { it.string("job") == "Director" }?.mapNotNull { it.string("name") }?.distinct()?.take(10).orEmpty(),
            row.obj("recommendations")?.rows("results")?.take(12)?.mapNotNull { match(session, it, id.kind) }.orEmpty(),
            if (id.kind == MetadataKind.TV) row.rows("seasons").mapNotNull { season ->
                val number = season.number("season_number")?.takeIf { it >= 0 } ?: return@mapNotNull null
                MetadataSeason(number, season.string("name") ?: return@mapNotNull null,
                    image(session, season.string("poster_path"), "w500", "poster_sizes"))
            } else emptyList(),
        )
    }

    override suspend fun episodes(series: MetadataId, season: Int): List<MetadataEpisode> = operation { session ->
        require(series.kind == MetadataKind.TV && season in 0..1000)
        val row = request(session, url("tv", series.id.toString(), "season", season.toString())
            .addQueryParameter("language", "tr-TR").build()) {
            if (it.number("season_number") != season || it["episodes"] !is JsonArray) throw TmdbFailure(502)
        }
        row.rows("episodes").mapNotNull {
            MetadataEpisode(it.number("episode_number")?.takeIf { n -> n > 0 } ?: return@mapNotNull null,
                it.string("name") ?: return@mapNotNull null, it.string("overview"),
                image(session, it.string("still_path"), "w300", "still_sizes"))
        }
    }
}
