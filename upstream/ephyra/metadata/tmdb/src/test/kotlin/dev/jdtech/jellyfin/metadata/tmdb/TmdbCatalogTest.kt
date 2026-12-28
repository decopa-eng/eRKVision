package dev.jdtech.jellyfin.metadata.tmdb

import dev.jdtech.jellyfin.domain.metadata.model.*
import dev.jdtech.jellyfin.domain.metadata.rule.uniqueMetadataSuggestion
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import kotlin.test.*

class TmdbCatalogTest {
    private val config = """{"images":{"secure_base_url":"https://image.tmdb.org/t/p/","poster_sizes":["w342","w500"],"backdrop_sizes":["w1280"],"still_sizes":["w300"]}}"""
    private val movie = """{"id":12,"title":"Örnek","original_title":"Example","release_date":"2020-01-01","poster_path":"/poster.jpg"}"""
    private class Fixture(@Volatile var token: String? = "synthetic-token") {
        val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
        val activeCall = AtomicReference<Call>()
        @Volatile var respond: (Request) -> Pair<Int, String> = { 200 to "{}" }
        var now = 0L
        val catalog = TmdbCatalog({ token }, OkHttpClient.Builder().addInterceptor { chain ->
            activeCall.set(chain.call())
            val req = chain.request()
            requests.add(req)
            val (code, body) = respond(req)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code)
                .message("synthetic").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(), { now })
    }

    @Test fun movieSearchAndImageConfiguration() = runBlocking {
        val f = Fixture()
        f.respond = { if (it.url.encodedPath == "/3/configuration") 200 to config
            else 200 to """{"results":[$movie]}""" }
        val item = f.catalog.search("Örnek & film", MetadataKind.MOVIE, 2020).single()
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", item.poster)
        val req = f.requests.first()
        assertEquals("https", req.url.scheme)
        assertEquals("api.themoviedb.org", req.url.host)
        assertEquals("/3/search/movie", req.url.encodedPath)
        assertEquals("Örnek & film", req.url.queryParameter("query"))
        assertEquals("2020", req.url.queryParameter("year"))
        assertEquals("tr-TR", req.url.queryParameter("language"))
        assertEquals("false", req.url.queryParameter("include_adult"))
        assertEquals("Bearer synthetic-token", req.header("Authorization"))
        assertFalse(req.url.toString().contains("synthetic-token"))
    }

    @Test fun tvSearchUsesFirstAirDateYear() = runBlocking {
        val f = Fixture()
        f.respond = { 200 to """{"results":[{"id":42,"name":"Dizi","first_air_date":"2018-02-03"}]}""" }
        val item = f.catalog.search("Dizi", MetadataKind.TV, 2018).single()
        assertEquals(MetadataId(MetadataKind.TV, 42), item.id)
        assertEquals(2018, item.year)
        assertEquals("2018", f.requests.single().url.queryParameter("first_air_date_year"))
    }

    @Test fun noTokenNoNetwork() = runBlocking {
        val f = Fixture(null)
        assertEquals(401, assertFailsWith<TmdbFailure> { f.catalog.search("Film", MetadataKind.MOVIE) }.code)
        assertTrue(f.requests.isEmpty())
    }

    @Test fun malformedTokenNoNetwork() = runBlocking {
        val f = Fixture("abc\r\nInjected: true")
        assertEquals(401, assertFailsWith<TmdbFailure> { f.catalog.search("Film", MetadataKind.MOVIE) }.code)
        assertTrue(f.requests.isEmpty())
    }

    @Test fun unsafeImageAndAdultResultsRejected() = runBlocking {
        val f = Fixture()
        f.respond = { 200 to """{"results":[{"id":1,"title":"A","poster_path":"https://evil.invalid/a.jpg"},{"id":2,"title":"B","poster_path":"/../a.jpg"},{"id":3,"title":"C","adult":true}]}""" }
        val items = f.catalog.search("Film", MetadataKind.MOVIE)
        assertEquals(listOf(1, 2), items.map { it.id.id })
        assertTrue(items.all { it.poster == null })
        assertEquals(1, f.requests.size)
    }

    @Test fun detailsAndRecommendations() = runBlocking {
        val f = Fixture()
        f.respond = {
            if (it.url.encodedPath == "/3/configuration") 200 to config else
                200 to movie.dropLast(1) + ""","overview":"Türkçe özet","backdrop_path":"/back.jpg","vote_average":8.5,"genres":[{"name":"Dram"}],"credits":{"cast":[{"name":"Oyuncu"}],"crew":[{"name":"Yönetmen","job":"Director"}]},"recommendations":{"results":[$movie]}}"""
        }
        val result = f.catalog.details(MetadataId(MetadataKind.MOVIE, 12))
        assertEquals("Türkçe özet", result.overview)
        assertEquals(8.5, result.rating)
        assertEquals(listOf("Oyuncu"), result.cast)
        assertEquals(listOf("Yönetmen"), result.directors)
        assertEquals(1, result.recommendations.size)
        assertEquals("https://image.tmdb.org/t/p/w1280/back.jpg", result.backdrop)
        assertEquals(2, f.requests.size)
    }

    @Test fun seasonEpisodeImages() = runBlocking {
        val f = Fixture()
        f.respond = { if (it.url.encodedPath == "/3/configuration") 200 to config else
            200 to """{"season_number":1,"episodes":[{"episode_number":2,"name":"Bölüm","overview":"Özet","still_path":"/still.jpg"}]}""" }
        val item = f.catalog.episodes(MetadataId(MetadataKind.TV, 42), 1).single()
        assertEquals(2, item.number)
        assertEquals("https://image.tmdb.org/t/p/w300/still.jpg", item.still)
        assertEquals("/3/tv/42/season/1", f.requests.first().url.encodedPath)
    }

    @Test fun failureIsNotCachedOrLeaked() = runBlocking {
        val f = Fixture()
        f.respond = { 429 to "sensitive-response" }
        val failure = assertFailsWith<TmdbFailure> { f.catalog.search("Film", MetadataKind.MOVIE) }
        assertEquals(429, failure.code)
        assertFalse(failure.message.orEmpty().contains("sensitive-response"))
        f.respond = { 200 to """{"results":[]}""" }
        assertTrue(f.catalog.search("Film", MetadataKind.MOVIE).isEmpty())
        assertEquals(2, f.requests.size)
    }

    @Test fun cacheExpiresAndClearsWhenTokenChanges() = runBlocking {
        val f = Fixture()
        f.respond = { 200 to """{"results":[]}""" }
        repeat(2) { f.catalog.search("Film", MetadataKind.MOVIE) }
        assertEquals(1, f.requests.size)
        f.now = java.util.concurrent.TimeUnit.MINUTES.toNanos(31)
        f.catalog.search("Film", MetadataKind.MOVIE)
        assertEquals(2, f.requests.size)
        f.token = "new-token"
        f.catalog.search("Film", MetadataKind.MOVIE)
        assertEquals(3, f.requests.size)
        f.catalog.clearCache()
        f.catalog.search("Film", MetadataKind.MOVIE)
        assertEquals(4, f.requests.size)
    }

    @Test fun oversizedAndWrongIdentityRejected() = runBlocking {
        val f = Fixture()
        f.respond = { 200 to "x".repeat(524289) }
        assertEquals(413, assertFailsWith<TmdbFailure> { f.catalog.search("Film", MetadataKind.MOVIE) }.code)
        f.respond = { 200 to movie }
        assertEquals(502, assertFailsWith<TmdbFailure> { f.catalog.details(MetadataId(MetadataKind.MOVIE, 99)) }.code)
    }

    @Test fun rejectedDetailIdentityDoesNotPoisonRetryOrFetchArtwork() = runBlocking {
        val f = Fixture()
        val id = MetadataId(MetadataKind.MOVIE, 99)
        for (invalid in listOf(movie, """{"id":99,"title":"Adult","adult":true,"poster_path":"/poster.jpg"}""",
            """{"id":99,"poster_path":"/poster.jpg"}""")) {
            f.respond = { 200 to invalid }
            assertEquals(502, assertFailsWith<TmdbFailure> { f.catalog.details(id) }.code)
        }
        assertEquals(3, f.requests.size)
        assertTrue(f.requests.all { it.url.encodedPath == "/3/movie/99" })
        f.respond = { 200 to """{"id":99,"title":"Correct"}""" }
        assertEquals(id, f.catalog.details(id).match.id)
        assertEquals(id, f.catalog.details(id).match.id)
        assertEquals(4, f.requests.size)
    }

    @Test fun rejectedSeasonIdentityDoesNotPoisonRetry() = runBlocking {
        val f = Fixture()
        val id = MetadataId(MetadataKind.TV, 42)
        for (invalid in listOf("""{"season_number":2,"episodes":[]}""", """{"episodes":[]}""")) {
            f.respond = { 200 to invalid }
            assertEquals(502, assertFailsWith<TmdbFailure> { f.catalog.episodes(id, 1) }.code)
        }
        f.respond = { 200 to """{"season_number":1,"episodes":[{"episode_number":3,"name":"Correct"}]}""" }
        repeat(2) { assertEquals(3, f.catalog.episodes(id, 1).single().number) }
        assertEquals(3, f.requests.size)
    }

    @Test fun malformedSearchCollectionIsNotAnEmptyCachedResult() = runBlocking {
        val f = Fixture()
        val kind = MetadataKind.MOVIE
        for (invalid in listOf("{}", """{"results":null}""", """{"results":{}}""",
            """{"results":"[]"}""", """{"results":42}""")) {
            f.respond = { 200 to invalid }
            assertEquals(502, assertFailsWith<TmdbFailure> { f.catalog.search("Film", kind) }.code)
        }
        f.respond = { 200 to """{"results":[{"id":99,"title":"Correct"}]}""" }
        repeat(2) { assertEquals(99, f.catalog.search("Film", kind).single().id.id) }
        assertEquals(6, f.requests.size)
        f.respond = { 200 to """{"results":[]}""" }
        repeat(2) { assertTrue(f.catalog.search("Empty", kind).isEmpty()) }
        assertEquals(7, f.requests.size)
    }

    @Test fun malformedEpisodeCollectionIsNotAnEmptyCachedSeason() = runBlocking {
        val f = Fixture()
        val id = MetadataId(MetadataKind.TV, 42)
        for (invalid in listOf("""{"season_number":1}""", """{"season_number":1,"episodes":null}""",
            """{"season_number":1,"episodes":{}}""", """{"season_number":1,"episodes":"[]"}""")) {
            f.respond = { 200 to invalid }
            assertEquals(502, assertFailsWith<TmdbFailure> { f.catalog.episodes(id, 1) }.code)
        }
        f.respond = { 200 to """{"season_number":1,"episodes":[{"episode_number":3,"name":"Correct"}]}""" }
        repeat(2) { assertEquals(3, f.catalog.episodes(id, 1).single().number) }
        assertEquals(5, f.requests.size)
        f.respond = { 200 to """{"season_number":2,"episodes":[]}""" }
        repeat(2) { assertTrue(f.catalog.episodes(id, 2).isEmpty()) }
        assertEquals(6, f.requests.size)
    }

    @Test fun clearedInFlightRequestCannotReturnOrCache() = runBlocking {
        val f = Fixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.respond = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            200 to """{"results":[]}"""
        }
        supervisorScope {
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                f.catalog.search("Film", MetadataKind.MOVIE)
            }
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                f.catalog.clearCache()
            } finally { release.countDown() }
            assertEquals(409, assertFailsWith<TmdbFailure> { request.await() }.code)
        }
        f.catalog.search("Film", MetadataKind.MOVIE)
        assertEquals(2, f.requests.size)
    }

    @Test fun tokenChangeDuringMultiRequestCannotMixCredentials() = runBlocking {
        val f = Fixture()
        f.respond = { req ->
            if (req.url.encodedPath == "/3/search/movie") {
                f.token = "replacement-token"
                200 to """{"results":[$movie]}"""
            } else 200 to config
        }
        assertEquals(409, assertFailsWith<TmdbFailure> {
            f.catalog.search("Film", MetadataKind.MOVIE)
        }.code)
        assertEquals(1, f.requests.size)
        assertEquals("Bearer synthetic-token", f.requests.single().header("Authorization"))
    }

    @Test fun cancellationCancelsActualTransportCall() = runBlocking {
        val f = Fixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.respond = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            200 to """{"results":[]}"""
        }
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            f.catalog.search("Film", MetadataKind.MOVIE)
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            request.cancelAndJoin()
            assertTrue(requireNotNull(f.activeCall.get()).isCanceled())
        } finally { release.countDown() }
        f.respond = { 200 to """{"results":[]}""" }
        f.catalog.search("Film", MetadataKind.MOVIE)
        assertEquals(2, f.requests.size)
    }

    @Test fun invalidArtworkConfigurationDoesNotPoisonRetryOrRepeatWithinOperation() = runBlocking {
        val f = Fixture()
        val invalid = listOf(
            "{}",
            """{"images":{"secure_base_url":"https://invalid.example/","poster_sizes":["w500"]}}""",
            """{"images":{"secure_base_url":"https://image.tmdb.org/t/p/","poster_sizes":["original"]}}""",
        )
        var configBody = invalid.first()
        f.respond = { if (it.url.encodedPath == "/3/configuration") 200 to configBody
            else 200 to """{"results":[$movie,$movie]}""" }
        for (body in invalid) {
            configBody = body
            assertTrue(f.catalog.search("Film", MetadataKind.MOVIE).all { it.poster == null })
        }
        assertEquals(3, f.requests.count { it.url.encodedPath == "/3/configuration" })
        configBody = config
        repeat(2) {
            val results = f.catalog.search("Film", MetadataKind.MOVIE)
            assertEquals(2, results.size)
            assertTrue(results.all { it.poster == "https://image.tmdb.org/t/p/w500/poster.jpg" })
        }
        assertEquals(4, f.requests.count { it.url.encodedPath == "/3/configuration" })
        assertEquals(1, f.requests.count { it.url.encodedPath == "/3/search/movie" })
    }

    @Test fun partialArtworkConfigurationIsUsableButNotRetainedAcrossOperations() = runBlocking {
        val f = Fixture()
        var configBody = """{"images":{"secure_base_url":"https://image.tmdb.org/t/p/","poster_sizes":["w342"]}}"""
        f.respond = { if (it.url.encodedPath == "/3/configuration") 200 to configBody
            else 200 to movie.dropLast(1) + ""","backdrop_path":"/back.jpg"}""" }
        val id = MetadataId(MetadataKind.MOVIE, 12)
        val partial = f.catalog.details(id)
        assertEquals("https://image.tmdb.org/t/p/w342/poster.jpg", partial.match.poster)
        assertNull(partial.backdrop)
        assertEquals(2, f.requests.size)
        configBody = config
        repeat(2) {
            val result = f.catalog.details(id)
            assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", result.match.poster)
            assertEquals("https://image.tmdb.org/t/p/w1280/back.jpg", result.backdrop)
        }
        assertEquals(3, f.requests.size)
    }

    @Test fun conservativeUniqueMatch() {
        val a = MetadataMatch(MetadataId(MetadataKind.MOVIE, 12), "Örnek", "Example", 2020, null)
        assertEquals(a, uniqueMetadataSuggestion(" example ", 2020, listOf(a)))
        assertNull(uniqueMetadataSuggestion("Example", null, listOf(a)))
        assertNull(uniqueMetadataSuggestion("Example", 2021, listOf(a)))
        assertNull(uniqueMetadataSuggestion("Example", 2020, listOf(a, a.copy(id = MetadataId(MetadataKind.MOVIE, 13)))))
    }
}
