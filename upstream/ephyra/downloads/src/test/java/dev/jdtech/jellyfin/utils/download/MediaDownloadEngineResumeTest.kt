package dev.jdtech.jellyfin.utils.download

import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.downloads.port.EngineStatus
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * CE (#850): a resumed download sends the validator of the file its partial was written from as
 * `If-Range`. When the file on the server changed, the download starts over instead of appending
 * the new file's bytes to the old ones; an unchanged file still resumes with 206.
 */
class MediaDownloadEngineResumeTest {
    private val dir: File = Files.createTempDirectory("engine-resume").toFile()
    private val dest = File(dir, "item.mkv.download")

    /** Kept across the two engines of a test, as the preferences are across a restart. */
    private val store = InMemoryResumeValidatorStore()
    private val server = StandInServer()

    @AfterEach
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun `an unchanged file resumes with 206 and the bytes are right`() {
        interruptedDownload()

        finish()

        assertEquals("bytes=$CUT-", server.requests.last().range)
        assertEquals(LAST_MODIFIED, server.requests.last().ifRange)
        assertEquals(206, server.codes.last())
        assertContentEquals(OLD, dest.readBytes())
    }

    @Test
    fun `a changed file starts over and the result is the new file`() {
        interruptedDownload()
        server.replace(NEW, lastModified = "Tue, 17 Nov 2026 08:00:00 GMT")

        finish()

        assertEquals(200, server.codes.last())
        assertContentEquals(NEW, dest.readBytes())
    }

    @Test
    fun `a changed file behind a proxy that ignores If-Range starts over by its validator`() {
        interruptedDownload()
        server.honoursIfRange = false
        server.replace(NEW, lastModified = "Tue, 17 Nov 2026 08:00:00 GMT")

        finish()

        // The 206 from the new file is thrown away; the next request has no Range.
        assertEquals(listOf(206, 200), server.codes.takeLast(2))
        assertNull(server.requests.last().range)
        assertContentEquals(NEW, dest.readBytes())
    }

    @Test
    fun `a changed file with no validator at all starts over by its length`() {
        server.lastModified = null
        interruptedDownload()
        server.honoursIfRange = false
        server.replace(NEW_LONGER, lastModified = null)

        finish()

        assertContentEquals(NEW_LONGER, dest.readBytes())
    }

    @Test
    fun `a partial with no validator known resumes as before`() {
        // A partial from a build before #850: nothing is stored for it. It resumes with a plain
        // Range, and from then on its validator is known.
        dest.writeBytes(OLD.copyOf(CUT))

        finish()

        assertEquals("bytes=$CUT-", server.requests.last().range)
        assertNull(server.requests.last().ifRange)
        assertEquals(206, server.codes.last())
        assertContentEquals(OLD, dest.readBytes())
        assertEquals(ResumeValidator(LAST_MODIFIED, OLD.size.toLong()), store.get(dest))
    }

    @Test
    fun `a 416 on a complete file still finishes the download`() {
        // A finished download whose finalize failed (#848): Retry resumes it at its full length.
        engine().run()
        val done = dest.readBytes()

        finish()

        assertEquals("bytes=${OLD.size}-", server.requests.last().range)
        assertEquals(LAST_MODIFIED, server.requests.last().ifRange)
        assertEquals(416, server.codes.last())
        assertContentEquals(done, dest.readBytes())
    }

    @Test
    fun `a 416 for a file that changed under a proxy starts over`() {
        engine().run()
        server.honoursIfRange = false
        server.replace(NEW_SHORTER, lastModified = null)

        finish()

        assertEquals(listOf(416, 200), server.codes.takeLast(2))
        assertContentEquals(NEW_SHORTER, dest.readBytes())
    }

    @Test
    fun `a validator that appears on a later answer is kept and used`() {
        // The first answer names no validator, only the length.
        server.lastModified = null
        interruptedDownload()
        // The resume is answered with one, and is interrupted again.
        server.lastModified = LAST_MODIFIED
        server.cutAfter = CUT
        assertEquals(EngineStatus.FAILED, engine().run())
        server.cutAfter = null
        assertEquals(ResumeValidator(LAST_MODIFIED, OLD.size.toLong()), store.get(dest))
        // The file changes, at the same length: only the validator shows it.
        server.replace(NEW, lastModified = "Tue, 17 Nov 2026 08:00:00 GMT")

        finish()

        assertEquals(LAST_MODIFIED, server.requests.last { it.range != null }.ifRange)
        assertContentEquals(NEW, dest.readBytes())
    }

    @Test
    fun `a validator that cannot be stored stops the download before it writes`() {
        // The disk is full: the validator of the 200 that starts the file cannot be written.
        val failing =
            object : ResumeValidatorStore {
                override fun get(file: File): ResumeValidator? = null

                override fun put(file: File, validator: ResumeValidator?) = false
            }
        val engine = MediaDownloadEngine(server.client(), Online, failing)

        assertEquals(EngineStatus.FAILED, engine.run())
        assertEquals(0L, if (dest.exists()) dest.length() else 0L)
    }

    @Test
    fun `a removed download forgets its validator`() {
        interruptedDownload()
        val engine = engine()
        engine.run()

        engine.cancel(ID)

        assertNull(store.get(dest))
    }

    @Test
    fun emptyFullResponsePreservesExistingPartialAndValidator() {
        val partial = OLD.copyOf(CUT)
        dest.writeBytes(partial)
        val validator = ResumeValidator(LAST_MODIFIED, OLD.size.toLong())
        store.put(dest, validator)
        server.replace(byteArrayOf(), "Tue, 17 Nov 2026 08:00:00 GMT")
        for (length in listOf(0L, -1L, OLD.size.toLong())) {
            server.advertisedLength = length
            server.codes.clear()
            assertEquals(EngineStatus.FAILED, engine().run())
            assertEquals(listOf(200), server.codes.toList())
            assertContentEquals(partial, dest.readBytes())
            assertEquals(validator, store.get(dest))
        }
        server.replace(NEW, "Tue, 17 Nov 2026 08:00:00 GMT")
        server.advertisedLength = -1L
        // A nonempty unknown-length body is still valid; the lookahead preserves its first byte.
        finish()
        assertContentEquals(NEW, dest.readBytes())
    }

    @Test
    fun emptyUnsatisfiedRangePreservesExistingPartialAndValidator() {
        val partial = OLD.copyOf(CUT)
        dest.writeBytes(partial)
        val validator = ResumeValidator(LAST_MODIFIED, OLD.size.toLong())
        store.put(dest, validator)
        server.replace(byteArrayOf(), LAST_MODIFIED)
        assertEquals(EngineStatus.FAILED, engine().run())
        assertEquals(listOf(416), server.codes.toList())
        assertContentEquals(partial, dest.readBytes())
        assertEquals(validator, store.get(dest))
    }

    @Test
    fun emptyFreshResponseFailsWithKnownOrUnknownLength() {
        server.replace(byteArrayOf(), LAST_MODIFIED)
        for (length in listOf(0L, -1L)) {
            server.advertisedLength = length
            assertEquals(EngineStatus.FAILED, engine().run())
            assertEquals(0L, dest.length())
        }
        server.replace(OLD, LAST_MODIFIED)
        server.advertisedLength = null
        finish()
        assertContentEquals(OLD, dest.readBytes())
    }

    @Test
    fun cleanEarlyEofWithKnownLengthKeepsPartialAndFails() {
        server.cleanEofAfter = CUT
        assertEquals(EngineStatus.FAILED, engine().run())
        assertContentEquals(OLD.copyOf(CUT), dest.readBytes())
        server.cleanEofAfter = null
        finish()
        assertContentEquals(OLD, dest.readBytes())
    }

    @Test
    fun shortResumedRangeNeverReportsComplete() {
        dest.writeBytes(OLD.copyOf(CUT))
        store.put(dest, ResumeValidator(LAST_MODIFIED, OLD.size.toLong()))
        server.cleanEofAfter = CUT
        server.advertisedLength = CUT.toLong()
        assertEquals(EngineStatus.FAILED, engine().run())
        assertEquals(206, server.codes.last())
        assertContentEquals(OLD.copyOf(CUT * 2), dest.readBytes())
        server.cleanEofAfter = null
        server.advertisedLength = null
        finish()
        assertContentEquals(OLD, dest.readBytes())
    }

    @Test
    fun oversizedResponseRollsBackToResumeStart() {
        dest.writeBytes(OLD.copyOf(CUT))
        store.put(dest, ResumeValidator(LAST_MODIFIED, OLD.size.toLong()))
        server.advertisedLength = 100L
        assertEquals(EngineStatus.FAILED, engine().run())
        assertContentEquals(OLD.copyOf(CUT), dest.readBytes())
        server.advertisedLength = null
        finish()
        assertContentEquals(OLD, dest.readBytes())
    }

    @Test
    fun unknownLengthFullResponseStillCompletesAtEof() {
        server.advertisedLength = -1L
        finish()
        assertContentEquals(OLD, dest.readBytes())
    }

    @Test
    fun malformedOrUnknownPartialRangePreservesExistingBytes() {
        val prefix = OLD.copyOf(CUT)
        dest.writeBytes(prefix)
        store.put(dest, ResumeValidator(LAST_MODIFIED, OLD.size.toLong()))
        for (header in listOf("", "bytes $CUT-9999/*", "bytes $CUT-10000/10000", "items $CUT-9999/10000")) {
            server.rangeOverride = header
            assertEquals(EngineStatus.FAILED, engine().run(), header)
            assertContentEquals(prefix, dest.readBytes())
        }
        server.rangeOverride = null
        finish()
        assertContentEquals(OLD, dest.readBytes())
    }

    @Test
    fun unsatisfiedRangeWithoutLengthCannotCompletePartial() {
        engine().run()
        val bytes = dest.readBytes()
        for (header in listOf("", "bytes */*", "bytes 0-9999/10000")) {
            server.rangeOverride = header
            assertEquals(EngineStatus.FAILED, engine().run(), header)
            assertContentEquals(bytes, dest.readBytes())
        }
        server.rangeOverride = null
        finish()
    }

    @Test
    fun responseExceedingDeclaredRangeRollsBackBeforePublication() {
        dest.writeBytes(OLD.copyOf(CUT))
        store.put(dest, ResumeValidator(LAST_MODIFIED, OLD.size.toLong()))
        server.rangeOverride = "bytes $CUT-${CUT + 99}/${OLD.size}"
        assertEquals(EngineStatus.FAILED, engine().run())
        assertContentEquals(OLD.copyOf(CUT), dest.readBytes())
        server.rangeOverride = null
        finish()
        assertContentEquals(OLD, dest.readBytes())
    }

    @Test
    fun unsolicitedPartialResponseDoesNotCreateFile() {
        server.forcePartial = true
        assertEquals(EngineStatus.FAILED, engine().run())
        assertEquals(false, dest.exists())
        server.forcePartial = false
        finish()
    }

    @Test
    fun cancelledResponseCannotOverwriteReplacementWithSameId() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val staleReads = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val old = chain.request().url.encodedPath == "/old"
            val body = if (old) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                // A deliberately non-cooperative interceptor returns after Call.cancel().
                val bytes = Buffer().write(OLD)
                val tracked = object : ForwardingSource(bytes) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        staleReads.incrementAndGet()
                        return super.read(sink, byteCount)
                    }
                    override fun close() {
                        super.close()
                        closed.countDown()
                    }
                }.buffer()
                object : ResponseBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength(): Long = OLD.size.toLong()
                    override fun source(): BufferedSource = tracked
                }
            } else NEW.toResponseBody()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Last-Modified", if (old) LAST_MODIFIED else "Tue, 17 Nov 2026 08:00:00 GMT")
                .body(body).build()
        }.build()
        val engine = MediaDownloadEngine(client, Online, store)
        fun request(path: String) = MediaDownloadEngine.Request(
            ID, "http://server.test/$path", dest, allowMetered = true, allowRoaming = true,
        )
        try {
            val oldJob = engine.startTracked(request("old"))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            engine.cancel(ID)
            engine.start(request("new"))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (engine.snapshot(ID)?.status != EngineStatus.SUCCEEDED && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(EngineStatus.SUCCEEDED, engine.snapshot(ID)?.status)
            assertContentEquals(NEW, dest.readBytes())
            release.countDown()
            assertTrue(closed.await(5, TimeUnit.SECONDS), "stale response was not closed")
            runBlocking { withTimeout(5_000) { oldJob.join() } }
            assertEquals(0, staleReads.get())
            assertContentEquals(NEW, dest.readBytes())
            assertEquals(ResumeValidator("Tue, 17 Nov 2026 08:00:00 GMT", NEW.size.toLong()), store.get(dest))
            assertEquals(EngineStatus.SUCCEEDED, engine.snapshot(ID)?.status)
        } finally {
            release.countDown()
            engine.cancel(ID)
        }
    }

    @Test
    fun cancelledGenerationCannotPublishCallAfterSameIdRestart() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gets = AtomicInteger()
        val staleRequests = AtomicInteger()
        dest.writeBytes(OLD.copyOf(CUT))
        val heldStore = object : ResumeValidatorStore {
            override fun get(file: File): ResumeValidator? {
                if (gets.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return store.get(file)
            }
            override fun put(file: File, validator: ResumeValidator?) = store.put(file, validator)
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val old = chain.request().url.encodedPath == "/old"
            if (old) staleRequests.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Last-Modified", if (old) LAST_MODIFIED else "Tue, 17 Nov 2026 08:00:00 GMT")
                .body((if (old) OLD else NEW).toResponseBody()).build()
        }.build()
        val engine = MediaDownloadEngine(client, Online, heldStore)
        fun request(path: String) = MediaDownloadEngine.Request(
            ID, "http://server.test/$path", dest, allowMetered = true, allowRoaming = true,
        )
        val old = engine.startTracked(request("old"))
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "old generation never reached validator lookup")
            engine.cancel(ID)
            val replacement = engine.startTracked(request("new"))
            runBlocking { withTimeout(5_000) { replacement.join() } }
            assertEquals(EngineStatus.SUCCEEDED, engine.snapshot(ID)?.status)
            assertContentEquals(NEW, dest.readBytes())
            release.countDown()
            // Observe the exact cancelled generation finishing, not a sleep or new ID lookup.
            runBlocking { withTimeout(5_000) { old.join() } }
            assertTrue(old.isCancelled)
            assertEquals(0, staleRequests.get())
            assertContentEquals(NEW, dest.readBytes())
            assertEquals(ResumeValidator("Tue, 17 Nov 2026 08:00:00 GMT", NEW.size.toLong()), store.get(dest))
            assertEquals(EngineStatus.SUCCEEDED, engine.snapshot(ID)?.status)
        } finally {
            release.countDown()
            engine.cancel(ID)
            runBlocking { withTimeout(5_000) { old.join() } }
        }
    }

    @Test
    fun cancelledResponseCannotTruncateReplacementAfterHeaderAdmission() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val old = chain.request().url.encodedPath == "/old"
            val body = if (old) {
                val bytes = Buffer().write(OLD)
                object : ResponseBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength(): Long {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        return OLD.size.toLong()
                    }
                    override fun source(): BufferedSource = bytes
                }
            } else NEW.toResponseBody()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .header("Last-Modified", if (old) LAST_MODIFIED else "Tue, 17 Nov 2026 08:00:00 GMT")
                .body(body).build()
        }.build()
        val engine = MediaDownloadEngine(client, Online, store)
        fun request(path: String) = MediaDownloadEngine.Request(
            ID, "http://server.test/$path", dest, allowMetered = true, allowRoaming = true,
        )
        val old = engine.startTracked(request("old"))
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "old response never reached header processing")
            engine.cancel(ID)
            val replacement = engine.startTracked(request("new"))
            runBlocking { withTimeout(5_000) { replacement.join() } }
            assertEquals(EngineStatus.SUCCEEDED, engine.snapshot(ID)?.status)
            assertContentEquals(NEW, dest.readBytes())
            release.countDown()
            runBlocking { withTimeout(5_000) { old.join() } }
            assertTrue(old.isCancelled)
            assertContentEquals(NEW, dest.readBytes())
            assertEquals(ResumeValidator("Tue, 17 Nov 2026 08:00:00 GMT", NEW.size.toLong()), store.get(dest))
            assertEquals(EngineStatus.SUCCEEDED, engine.snapshot(ID)?.status)
        } finally {
            release.countDown()
            engine.cancel(ID)
            runBlocking { withTimeout(5_000) { old.join() } }
        }
    }

    /** A first attempt that loses the connection after [CUT] bytes, then the app is killed. */
    private fun interruptedDownload() {
        server.cutAfter = CUT
        val status = engine().run()
        assertEquals(EngineStatus.FAILED, status)
        assertEquals(CUT.toLong(), dest.length())
        server.cutAfter = null
    }

    /** The next start: a new engine, with what the store kept. */
    private fun finish() {
        assertEquals(EngineStatus.SUCCEEDED, engine().run())
    }

    private fun engine() = MediaDownloadEngine(server.client(), Online, store)

    private fun MediaDownloadEngine.run(): EngineStatus {
        start(
            MediaDownloadEngine.Request(
                id = ID,
                url = "http://server.test/Items/item/Download",
                destFile = dest,
                allowMetered = true,
                allowRoaming = true,
            ),
        )
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val status = snapshot(ID)?.status
            if (status == EngineStatus.SUCCEEDED || status == EngineStatus.FAILED) {
                return status
            }
            Thread.sleep(10)
        }
        fail("The download never ended: ${snapshot(ID)}")
    }

    /**
     * Serves one file with Range and If-Range as Jellyfin does (Last-Modified, no ETag): If-Range
     * that does not match gives 200 with the whole file, a range past the end 416.
     */
    private class StandInServer {
        class Seen(val range: String?, val ifRange: String?)

        @Volatile var content: ByteArray = OLD
        @Volatile var lastModified: String? = LAST_MODIFIED
        @Volatile var honoursIfRange = true
        /** Loses the connection after this many bytes of the body. */
        @Volatile var cutAfter: Int? = null
        @Volatile var cleanEofAfter: Int? = null
        @Volatile var advertisedLength: Long? = null
        @Volatile var rangeOverride: String? = null
        @Volatile var forcePartial = false
        val requests = CopyOnWriteArrayList<Seen>()
        val codes = CopyOnWriteArrayList<Int>()

        fun replace(bytes: ByteArray, lastModified: String?) {
            content = bytes
            this.lastModified = lastModified
        }

        fun client(): OkHttpClient =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val range = request.header("Range")
                    val ifRange = request.header("If-Range")
                    requests.add(Seen(range, ifRange))
                    val file = content
                    val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                    val rangeApplies =
                        from != null &&
                            (!honoursIfRange || ifRange == null || ifRange == lastModified)
                    val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    lastModified?.let { builder.header("Last-Modified", it) }
                    val code =
                        when {
                            forcePartial -> 206
                            !rangeApplies -> 200
                            from!! >= file.size -> 416
                            else -> 206
                        }
                    codes.add(code)
                    when (code) {
                        200 -> builder.message("OK").body(body(file))
                        206 ->
                            builder
                                .message("Partial Content")
                                .header(
                                    "Content-Range",
                                    "bytes ${from ?: 0}-${file.size - 1}/${file.size}",
                                )
                                .body(body(file.copyOfRange(from ?: 0, file.size)))
                        else ->
                            builder
                                .message("Range Not Satisfiable")
                                .header("Content-Range", "bytes */${file.size}")
                                .body("".toResponseBody())
                    }
                    rangeOverride?.let {
                        if (it.isEmpty()) builder.removeHeader("Content-Range")
                        else builder.header("Content-Range", it)
                    }
                    builder.code(code).build()
                }
                .build()

        private fun body(bytes: ByteArray): ResponseBody {
            if (cleanEofAfter != null || advertisedLength != null) {
                val data = Buffer().write(bytes, 0, cleanEofAfter ?: bytes.size)
                val length = advertisedLength ?: bytes.size.toLong()
                return object : ResponseBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength(): Long = length
                    override fun source(): BufferedSource = data
                }
            }
            val cut = cutAfter ?: return bytes.toResponseBody()
            return object : ResponseBody() {
                override fun contentType(): MediaType? = null

                override fun contentLength() = bytes.size.toLong()

                override fun source(): BufferedSource {
                    val sent = Buffer().write(bytes, 0, cut)
                    return object : ForwardingSource(sent) {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                val n = super.read(sink, byteCount)
                                if (n == -1L) throw IOException("connection reset")
                                return n
                            }
                        }
                        .buffer()
                }
            }
        }
    }

    private object Online : NetworkConnectivity {
        override fun isOnline() = true

        override fun isMetered() = false

        override fun isRoaming() = false
    }

    private companion object {
        const val ID = 1L
        const val CUT = 3_000
        const val LAST_MODIFIED = "Sat, 14 Nov 2026 22:45:55 GMT"
        val OLD = ByteArray(10_000) { (it % 251).toByte() }
        val NEW = ByteArray(10_000) { (it % 241 + 7).toByte() }
        val NEW_LONGER = ByteArray(12_000) { (it % 239 + 3).toByte() }
        val NEW_SHORTER = ByteArray(8_000) { (it % 233 + 5).toByte() }
    }
}
