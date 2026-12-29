package dev.jdtech.jellyfin.ratings.mdblist

import dev.jdtech.jellyfin.application.ratings.port.CachedRatings
import dev.jdtech.jellyfin.domain.ratings.model.ExternalIdType
import dev.jdtech.jellyfin.domain.ratings.model.ExternalRating
import dev.jdtech.jellyfin.domain.ratings.model.RatedKind
import dev.jdtech.jellyfin.domain.ratings.model.RatingSource
import dev.jdtech.jellyfin.domain.ratings.model.RatingsLookup
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** CE (#331): the ratings cache on disk. */
class FileRatingsCacheTest {
    @TempDir lateinit var cacheDir: File

    private val lookup = RatingsLookup(ExternalIdType.TMDB, RatedKind.MOVIE, "1")

    @Test
    fun `reads back what it stored, and drops a broken file`() = runBlocking {
        val cache = FileRatingsCache(cacheDir)
        val stored =
            listOf(
                ExternalRating(RatingSource.IMDB, 7.5f),
                ExternalRating(RatingSource.LETTERBOXD, 3.9f),
            )
        cache.write(lookup, stored, fetchedAt = 42)
        assertEquals(CachedRatings(42, stored), cache.read(lookup))
        cache.write(lookup, emptyList(), fetchedAt = 43)
        assertEquals(CachedRatings(43, emptyList()), cache.read(lookup))

        val file = File(cacheDir, "tmdb-movie-1.json")
        file.writeText("{broken")
        assertNull(cache.read(lookup))
        assertFalse(file.exists(), "a broken file is deleted")
        assertNull(cache.read(RatingsLookup(ExternalIdType.TMDB, RatedKind.MOVIE, "2")))
    }

    @Test
    fun `concurrent corrupt entry recovery preserves valid writes and independent keys`() = runBlocking {
        val cache = FileRatingsCache(cacheDir)
        val other = RatingsLookup(ExternalIdType.TMDB, RatedKind.MOVIE, "2")
        val independent = listOf(ExternalRating(RatingSource.IMDB, 8.5f))
        cache.write(other, independent, fetchedAt = 42)
        val values = (1L..16L).map { CachedRatings(it, listOf(ExternalRating(RatingSource.IMDB, it.toFloat() / 2))) }
        repeat(16) {
            File(cacheDir, "tmdb-movie-1.json").writeText("{broken")
            val reads = (1..8).map {
                async {
                    val entry = cache.read(lookup)
                    assertTrue(entry == null || entry in values)
                    assertEquals(CachedRatings(42, independent), cache.read(other))
                }
            }
            val writes = values.map { entry ->
                async { cache.write(lookup, entry.ratings, entry.fetchedAt) }
            }
            (reads + writes).awaitAll()
            assertTrue(assertNotNull(cache.read(lookup)) in values)
            assertEquals(CachedRatings(42, independent), cache.read(other))
            assertEquals(setOf("tmdb-movie-1.json", "tmdb-movie-2.json"), cacheDir.list()!!.toSet())
        }
    }

    @Test
    fun `oversized cache entry is discarded while other titles and subsequent writes survive`() = runBlocking {
        val cache = FileRatingsCache(cacheDir)
        val other = RatingsLookup(ExternalIdType.TMDB, RatedKind.MOVIE, "2")
        val score = listOf(ExternalRating(RatingSource.IMDB, 7.5f))
        cache.write(lookup, score, 42)
        cache.write(other, score, 43)
        val file = File(cacheDir, "tmdb-movie-1.json")
        file.writeText(file.readText().padEnd(16 * 1024, ' '))
        assertEquals(CachedRatings(42, score), cache.read(lookup))
        file.appendText(" ")
        assertNull(cache.read(lookup))
        assertFalse(file.exists())
        assertEquals(CachedRatings(43, score), cache.read(other))
        cache.write(lookup, score, 44)
        assertEquals(CachedRatings(44, score), cache.read(lookup))
    }

    @Test
    fun `oversized refresh retains last valid entry and linked reads never follow the target`() = runBlocking {
        val cache = FileRatingsCache(cacheDir)
        val score = listOf(ExternalRating(RatingSource.IMDB, 7.5f))
        cache.write(lookup, score, 42)
        val file = File(cacheDir, "tmdb-movie-1.json")
        val before = file.readBytes()
        cache.write(lookup, List(1024) { score.single() }, 43)
        assertTrue(before.contentEquals(file.readBytes()))
        assertEquals(CachedRatings(42, score), cache.read(lookup))
        val outside = File(cacheDir, "unrelated").apply { writeBytes(before) }
        assertTrue(file.delete())
        Files.createSymbolicLink(file.toPath(), outside.toPath())
        assertNull(cache.read(lookup))
        assertTrue(before.contentEquals(outside.readBytes()))
    }

    @Test
    fun `a site it no longer knows is left out`() = runBlocking {
        File(cacheDir, "tmdb-movie-1.json")
            .writeText(
                """{"fetchedAt": 5, "ratings": [{"source": "TRAKT", "value": 80},""" +
                    """ {"source": "IMDB", "value": 8.1}]}""",
            )
        assertEquals(
            CachedRatings(5, listOf(ExternalRating(RatingSource.IMDB, 8.1f))),
            FileRatingsCache(cacheDir).read(lookup),
        )
    }
}
