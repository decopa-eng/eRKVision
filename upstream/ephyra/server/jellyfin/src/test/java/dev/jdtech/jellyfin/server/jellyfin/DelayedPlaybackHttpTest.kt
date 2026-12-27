package dev.jdtech.jellyfin.server.jellyfin

import android.app.Application
import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.domain.catalog.model.Segment
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.repository.StandInServer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

/**
 * Real SDK HTTP transport and production adapters over an isolated loopback fixture.
 * ViewModel admission is independently exercised by the Android engine suite.
 * This does not claim an end-to-end delayed player response.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class DelayedPlaybackHttpTest {
    @Test fun delayedAutoplayTrueReturnsTrue() = delayedPreference(true)
    @Test fun delayedAutoplayFalseReturnsFalse() = delayedPreference(false)

    private fun delayedPreference(preference: Boolean) = runBlocking {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        StandInServer(concurrent = true) { request ->
            if (request.method != "GET" || request.path != "/Users/Me") {
                StandInServer.Response(404)
            } else {
                arrived.countDown()
                if (release.await(5, TimeUnit.SECONDS)) ok(userJson(preference))
                else StandInServer.Response(500)
            }
        }.use { server ->
            val session = JellyfinServerSession(api(server))
            val answer = async(Dispatchers.IO) { session.autoPlayNextEpisode() }
            try {
                assertTrue(arrived.await(5, TimeUnit.SECONDS), "preference request did not reach HTTP server")
                assertFalse(answer.isCompleted, "preference was not held")
                release.countDown()
                assertEquals(preference, withTimeout(8_000) { answer.await() })
                assertEquals(listOf("/Users/Me"), server.requests.map { it.path })
                assertTrue(server.requests.single().headers.getValue("authorization").contains("token"))
            } finally {
                release.countDown()
                answer.cancelAndJoin()
            }
        }
    }

    @Test fun delayedFirstSegmentRequestReturnsLastWithoutMixingResponses() = runBlocking {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val visits = AtomicInteger()
        StandInServer(concurrent = true) { request ->
            if (request.method != "GET") StandInServer.Response(404)
            else when (request.path) {
                "/MediaSegments/$A" -> when (visits.incrementAndGet()) {
                    1 -> {
                        arrived.countDown()
                        if (release.await(5, TimeUnit.SECONDS)) ok(segments(A, "Intro", 6000))
                        else StandInServer.Response(500)
                    }
                    2 -> ok(segments(A, "Recap", 9000))
                    else -> StandInServer.Response(500)
                }
                "/MediaSegments/$B" -> ok(segments(B, "Preview", 7000))
                else -> StandInServer.Response(404)
            }
        }.use { server ->
            val playback = JellyfinPlayback(api(server), JellyfinDeviceProfiles())
            val old = async(Dispatchers.IO) { playback.segments(A.toItemId()) }
            try {
                assertTrue(arrived.await(5, TimeUnit.SECONDS), "first A request not received")
                assertFalse(old.isCompleted)
                assertEquals(listOf(Segment(SegmentType.PREVIEW, 1000L, 7000L)),
                    withTimeout(8_000) { playback.segments(B.toItemId()) })
                assertFalse(old.isCompleted, "first A returned before B")
                assertEquals(listOf(Segment(SegmentType.RECAP, 1000L, 9000L)),
                    withTimeout(8_000) { playback.segments(A.toItemId()) })
                assertFalse(old.isCompleted, "first A returned before second A")
                release.countDown()
                assertEquals(listOf(Segment(SegmentType.INTRO, 1000L, 6000L)),
                    withTimeout(8_000) { old.await() })
                assertEquals(listOf("/MediaSegments/$A", "/MediaSegments/$B", "/MediaSegments/$A"),
                    server.requests.map { it.path })
                assertTrue(server.requests.all { it.headers.getValue("authorization").contains("token") })
            } finally {
                release.countDown()
                old.cancelAndJoin()
            }
        }
    }

    @Test fun cancelledSegmentWaiterDoesNotReturnLateValue() = runBlocking {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val answering = CountDownLatch(1)
        StandInServer(concurrent = true) { request ->
            if (request.method != "GET" || request.path != "/MediaSegments/$A") {
                StandInServer.Response(404)
            } else {
                arrived.countDown()
                if (release.await(5, TimeUnit.SECONDS)) {
                    answering.countDown()
                    ok(segments(A, "Intro", 6000))
                } else StandInServer.Response(500)
            }
        }.use { server ->
            val playback = JellyfinPlayback(api(server), JellyfinDeviceProfiles())
            val old = async(Dispatchers.IO) { playback.segments(A.toItemId()) }
            try {
                assertTrue(arrived.await(5, TimeUnit.SECONDS))
                assertFalse(old.isCompleted)
                withTimeout(4_000) { old.cancelAndJoin() }
                assertTrue(old.isCancelled)
                release.countDown()
                assertTrue(answering.await(5, TimeUnit.SECONDS), "server did not attempt late response")
                assertTrue(old.isCancelled)
                assertEquals(listOf("/MediaSegments/$A"), server.requests.map { it.path })
            } finally {
                release.countDown()
                old.cancelAndJoin()
            }
        }
    }

    private fun api(server: StandInServer) = JellyfinApi(StandInServer.context()).apply {
        api.update(baseUrl = server.baseUrl, accessToken = "token")
        userId = StandInServer.USER_ID.toUuid()
    }

    private fun ok(body: String) = StandInServer.Response(200, body = body.toByteArray())

    // Reuse recorded SDK-compatible configuration, changing only the tested flag.
    private fun userJson(preference: Boolean): String {
        val path = "contract/JellyfinServerConnectorContractTest/the-right-password-logs-in-and-the-session-can-be-ended.json"
        val user = Json.parseToJsonElement(StandInServer.resource(path)).jsonArray.first()
            .jsonObject.getValue("json").jsonObject.getValue("User").jsonObject
        val config = user.getValue("Configuration").jsonObject
        return JsonObject(user + ("Configuration" to JsonObject(config +
            ("EnableNextEpisodeAutoPlay" to JsonPrimitive(preference))))).toString()
    }

    private fun segments(item: String, type: String, endMs: Long): String {
        val endTicks = endMs * 10000L
        return """{"Items":[{"Id":"00000000000000000000000000000601","ItemId":"$item","Type":"$type","StartTicks":10000000,"EndTicks":$endTicks}],"TotalRecordCount":1,"StartIndex":0}"""
    }

    private companion object {
        const val A = "00000000-0000-0000-0000-000000000312"
        const val B = "00000000-0000-0000-0000-000000000313"
    }
}
