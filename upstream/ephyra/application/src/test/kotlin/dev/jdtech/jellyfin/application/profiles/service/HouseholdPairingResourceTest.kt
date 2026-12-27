package dev.jdtech.jellyfin.application.profiles.service

import dev.jdtech.jellyfin.domain.profiles.model.*
import java.io.File
import java.nio.file.Files
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlin.test.*
import org.junit.jupiter.api.Test

class HouseholdPairingResourceTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private suspend fun <T : AutoCloseable> cancelledTransfer(open: () -> T): T = coroutineScope {
        val created = CompletableDeferred<T>()
        val release = CountDownLatch(1)
        val job = launch {
            acquirePairingResource(Dispatchers.IO) {
                open().also {
                    created.complete(it)
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }.use { error("Cancelled resource must not reach its caller") }
        }
        try {
            val resource = withTimeout(5_000) { created.await() }
            job.cancel()
            release.countDown()
            withTimeout(5_000) { job.join() }
            assertTrue(job.isCancelled)
            resource
        } finally {
            release.countDown()
            job.cancelAndJoin()
        }
    }

    @Test
    fun cancelledListenerTransferClosesBoundSocket() = runBlocking {
        val listener = cancelledTransfer { ServerSocket(0, 1, loopback) }
        assertTrue(listener.isClosed)
    }

    @Test
    fun cancelledAcceptedTransferClosesConnectedSocket() = runBlocking {
        ServerSocket(0, 1, loopback).use { listener ->
            listener.soTimeout = 5_000
            Socket(loopback, listener.localPort).use { client ->
                val accepted = cancelledTransfer { listener.accept() }
                assertTrue(accepted.isClosed)
                client.soTimeout = 5_000
                assertEquals(-1, withContext(Dispatchers.IO) { client.getInputStream().read() })
            }
        }
    }

    @Test
    fun cancelledSecretTransferWipesDerivedKey() = runBlocking {
        val secret = ByteArray(32) { 42 }
        val created = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val job = launch {
            acquirePairingSecret(Dispatchers.IO) {
                created.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                secret
            }
            error("Cancelled secret must not reach its caller")
        }
        try {
            withTimeout(5_000) { created.await() }
            assertTrue(secret.all { it == 42.toByte() })
            job.cancel()
            release.countDown()
            withTimeout(5_000) { job.join() }
            assertTrue(job.isCancelled)
            assertTrue(secret.all { it == 0.toByte() })
        } finally {
            release.countDown()
            job.cancelAndJoin()
            secret.fill(0)
        }
    }

    @Test
    fun successfulSecretTransferPreservesKeyUntilCallerWipesIt() = runBlocking {
        val secret = ByteArray(32) { 42 }
        val result = acquirePairingSecret(Dispatchers.IO) { secret }
        try {
            assertSame(secret, result)
            assertTrue(result.all { it == 42.toByte() })
        } finally {
            result.fill(0)
        }
        assertTrue(secret.all { it == 0.toByte() })
    }

    @Test
    fun cancelledPairedStoreTransferClosesCandidateWithoutChangingSnapshot() = runBlocking {
        val root = Files.createTempDirectory("candidate-cancel").toFile()
        val disk = ByteArray(32) { 51 }
        val file = File(root, "paired.enc")
        val local = "00000000-0000-0000-0000-000000000001"
        val remote = "00000000-0000-0000-0000-000000000002"
        val profile = "00000000-0000-0000-0000-000000000003"
        val mediaId = "00000000-0000-0000-0000-000000000004"
        val pair = "00000000-0000-0000-0000-000000000005"
        val key = HouseholdSyncKey(profile, mediaId)
        val media = HouseholdMediaKey("local-document", "a".repeat(64))
        val initial = HouseholdProfiles(
            profiles = listOf(HouseholdProfile("local-profile", "Local")),
            activeId = "local-profile",
            viewing = listOf(HouseholdViewingState("local-profile", media, positionMs = 9000, displayTitle = "Movie")),
        )
        try {
            HouseholdPairedStore(file, disk, pair).use {
                it.initialize(initial, HouseholdPeerState(pair, local, remote, setOf(key), setOf(profile)),
                    listOf(HouseholdLocalBinding(key, "local-profile", media)))
            }
            val before = file.readBytes()
            val discarded = cancelledTransfer { HouseholdPairedStore(file, disk, pair) }
            // A valid existing archive rules out file-not-found as the reason for failure.
            try {
                assertFailsWith<IllegalStateException> { discarded.read() }
            } finally {
                discarded.close()
            }
            assertContentEquals(before, file.readBytes())
            HouseholdPairedStore(file, disk, pair).use { assertEquals(initial, it.read()) }
        } finally {
            disk.fill(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun successfulTransferLeavesResourceOwnedByCaller() = runBlocking {
        val listener = acquirePairingResource(Dispatchers.IO) { ServerSocket(0, 1, loopback) }
        listener.use { assertFalse(it.isClosed); assertTrue(it.isBound) }
        assertTrue(listener.isClosed)
    }
}
