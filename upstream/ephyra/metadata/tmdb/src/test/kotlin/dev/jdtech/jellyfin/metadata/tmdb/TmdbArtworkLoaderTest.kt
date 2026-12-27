package dev.jdtech.jellyfin.metadata.tmdb

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class TmdbArtworkLoaderTest {
    @TempDir lateinit var dir: Path
    private val now = Instant.parse("2026-12-25T00:00:00Z").toEpochMilli()
    private val url = "https://image.tmdb.org/t/p/w500/poster.jpg"
    private val image = byteArrayOf(-1, -40, -1, 1, 2, -1, -39)
    private val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
    private val active = AtomicReference<Call>()
    @Volatile private var respond: (Request) -> Response = { response(it) }
    private fun response(req: Request, code: Int = 200, bytes: ByteArray = image,
        type: String = "image/jpeg", policy: String = "public, max-age=172800",
        age: String? = null, vary: String? = null): Response =
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
            .header("Date", "Fri, 25 Dec 2026 00:00:00 GMT").header("Cache-Control", policy)
            .apply { if (age != null) header("Age", age); if (vary != null) header("Vary", vary) }
            .body(bytes.toResponseBody(type.toMediaType())).build()

    private fun cache() = TmdbArtworkCache(dir.resolve("art").toFile(), { now }, 64, 32, 3)
    private fun loader() = TmdbArtworkLoader(cache(), OkHttpClient.Builder().addInterceptor {
        active.set(it.call())
        requests.add(it.request())
        respond(it.request())
    }.build(), { now })

    @Test fun noOptInOrUnsafeUrlMeansNoNetwork() = runBlocking {
        val l = loader()
        assertEquals(403, assertFailsWith<TmdbFailure> { l.load(url) }.code)
        l.enable()
        assertFailsWith<IllegalArgumentException> { l.load("https://evil.invalid/a.jpg") }
        assertTrue(requests.isEmpty())
    }

    @Test fun publicFreshArtworkUsesNoCredentialsAndReopens() = runBlocking {
        val l = loader()
        l.enable()
        assertContentEquals(image, l.load(url))
        val req = requests.single()
        assertNull(req.header("Authorization"))
        assertNull(req.header("Cookie"))
        assertEquals("image.tmdb.org", req.url.host)
        val reopened = loader()
        reopened.enable()
        assertContentEquals(image, reopened.load(url))
        assertEquals(1, requests.size)
    }

    @Test fun unsafeCachePoliciesNeverPersist() = runBlocking {
        val l = loader()
        l.enable()
        for (policy in listOf("no-store", "private, max-age=172800",
            "public, no-cache, max-age=172800", "public, max-age=10",
            "public, must-revalidate, max-age=172800")) {
            respond = { response(it, policy = policy) }
            assertContentEquals(image, l.load(url))
            assertNull(cache().read(url))
        }
        respond = { response(it, age = "172799") }
        assertContentEquals(image, l.load(url))
        assertNull(cache().read(url))
        respond = { response(it, vary = "Accept") }
        assertContentEquals(image, l.load(url))
        assertNull(cache().read(url))
        assertEquals(7, requests.size)
    }

    @Test fun ambiguousFreshnessHeadersNeverPersistArtwork() = runBlocking {
        val l = loader()
        l.enable()
        val variants: List<(Response.Builder) -> Response.Builder> = listOf(
            { it.addHeader("Date", "Fri, 25 Dec 2026 00:00:00 GMT") },
            { it.removeHeader("Date").addHeader("Date", "Wed, 23 Dec 2026 00:00:00 GMT")
                .addHeader("Date", "Fri, 25 Dec 2026 00:00:00 GMT") },
            { it.addHeader("Age", "172799").addHeader("Age", "0") },
            { it.addHeader("Age", "0").addHeader("Age", "0") },
            { it.addHeader("Age", "+0") },
            { it.addHeader("Age", "0, 0") },
            { it.addHeader("Age", "") },
            { it.removeHeader("Date") },
        )
        for (variant in variants) {
            respond = { variant(response(it).newBuilder()).build() }
            assertContentEquals(image, l.load(url))
            assertNull(cache().read(url))
        }
        assertEquals(variants.size, requests.size)
        // A fresh unambiguous response remains cacheable.
        respond = { response(it, age = "0") }
        assertContentEquals(image, l.load(url))
        assertContentEquals(image, cache().read(url))
        assertContentEquals(image, l.load(url))
        assertEquals(variants.size + 1, requests.size)
    }

    @Test fun rejectRedirectWrongMimeOversizeAndBadSignature() = runBlocking {
        val l = loader()
        l.enable()
        respond = { response(it, code = 302).newBuilder().header("Location", "https://evil.invalid/a.jpg").build() }
        assertEquals(302, assertFailsWith<TmdbFailure> { l.load(url) }.code)
        respond = { response(it, type = "text/html") }
        assertEquals(502, assertFailsWith<TmdbFailure> { l.load(url) }.code)
        respond = { response(it, bytes = ByteArray(33)) }
        assertEquals(413, assertFailsWith<TmdbFailure> { l.load(url) }.code)
        respond = { response(it, bytes = byteArrayOf(1,2,3)) }
        assertEquals(502, assertFailsWith<TmdbFailure> { l.load(url) }.code)
        assertEquals(4, requests.size)
        assertNull(cache().read(url))
    }

    @Test fun cancellationCancelsTransportAndDoesNotPublish() = runBlocking {
        val l = loader()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        respond = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); response(it) }
        l.enable()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { l.load(url) }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            job.cancelAndJoin()
            assertTrue(requireNotNull(active.get()).isCanceled())
        } finally { release.countDown() }
        assertNull(cache().read(url))
    }

    @Test fun queuedOldGenerationCannotStartAfterReenable() = runBlocking {
        val l = loader()
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        l.enable()
        respond = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); response(it) }
        supervisorScope {
            val first = async(start = CoroutineStart.UNDISPATCHED) { l.load(url) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { l.load(url.replace("poster", "second")) }
            var third: Deferred<ByteArray>? = null
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                third = async(start = CoroutineStart.UNDISPATCHED) { l.load(url.replace("poster", "third")) }
                l.disable()
                l.enable()
            } finally { release.countDown() }
            for (request in listOf(first, second, requireNotNull(third))) {
                assertFailsWith<TmdbFailure> { request.await() }
            }
        }
        assertEquals(2, requests.size)
        assertNull(cache().read(url))
    }

    @Test fun disableInvalidatesInflightAndClearsExistingCache() = runBlocking {
        val l = loader()
        l.enable()
        l.load(url)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val other = url.replace("poster", "other")
        respond = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); response(it) }
        supervisorScope {
            val job = async(start = CoroutineStart.UNDISPATCHED) { l.load(other) }
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                l.disable()
                assertTrue(requireNotNull(active.get()).isCanceled())
                assertNull(cache().read(url))
                l.enable()
            } finally { release.countDown() }
            assertFailsWith<TmdbFailure> { job.await() }
        }
        assertNull(cache().read(other))
    }
}
