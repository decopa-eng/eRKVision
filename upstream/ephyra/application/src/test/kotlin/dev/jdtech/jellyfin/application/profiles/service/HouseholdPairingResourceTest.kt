package dev.jdtech.jellyfin.application.profiles.service

import java.io.Closeable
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

    private suspend fun <T : Closeable> cancelledTransfer(open: () -> T): T = coroutineScope {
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
    fun successfulTransferLeavesResourceOwnedByCaller() = runBlocking {
        val listener = acquirePairingResource(Dispatchers.IO) { ServerSocket(0, 1, loopback) }
        listener.use { assertFalse(it.isClosed); assertTrue(it.isBound) }
        assertTrue(listener.isClosed)
    }
}
