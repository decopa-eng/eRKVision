package dev.jdtech.jellyfin.application.profiles.service

import dev.jdtech.jellyfin.application.profiles.port.HouseholdKeyVault
import dev.jdtech.jellyfin.application.profiles.port.HouseholdProfileStore
import dev.jdtech.jellyfin.domain.profiles.model.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlin.test.*
import org.junit.jupiter.api.Test

class HouseholdVaultCancellationTest {
    private suspend fun verifyCancelledVaultHandoff(duplex: Boolean) = coroutineScope {
        val root = Files.createTempDirectory("vault-cancel").toFile()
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
        val legacy = object : HouseholdProfileStore {
            override suspend fun read() = initial
            override suspend fun update(transform: (HouseholdProfiles) -> HouseholdProfiles): HouseholdProfiles =
                error("Unexpected legacy update")
        }
        val entered = CompletableDeferred<ByteArray>()
        val release = CountDownLatch(1)
        val vault = object : HouseholdKeyVault {
            override fun create(pairing: String, local: String, peer: String, wire: ByteArray) = Unit
            override fun openDisk(pairing: String, local: String, peer: String) = ByteArray(32) { 51 }
            override fun openWire(pairing: String, local: String, peer: String): ByteArray =
                ByteArray(32) { 42 }.also {
                    entered.complete(it)
                    check(release.await(5, TimeUnit.SECONDS))
                }
            override fun destroyRevoked(pairing: String) = Unit
        }
        try {
            val store = HouseholdMigratingStore(legacy, { vault }, root)
            val peer = HouseholdPeerState(pair, local, remote, setOf(key), setOf(profile))
            val seed = ByteArray(32) { 42 }
            try {
                store.activateConfirmed(peer, listOf(HouseholdLocalBinding(key, "local-profile", media)), seed, true)
            } finally {
                seed.fill(0)
            }
            val before = store.read()
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            ServerSocket(0, 1, loopback).use { listener ->
                Socket(loopback, listener.localPort).use {
                    listener.accept().use { accepted ->
                        val job = launch {
                            if (duplex) store.respondDuplex(accepted) else store.receiveOne(accepted, true)
                            error("Cancelled vault acquisition must not reach network delivery")
                        }
                        try {
                            val returned = withTimeout(5_000) { entered.await() }
                            assertTrue(returned.all { it == 42.toByte() })
                            job.cancel()
                            release.countDown()
                            withTimeout(5_000) { job.join() }
                            assertTrue(job.isCancelled)
                            assertTrue(returned.all { it == 0.toByte() })
                            assertEquals(before, store.read())
                            assertEquals(HouseholdMigratingStore.PairingState.ACTIVE, store.syncStatus().state)
                        } finally {
                            release.countDown()
                            job.cancelAndJoin()
                        }
                    }
                }
            }
        } finally {
            release.countDown()
            root.deleteRecursively()
        }
    }

    @Test
    fun cancelledActivationCandidateLeavesLegacyAuthoritative() = runBlocking {
        val root = Files.createTempDirectory("activation-cancel").toFile()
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
        val legacy = object : HouseholdProfileStore {
            override suspend fun read() = initial
            override suspend fun update(transform: (HouseholdProfiles) -> HouseholdProfiles): HouseholdProfiles =
                error("Cancelled activation must not change legacy")
        }
        val entered = CompletableDeferred<ByteArray>()
        val release = CountDownLatch(1)
        val seed = ByteArray(32) { 42 }
        val vault = object : HouseholdKeyVault {
            override fun create(pairing: String, local: String, peer: String, wire: ByteArray) = Unit
            override fun openDisk(pairing: String, local: String, peer: String): ByteArray =
                ByteArray(32) { 51 }.also {
                    entered.complete(it)
                    check(release.await(5, TimeUnit.SECONDS))
                }
            override fun openWire(pairing: String, local: String, peer: String): ByteArray = error("No active peer")
            override fun destroyRevoked(pairing: String) = Unit
        }
        try {
            val store = HouseholdMigratingStore(legacy, { vault }, root)
            val job = launch {
                store.activateConfirmed(HouseholdPeerState(pair, local, remote, setOf(key), setOf(profile)),
                    listOf(HouseholdLocalBinding(key, "local-profile", media)), seed, true)
                error("Cancelled candidate must not activate")
            }
            try {
                val returned = withTimeout(5_000) { entered.await() }
                assertTrue(returned.all { it == 51.toByte() })
                job.cancel()
                release.countDown()
                withTimeout(5_000) { job.join() }
                assertTrue(job.isCancelled)
                assertTrue(returned.all { it == 0.toByte() })
                assertFalse(root.resolve("paired-active-v1").exists())
                assertFalse(root.resolve("paired-$pair.enc").exists())
                assertEquals(initial, store.read())
                assertEquals(HouseholdMigratingStore.PairingState.LOCAL_ONLY, store.syncStatus().state)
            } finally {
                release.countDown()
                job.cancelAndJoin()
            }
        } finally {
            release.countDown()
            seed.fill(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun cancelledSingleDeliveryVaultHandoffWipesWireKey() = runBlocking {
        verifyCancelledVaultHandoff(false)
    }

    @Test
    fun cancelledDuplexVaultHandoffWipesWireKey() = runBlocking {
        verifyCancelledVaultHandoff(true)
    }
}
