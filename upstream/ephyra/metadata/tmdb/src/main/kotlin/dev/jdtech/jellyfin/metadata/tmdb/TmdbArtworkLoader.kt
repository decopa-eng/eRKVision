package dev.jdtech.jellyfin.metadata.tmdb

import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Dedicated credential-free artwork transport. Explicit opt-in, two active reads,
 * no redirects, no cookies, no authentication, bounded decoded transport bytes.
 * Returns container-signature-checked bytes, not a decoded or render-safe bitmap.
 * Only cache responses demonstrably fresh for the full local cache TTL.
 */
class TmdbArtworkLoader(
    private val cache: TmdbArtworkCache,
    // Test-only interceptor injection. Never use a Jellyfin or metadata-authenticated client.
    client: OkHttpClient = OkHttpClient(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val http = client.newBuilder()
        .followRedirects(false).followSslRedirects(false)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .cookieJar(CookieJar.NO_COOKIES).cache(null)
        .retryOnConnectionFailure(false)
        .callTimeout(15, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS).build()
    private val slots = Semaphore(2)
    private val lock = Any()
    private var enabled = false
    private var generation = 0L
    private val active = mutableSetOf<Call>()

    /** Composition root calls only after explicit user opt-in. */
    fun enable() = synchronized(lock) {
        if (!enabled) { generation++; enabled = true }
    }

    /** Prevent stale delivery before cancelling transport and removing owned cached bytes. */
    suspend fun disable() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            enabled = false
            generation++
            active.forEach { it.cancel() }
            cache.clear()
        }
    }

    private fun requireCurrent(expected: Long) {
        if (!enabled || generation != expected) throw TmdbFailure(409)
    }

    private data class Download(val bytes: ByteArray, val cacheable: Boolean)

    // Deliberately conservative: no heuristic freshness, Vary-dependent reuse,
    // private/uncacheable responses, missing/malformed dates, or stale reuse.
    private fun cacheable(response: Response): Boolean {
        val cc = response.cacheControl
        if (!cc.isPublic || cc.isPrivate || cc.noStore || cc.noCache || cc.mustRevalidate ||
            cc.maxAgeSeconds <= 0 || response.header("Vary") != null ||
            response.header("Set-Cookie") != null) return false
        // A last-value lookup would hide conflicting freshness metadata.
        // The image may still be delivered, but ambiguous dates or ages
        // cannot establish permission to retain it on disk.
        val dateHeader = response.headers.values("Date").singleOrNull() ?: return false
        val ageHeaders = response.headers.values("Age")
        if (ageHeaders.size > 1) return false
        val date = try {
            ZonedDateTime.parse(dateHeader,
                DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (_: Exception) { return false }
        val now = nowMillis()
        if (date < 0 || now < date) return false
        val age = ageHeaders.singleOrNull()?.let {
            if (it.isEmpty() || it.any { c -> c !in '0'..'9' }) return false
            it.toLongOrNull()?.takeIf { n -> n in 0..Int.MAX_VALUE.toLong() } ?: return false
        } ?: 0L
        val responseDelay = (response.receivedResponseAtMillis - response.sentRequestAtMillis)
            .coerceAtLeast(0)
        val elapsed = maxOf(now - date, age * 1000L + responseDelay)
        // Additional margin for response handling and disk publication.
        return cc.maxAgeSeconds.toLong() * 1000L - elapsed >= cache.ttlMillis + 60_000L
    }

    suspend fun load(url: String): ByteArray {
        cache.requireUrl(url)
        // Capture generation before queuing for a permit, not after a future opt-in.
        val session = synchronized(lock) {
            if (!enabled) throw TmdbFailure(403)
            generation
        }
        return slots.withPermit {
            withContext(Dispatchers.IO) {
                synchronized(lock) {
                    requireCurrent(session)
                    cache.read(url)?.let { return@withContext it }
                }
                val request = Request.Builder().url(url).get()
                    .header("Accept", "image/jpeg,image/png,image/webp").build()
                val call = http.newCall(request)
                synchronized(lock) {
                    requireCurrent(session)
                    active.add(call)
                }
                try {
                    val download = suspendCancellableCoroutine<Download> { continuation ->
                        continuation.invokeOnCancellation { call.cancel() }
                        call.enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                continuation.resumeWith(Result.failure(TmdbFailure(503)))
                            }
                            override fun onResponse(call: Call, response: Response) {
                                val result = try {
                                    response.use {
                                        if (it.code != 200) throw TmdbFailure(it.code)
                                        val body = it.body ?: throw TmdbFailure(502)
                                        val expected = when (url.substringAfterLast('.')) {
                                            "jpg", "jpeg" -> "jpeg"
                                            else -> url.substringAfterLast('.')
                                        }
                                        val mime = body.contentType()
                                        if (mime == null || mime.type != "image" || mime.subtype != expected) throw TmdbFailure(502)
                                        val limit = cache.maxImageBytes.toLong()
                                        if (body.contentLength() > limit) throw TmdbFailure(413)
                                        val source = body.source()
                                        if (source.request(limit + 1)) throw TmdbFailure(413)
                                        val bytes = source.readByteArray()
                                        if (!cache.imageSignature(url, bytes)) throw TmdbFailure(502)
                                        Result.success(Download(bytes, cacheable(it)))
                                    }
                                } catch (e: TmdbFailure) { Result.failure(e) }
                                catch (_: IOException) { Result.failure(TmdbFailure(503)) }
                                catch (_: IllegalArgumentException) { Result.failure(TmdbFailure(502)) }
                                catch (_: IllegalStateException) { Result.failure(TmdbFailure(502)) }
                                continuation.resumeWith(result)
                            }
                        })
                    }
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) {
                        requireCurrent(session)
                        if (download.cacheable) cache.put(url, download.bytes)
                        download.bytes
                    }
                } finally {
                    synchronized(lock) { active.remove(call) }
                }
            }
        }
    }
}
