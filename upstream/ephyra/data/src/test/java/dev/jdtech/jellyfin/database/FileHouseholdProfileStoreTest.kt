package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.application.profiles.service.HouseholdProfileService
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdMediaKey
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdProfile
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdProfiles
import org.junit.Assert.assertArrayEquals
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileHouseholdProfileStoreTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun restartPreservesLocalProfilesAndState() = runBlocking {
        val file = File(directory.root, "profiles.json")
        val service = HouseholdProfileService(FileHouseholdProfileStore(file)) { "local-1" }
        service.create("Ev")
        service.recordPlayback("local-1", HouseholdMediaKey("local", "movie"), 42, false)
        assertEquals(service.snapshot(), FileHouseholdProfileStore(file).read())
    }

    @Test
    fun malformedSnapshotIsNotSilentlyReset() = runBlocking {
        val file = File(directory.root, "profiles.json")
        file.writeText("{invalid")
        val store = FileHouseholdProfileStore(file)
        assertTrue(runCatching { store.update { it } }.isFailure)
        assertEquals("{invalid", file.readText())
    }

    @Test
    fun failedTransformDoesNotOverwriteSnapshot() = runBlocking {
        val file = File(directory.root, "profiles.json")
        val store = FileHouseholdProfileStore(file)
        HouseholdProfileService(store) { "one" }.create("One")
        val bytes = file.readBytes().toList()
        assertTrue(runCatching { store.update { error("refuse") } }.isFailure)
        assertEquals(bytes, file.readBytes().toList())
    }

    @Test
    fun invalidUtf8InsideOtherwiseValidProfileIsPreserved() = runBlocking {
        val file = File(directory.root, "profiles.json")
        val store = FileHouseholdProfileStore(file)
        HouseholdProfileService(store) { "one" }.create("ZZZZ")
        val bytes = file.readBytes()
        val offset = String(bytes, Charsets.UTF_8).indexOf("ZZZZ")
        assertTrue(offset >= 0)
        bytes[offset] = 0xc0.toByte()
        file.writeBytes(bytes)
        assertTrue(runCatching { store.read() }.isFailure)
        assertTrue(runCatching { store.update { HouseholdProfiles() } }.isFailure)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test
    fun oversizedExistingSnapshotIsNotReplaced() = runBlocking {
        val file = File(directory.root, "profiles.json")
        RandomAccessFile(file, "rw").use { it.setLength(FileHouseholdProfileStore.MAX_BYTES.toLong() + 1) }
        val store = FileHouseholdProfileStore(file)
        assertTrue(runCatching { store.read() }.isFailure)
        assertTrue(runCatching { store.update { HouseholdProfiles() } }.isFailure)
        assertEquals(FileHouseholdProfileStore.MAX_BYTES.toLong() + 1, file.length())
    }

    @Test
    fun symlinkAndDirectoryAreNotAcceptedAsEmptyOrWritableSnapshots() = runBlocking {
        val original = File(directory.root, "original.json")
        HouseholdProfileService(FileHouseholdProfileStore(original)) { "one" }.create("One")
        val bytes = original.readBytes()
        val link = File(directory.root, "link.json")
        Files.createSymbolicLink(link.toPath(), original.toPath())
        for (path in listOf(link, directory.newFolder("not-file"))) {
            val store = FileHouseholdProfileStore(path)
            assertTrue(runCatching { store.read() }.isFailure)
            assertTrue(runCatching { store.update { HouseholdProfiles() } }.isFailure)
        }
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertArrayEquals(bytes, original.readBytes())
    }

    @Test
    fun deepUnknownJsonIsRejectedButQuotedBracesRoundTrip() = runBlocking {
        val file = File(directory.root, "profiles.json")
        val store = FileHouseholdProfileStore(file)
        val invalid = "{\"unknown\":" + "[".repeat(33) + "0" + "]".repeat(33) + "}"
        file.writeText(invalid)
        assertTrue(runCatching { store.update { HouseholdProfiles() } }.isFailure)
        assertEquals(invalid, file.readText())
        val validFile = File(directory.root, "valid.json")
        val validStore = FileHouseholdProfileStore(validFile)
        HouseholdProfileService(validStore) { "one" }.create("{[\"İstanbul\"]}")
        assertEquals(validStore.read(), FileHouseholdProfileStore(validFile).read())
    }

    @Test
    fun oversizedWritePreservesPreviousBytes() = runBlocking {
        val file = File(directory.root, "profiles.json")
        val store = FileHouseholdProfileStore(file)
        HouseholdProfileService(store) { "one" }.create("One")
        val old = file.readBytes()
        // IDs are unbounded in the legacy domain contract; exercise the file
        // limit without changing that contract or allocating millions of rows.
        val id = "a".repeat(FileHouseholdProfileStore.MAX_BYTES / 2 + 1)
        val oversized = HouseholdProfiles(profiles = listOf(HouseholdProfile(id, "Large")), activeId = id)
        assertTrue(runCatching { store.update { oversized } }.isFailure)
        assertArrayEquals(old, file.readBytes())
        assertEquals("One", store.read().profiles.single().name)
    }

    @Test
    fun unchangedExistingSnapshotKeepsBytesAndModificationTime() = runBlocking {
        val file = File(directory.root, "profiles.json")
        val store = FileHouseholdProfileStore(file)
        HouseholdProfileService(store) { "one" }.create("One")
        val before = store.read()
        // Noncanonical whitespace is valid and must survive an unchanged update.
        file.appendText("\n")
        val bytes = file.readBytes()
        Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(1234567890000L))
        val stamp = Files.getLastModifiedTime(file.toPath())
        assertEquals(before, store.update { it.copy(profiles = it.profiles.toList()) })
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(stamp, Files.getLastModifiedTime(file.toPath()))
    }

    @Test
    fun firstEmptyUpdateStillCreatesSnapshot() = runBlocking {
        val file = File(directory.root, "profiles.json")
        val store = FileHouseholdProfileStore(file)
        assertTrue(!file.exists())
        assertEquals(HouseholdProfiles(), store.update { it })
        assertTrue(file.isFile)
        assertEquals(HouseholdProfiles(), store.read())
    }

    @Test
    fun identicalPlaybackCheckpointSkipsRewriteButChangedPositionPersists() = runBlocking {
        val file = File(directory.root, "profiles.json")
        val store = FileHouseholdProfileStore(file)
        val service = HouseholdProfileService(store) { "one" }
        val media = HouseholdMediaKey("local-document", "hash")
        service.create("One")
        service.recordPlayback("one", media, 1234, false, "Movie.mp4")
        service.setFavorite("one", media, true)
        service.setReopenAllowed("one", media, true)
        val before = store.read()
        val bytes = file.readBytes()
        Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(1234567890000L))
        val stamp = Files.getLastModifiedTime(file.toPath())
        repeat(3) { service.recordPlayback("one", media, 1234, false, "Movie.mp4") }
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(stamp, Files.getLastModifiedTime(file.toPath()))
        assertEquals(before, store.read())
        service.recordPlayback("one", media, 2345, false, "Movie.mp4")
        val reopened = FileHouseholdProfileStore(file).read().viewing.single()
        assertEquals(2345L, reopened.positionMs)
        assertTrue(reopened.favorite)
        assertTrue(reopened.reopenAllowed)
        assertEquals("Movie.mp4", reopened.displayTitle)
        assertTrue(!bytes.contentEquals(file.readBytes()))
    }
}
