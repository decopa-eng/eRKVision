package dev.jdtech.jellyfin.utils.download

import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CompletedDownloadMoveTest {
    @TempDir lateinit var directory: Path

    @Test fun finalizesAndRollsBackWithoutChangingBytes() {
        val partial = directory.resolve("film.mkv.download").toFile()
        val final = directory.resolve("film.mkv").toFile()
        partial.writeText("complete media")
        assertTrue(moveCompletedDownload(partial, final))
        assertFalse(partial.exists())
        assertEquals("complete media", final.readText())
        assertTrue(moveCompletedDownload(final, partial))
        assertFalse(final.exists())
        assertEquals("complete media", partial.readText())
    }

    @Test fun neverOverwritesExistingFileOrDirectory() {
        val partial = directory.resolve("film.mkv.download").toFile().apply { writeText("new media") }
        val final = directory.resolve("film.mkv").toFile().apply { writeText("existing media") }
        assertFalse(moveCompletedDownload(partial, final))
        assertEquals("new media", partial.readText())
        assertEquals("existing media", final.readText())
        assertTrue(final.delete())
        assertTrue(final.mkdir())
        val child = final.resolve("keep").apply { writeText("keep") }
        assertFalse(moveCompletedDownload(partial, final))
        assertEquals("new media", partial.readText())
        assertEquals("keep", child.readText())
    }

    @Test fun rejectsEmptyMissingDirectoryAndCrossDirectorySource() {
        val partial = directory.resolve("film.mkv.download").toFile()
        val final = directory.resolve("film.mkv").toFile()
        assertFalse(moveCompletedDownload(partial, final))
        assertTrue(partial.createNewFile())
        assertFalse(moveCompletedDownload(partial, final))
        assertTrue(partial.delete())
        assertTrue(partial.mkdir())
        assertFalse(moveCompletedDownload(partial, final))
        assertTrue(partial.delete())
        partial.writeText("complete")
        val other = directory.resolve("other").toFile().apply { mkdir() }.resolve("film.mkv")
        assertFalse(moveCompletedDownload(partial, other))
        assertFalse(moveCompletedDownload(partial, partial))
        assertFalse(final.exists())
        assertFalse(other.exists())
        assertEquals("complete", partial.readText())
    }
}
