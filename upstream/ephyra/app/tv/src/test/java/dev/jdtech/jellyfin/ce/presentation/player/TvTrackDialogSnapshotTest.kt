package dev.jdtech.jellyfin.ce.presentation.player

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class TvTrackDialogSnapshotTest {
    @Test
    fun `only current displayed row can be selected`() {
        val snapshot = TvTrackDialogSnapshot("movie", 7)
        assertTrue(snapshot.canSelect("movie", 7, 0, 2))
        assertTrue(snapshot.canSelect("movie", 7, 1, 2))
        assertFalse(snapshot.canSelect("movie", 7, -1, 2))
        assertFalse(snapshot.canSelect("movie", 7, 2, 2))
        assertFalse(snapshot.canSelect("movie", 7, 0, 0))
    }

    @Test
    fun `new item rejects old displayed index even at the same revision`() {
        val snapshot = TvTrackDialogSnapshot("movie", 7)
        assertFalse(snapshot.canSelect("episode", 7, 0, 2))
        assertFalse(snapshot.canSelect(null, 7, 0, 2))
        assertFalse(TvTrackDialogSnapshot(null, 7).canSelect(null, 7, 0, 2))
    }

    @Test
    fun `new track revision rejects old rows even on the same item`() {
        val old = TvTrackDialogSnapshot("movie", 7)
        assertFalse(old.canSelect("movie", 8, 0, 2))
        val fresh = TvTrackDialogSnapshot("movie", 8)
        assertTrue(fresh.canSelect("movie", 8, 0, 2))
        assertFalse(fresh.canSelect("movie", 9, 0, 2))
    }
}
