package dev.jdtech.jellyfin.domain.downloads.rule

import dev.jdtech.jellyfin.domain.catalog.model.ItemTrickplayInfo
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

/** CE (#849): how many sheets a download of an item's trickplay asks the server for. */
class TrickplaySheetCountTest {
    private fun count(
        thumbnails: Int, tileWidth: Int = 10, tileHeight: Int = 10,
        width: Int = 320, height: Int = 180, interval: Int = 10_000,
    ) =
        trickplaySheetCount(
            ItemTrickplayInfo(
                width = width,
                height = height,
                tileWidth = tileWidth,
                tileHeight = tileHeight,
                thumbnailCount = thumbnails,
                interval = interval,
                bandwidth = 0,
            ),
        )

    @Test
    fun `no thumbnails is no sheet`() {
        assertEquals(0, count(0))
        assertEquals(0, count(-1))
    }

    @Test
    fun `a partly filled last sheet is a sheet`() {
        assertEquals(1, count(1))
        assertEquals(1, count(99))
        assertEquals(2, count(101))
        assertEquals(3, count(250))
        assertEquals(4, count(31, tileWidth = 3, tileHeight = 3))
    }

    @Test
    fun `an exact multiple fills its last sheet`() {
        assertEquals(1, count(100))
        assertEquals(2, count(200))
        assertEquals(3, count(27, tileWidth = 3, tileHeight = 3))
        assertEquals(5, count(5, tileWidth = 1, tileHeight = 1))
    }

    @Test
    fun `invalid layout never requests a sheet`() {
        assertEquals(0, count(5, tileWidth = 0))
        assertEquals(0, count(5, tileHeight = -1))
        assertEquals(0, count(5, width = -1))
        assertEquals(0, count(5, height = 0))
        assertEquals(0, count(5, interval = 0))
        assertEquals(0, count(Int.MAX_VALUE, 65_536, 65_536, 1, 1))
        assertEquals(0, count(5, tileWidth = 2, width = Int.MAX_VALUE))
        assertEquals(0, count(5, tileHeight = 2, height = Int.MAX_VALUE))
    }

    @Test
    fun `maximum valid counts do not overflow`() {
        assertEquals(1, count(Int.MAX_VALUE, Int.MAX_VALUE, 1, 1, 1))
        assertEquals(Int.MAX_VALUE, count(Int.MAX_VALUE, 1, 1, 1, 1))
        assertEquals(1_073_741_824, count(Int.MAX_VALUE, 2, 1, 1, 1))
    }
}
