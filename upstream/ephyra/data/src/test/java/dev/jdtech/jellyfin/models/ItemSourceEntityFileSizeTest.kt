package dev.jdtech.jellyfin.models

import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import java.nio.file.Path
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ItemSourceEntityFileSizeTest {
    @TempDir lateinit var root: Path

    private fun measured(path: String): Long =
        ItemSourceEntity(
            id = "source".toMediaSourceId(),
            itemId = "33333333-3333-3333-3333-333333333333".toItemId(),
            name = "Original",
            type = ItemSourceType.LOCAL,
            path = path,
        ).toItemSource(emptyList<MediaStreamEntity>()).size

    @Test fun finalNameRequiresReadableRegularNonemptyFile() {
        val valid = root.resolve("valid.mkv").toFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val empty = root.resolve("empty.mkv").toFile().apply { createNewFile() }
        val directory = root.resolve("directory.mkv").toFile().apply { mkdir() }
        assertEquals(3L, measured(valid.absolutePath))
        assertEquals(0L, measured(empty.absolutePath))
        assertEquals(0L, measured(directory.absolutePath))
        assertEquals(0L, measured(root.resolve("missing.mkv").toString()))
        assertEquals(0L, measured("relative.mkv"))
        assertEquals(0L, measured("https://fixture.invalid/video.mkv"))
        valid.delete()
        assertEquals(0L, measured(valid.absolutePath))
    }
}
