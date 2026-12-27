package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.application.profiles.service.HouseholdProfileService
import dev.jdtech.jellyfin.application.profiles.port.ProfilePinAttemptStore
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdMediaKey
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileProfilePinAttemptStoreTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun partialAttemptsAndCooldownSurviveRecreatedServiceAndAdapter() = runBlocking {
        val profileFile = File(directory.root, "profiles.json")
        val attempts = File(directory.root, "local-attempts")
        var now = 1_000_000_000L
        fun service() = HouseholdProfileService(FileHouseholdProfileStore(profileFile),
            monotonicNanos = { now }, pinAttempts = FileProfilePinAttemptStore(attempts)) { "one" }
        var current = service()
        current.create("One")
        current.recordPlayback("one", HouseholdMediaKey("local-document", "a".repeat(64)), 42, false)
        current.changePin("one", null, "1234")
        current.lockActive()
        val before = current.snapshot()
        repeat(3) { assertTrue(runCatching { current.unlockAndSelect("one", "0000") }.isFailure) }
        assertEquals(3, FileProfilePinAttemptStore(attempts).read("one"))
        current = service()
        repeat(2) { assertTrue(runCatching { current.unlockAndSelect("one", "0000") }.isFailure) }
        assertEquals(5, FileProfilePinAttemptStore(attempts).read("one"))
        current = service()
        assertTrue(runCatching { current.unlockAndSelect("one", "1234") }.isFailure)
        now += 29_999_999_999L
        assertTrue(runCatching { current.unlockAndSelect("one", "1234") }.isFailure)
        now += 1L
        current.unlockAndSelect("one", "1234")
        assertTrue(current.canAccess("one"))
        assertEquals(before, current.snapshot())
        assertEquals(0, FileProfilePinAttemptStore(attempts).read("one"))
        assertEquals(0, FileProfilePinAttemptStore(attempts).read("unrelated"))
    }

    @Test
    fun malformedRecordFailsClosedWithoutChangingProfiles() = runBlocking {
        val attempts = File(directory.root, "local-attempts")
        val store = FileProfilePinAttemptStore(attempts)
        val profileFile = File(directory.root, "profiles.json")
        val service = HouseholdProfileService(FileHouseholdProfileStore(profileFile), pinAttempts = store) { "one" }
        service.create("One")
        service.changePin("one", null, "1234")
        service.lockActive()
        val before = service.snapshot()
        store.write("one", 1)
        val file = attempts.listFiles()!!.single()
        file.writeBytes(byteArrayOf(99))
        assertTrue(runCatching { service.unlockAndSelect("one", "1234") }.isFailure)
        assertTrue(!service.canAccess("one"))
        assertEquals(before, service.snapshot())
        assertEquals(listOf(99.toByte()), file.readBytes().toList())
    }

    @Test
    fun interruptedReservationCannotRefundAttemptOrUnlockProfile() = runBlocking {
        val profiles = File(directory.root, "profiles.json")
        val attempts = File(directory.root, "local-attempts")
        val durable = FileProfilePinAttemptStore(attempts)
        var interrupt = false
        val wrapped = object : ProfilePinAttemptStore {
            override suspend fun read(profileId: String): Int = durable.read(profileId)
            override suspend fun write(profileId: String, count: Int) {
                durable.write(profileId, count)
                if (interrupt && count > 0) throw CancellationException("synthetic interruption after reservation")
            }
        }
        val service = HouseholdProfileService(FileHouseholdProfileStore(profiles), pinAttempts = wrapped) { "one" }
        service.create("One")
        service.changePin("one", null, "1234")
        service.lockActive()
        val before = service.snapshot()
        interrupt = true
        val failure = runCatching { service.unlockAndSelect("one", "1234") }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(!service.canAccess("one"))
        assertEquals(before, service.snapshot())
        assertEquals(1, FileProfilePinAttemptStore(attempts).read("one"))
        val restarted = HouseholdProfileService(FileHouseholdProfileStore(profiles),
            pinAttempts = FileProfilePinAttemptStore(attempts))
        restarted.unlockAndSelect("one", "1234")
        assertTrue(restarted.canAccess("one"))
        assertEquals(before, restarted.snapshot())
        assertEquals(0, FileProfilePinAttemptStore(attempts).read("one"))
    }

    @Test
    fun failedReservationOrClearCannotAuthorizeCorrectPin() = runBlocking {
        val profiles = File(directory.root, "profiles.json")
        val attempts = File(directory.root, "local-attempts")
        val durable = FileProfilePinAttemptStore(attempts)
        var failReservation = false
        var failClear = false
        val wrapped = object : ProfilePinAttemptStore {
            override suspend fun read(profileId: String): Int = durable.read(profileId)
            override suspend fun write(profileId: String, count: Int) {
                if ((count > 0 && failReservation) || (count == 0 && failClear))
                    throw IOException("synthetic budget write failure")
                durable.write(profileId, count)
            }
        }
        val service = HouseholdProfileService(FileHouseholdProfileStore(profiles), pinAttempts = wrapped) { "one" }
        service.create("One")
        service.changePin("one", null, "1234")
        service.lockActive()
        val before = service.snapshot()
        failReservation = true
        assertTrue(runCatching { service.unlockAndSelect("one", "1234") }.exceptionOrNull() is IOException)
        assertEquals(0, durable.read("one"))
        assertTrue(!service.canAccess("one"))
        assertEquals(before, service.snapshot())
        failReservation = false
        failClear = true
        assertTrue(runCatching { service.unlockAndSelect("one", "1234") }.exceptionOrNull() is IOException)
        assertEquals(1, durable.read("one"))
        assertTrue(!service.canAccess("one"))
        assertEquals(before, service.snapshot())
        failClear = false
        service.unlockAndSelect("one", "1234")
        assertTrue(service.canAccess("one"))
        assertEquals(0, durable.read("one"))
        assertEquals(before, service.snapshot())
    }

    @Test
    fun nonRegularAndOversizedBudgetPathsFailClosedWithoutFollowingLinks() = runBlocking {
        val attempts = File(directory.root, "local-attempts")
        val store = FileProfilePinAttemptStore(attempts)
        store.write("one", 3)
        val record = attempts.listFiles()!!.single()
        val original = File(directory.root, "unrelated")
        original.writeBytes(byteArrayOf(4))
        Files.delete(record.toPath())
        Files.createSymbolicLink(record.toPath(), original.toPath())
        assertTrue(runCatching { store.read("one") }.isFailure)
        assertTrue(runCatching { store.write("one", 0) }.isFailure)
        assertTrue(runCatching { store.write("one", 2) }.isFailure)
        assertTrue(Files.isSymbolicLink(record.toPath()))
        assertEquals(listOf(4.toByte()), original.readBytes().toList())
        Files.delete(record.toPath())
        record.writeBytes(byteArrayOf(1, 2))
        assertTrue(runCatching { store.read("one") }.isFailure)
        assertTrue(runCatching { store.write("one", 1) }.isFailure)
        assertEquals(listOf(1.toByte(), 2.toByte()), record.readBytes().toList())
        val linkedRoot = File(directory.root, "linked-root")
        Files.createSymbolicLink(linkedRoot.toPath(), attempts.toPath())
        val linked = FileProfilePinAttemptStore(linkedRoot)
        assertTrue(runCatching { linked.read("one") }.isFailure)
        assertTrue(runCatching { linked.write("two", 1) }.isFailure)
        assertEquals(listOf(1.toByte(), 2.toByte()), record.readBytes().toList())
        assertEquals(1, attempts.listFiles()!!.size)
    }

    @Test
    fun profileKeysAreIndependentAndClearingRemovesOnlyTargetRecord() = runBlocking {
        val attempts = File(directory.root, "local-attempts")
        val store = FileProfilePinAttemptStore(attempts)
        store.write("../one", 5)
        store.write("two", 3)
        assertEquals(2, attempts.listFiles()!!.size)
        assertTrue(attempts.listFiles()!!.all { it.name.matches(Regex("[0-9a-f]{64}\\.count")) && it.length() == 1L })
        store.write("../one", 0)
        assertEquals(0, FileProfilePinAttemptStore(attempts).read("../one"))
        assertEquals(3, FileProfilePinAttemptStore(attempts).read("two"))
    }
}
