package dev.jdtech.jellyfin.player.local.engine

import androidx.media3.common.Player
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EngineLifetimeTest {
    private fun config(parent: Job) =
        PlayerEngineConfig(OkHttpClient(), { 0L }, { 0L }, { 0L },
            CoroutineScope(Dispatchers.Unconfined + parent))

    private class Fixture(private val fail: Boolean = false, private val failRelease: Boolean = false) :
        PlayerEngine {
        override val id = PlayerEngineId.MPV
        lateinit var job: Job
        lateinit var received: PlayerEngineConfig
        var created = 0
        var released = 0
        var collectorClosed = false
        val player = Proxy.newProxyInstance(Player::class.java.classLoader,
            arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "release" -> {
                    assertFalse(job.isActive)
                    assertTrue(collectorClosed)
                    released++
                    if (failRelease) error("release fixture")
                    null
                }
                else -> error("Unexpected player method: ${method.name}")
            }
        } as Player
        val adapter = object : EnginePlayer {
            override val player: Player get() = this@Fixture.player
            override fun setSubtitleDelayMs(delayMs: Int) = Unit
        }

        override fun create(config: PlayerEngineConfig): EnginePlayer {
            created++
            received = config
            job = checkNotNull(config.scope.coroutineContext[Job])
            config.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { collectorClosed = true }
            }
            if (fail) error("creation fixture")
            return adapter
        }
    }

    @Test fun closingEngineCancelsItsCollectorsBeforeReleaseAndKeepsSession() {
        val parent = Job()
        try {
            val original = config(parent)
            val fixture = Fixture()
            val lifetime = EngineLifetime.create(fixture, original)
            assertSame(fixture.adapter, lifetime.enginePlayer)
            assertNotSame(parent, fixture.job)
            assertSame(original.httpClient, fixture.received.httpClient)
            assertSame(original.subtitleDelayUs, fixture.received.subtitleDelayUs)
            assertTrue(fixture.job.isActive)
            assertFalse(fixture.collectorClosed)
            lifetime.release()
            lifetime.release()
            assertEquals(1, fixture.released)
            assertTrue(parent.isActive)
        } finally { parent.cancel() }
    }

    @Test fun replacementLifetimeDoesNotRetainOldEngineJobs() {
        val parent = Job()
        try {
            val old = Fixture()
            val next = Fixture()
            val oldLifetime = EngineLifetime.create(old, config(parent))
            oldLifetime.release()
            val nextLifetime = EngineLifetime.create(next, config(parent))
            assertTrue(old.collectorClosed)
            assertFalse(old.job.isActive)
            assertTrue(next.job.isActive)
            assertNotSame(old.job, next.job)
            nextLifetime.release()
            assertEquals(1, old.released)
            assertEquals(1, next.released)
        } finally { parent.cancel() }
    }

    @Test fun failedCreationCancelsEngineWorkButNotSession() {
        val parent = Job()
        try {
            val fixture = Fixture(fail = true)
            assertFailsWith<IllegalStateException> { EngineLifetime.create(fixture, config(parent)) }
            assertFalse(fixture.job.isActive)
            assertTrue(fixture.collectorClosed)
            assertTrue(parent.isActive)
            assertEquals(0, fixture.released)
        } finally { parent.cancel() }
    }

    @Test fun endedSessionCannotAllocateAnotherEngine() {
        val parent = Job()
        parent.cancel()
        val fixture = Fixture()
        assertFailsWith<IllegalStateException> { EngineLifetime.create(fixture, config(parent)) }
        assertEquals(0, fixture.created)
    }

    @Test fun parentCancellationClosesCollectorsAndReleaseStillOccursOnce() {
        val parent = Job()
        val fixture = Fixture()
        val lifetime = EngineLifetime.create(fixture, config(parent))
        parent.cancel()
        assertTrue(fixture.collectorClosed)
        lifetime.release()
        lifetime.release()
        assertEquals(1, fixture.released)
    }

    @Test fun failedReleaseDoesNotRepeatNativeRelease() {
        val parent = Job()
        try {
            val fixture = Fixture(failRelease = true)
            val lifetime = EngineLifetime.create(fixture, config(parent))
            assertFailsWith<IllegalStateException> { lifetime.release() }
            lifetime.release()
            assertEquals(1, fixture.released)
            assertTrue(parent.isActive)
        } finally { parent.cancel() }
    }
}
