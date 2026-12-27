package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.application.profiles.service.HouseholdProfileService
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdMediaKey
import java.io.File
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
