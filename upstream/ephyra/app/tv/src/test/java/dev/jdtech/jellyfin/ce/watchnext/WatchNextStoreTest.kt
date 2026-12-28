package dev.jdtech.jellyfin.ce.watchnext

import android.app.Application
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class WatchNextStoreTest {
    @Test
    fun `newer dismissal of a previously dismissed item survives stale plan removal`() {
        val store = WatchNextStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.programs = mapOf("a" to 1L)
        store.dismiss(1, 100L)
        val before = store.dismissed
        val plan = planWatchNext(
            listOf(WatchNextEntry("a", WatchNextKind.CONTINUE, WatchNextItemType.MOVIE,
                "Fixture", positionMs = 200L)),
            emptyList(), before, 1_000L,
        )
        assertEquals(emptyMap(), plan.dismissed)
        store.dismiss(1, 200L)
        store.updateDismissed(before, plan.dismissed)
        assertEquals(mapOf("a" to 200L), store.dismissed)
    }

    @Test
    fun `launcher dismissal takes precedence over planned hidden row position`() {
        val store = WatchNextStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.programs = mapOf("a" to 1L)
        val before = store.dismissed
        val item = WatchNextEntry("a", WatchNextKind.CONTINUE, WatchNextItemType.MOVIE,
            "Fixture", positionMs = 100L)
        val plan = planWatchNext(listOf(item), listOf(PublishedProgram(1, "a", false, item)),
            before, 1_000L)
        assertEquals(mapOf("a" to 100L), plan.dismissed)
        store.dismiss(1, 200L)
        store.updateDismissed(before, plan.dismissed)
        assertEquals(mapOf("a" to 200L), store.dismissed)
    }

    @Test
    fun `unchanged entries follow plan and unrelated new dismissals survive`() {
        val store = WatchNextStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.programs = mapOf("old" to 1L, "unknown" to 2L, "new" to 3L)
        store.dismiss(1, 100L)
        store.dismiss(2, null)
        val before = store.dismissed
        store.dismiss(3, 300L)
        store.updateDismissed(before, mapOf("unknown" to 200L, "hidden" to 400L))
        assertEquals(mapOf("unknown" to 200L, "new" to 300L, "hidden" to 400L), store.dismissed)
    }
}
