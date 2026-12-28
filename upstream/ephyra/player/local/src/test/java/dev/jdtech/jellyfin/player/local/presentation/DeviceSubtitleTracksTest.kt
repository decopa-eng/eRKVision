package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.C
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.player.local.DeviceSubtitleFiles
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitle
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleCopy
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleFailure
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleFormat
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * CE (#853): the device files of the phone player's items: which track is the item's subtitle, what
 * is remembered for the series, what the user hears when a file is not added, and which copies a
 * player deletes. The port and the player's text tracks are fakes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSubtitleTracksTest {
    private val movie = "00000000-0000-0000-0000-000000000001".toItemId()
    private val episode = "00000000-0000-0000-0000-000000000002".toItemId()

    private fun subtitle(name: String, hash: String) =
        DeviceSubtitle(name, "/cache/device-subtitles/$hash~.srt", hash, DeviceSubtitleFormat.SRT)

    private val dutch = subtitle("Movie.nl.srt", "0000000000000001")
    private val french = subtitle("Movie.fr.srt", "0000000000000002")

    /** The port: a copy per URI, which [pending] holds back until the test completes it. */
    private class FakeFiles : DeviceSubtitleFiles {
        val copies = mutableMapOf<String, DeviceSubtitleCopy>()
        val pending = mutableMapOf<String, CompletableDeferred<Unit>>()
        val copied = mutableListOf<String>()
        val legacyChoices = mutableListOf<Boolean>()
        var closeCalls = 0

        override suspend fun copy(uri: String, preferTurkishLegacy: Boolean): DeviceSubtitleCopy {
            copied += uri
            legacyChoices += preferTurkishLegacy
            pending[uri]?.await()
            return copies.getValue(uri)
        }

        override fun close() {
            closeCalls++
        }
    }

    /** The player's text tracks: the item's own, then the device files added to it. */
    private class FakeTracks(val labels: MutableList<String?>) : DeviceSubtitleTracks.TextTracks {
        var selected: Int? = null
        val selections = mutableListOf<Int>()

        override fun labels(): List<String?> = labels

        override fun isSelected(index: Int) = selected == index

        override fun select(index: Int) {
            selections += index
            selected = index
        }
    }

    private class Setup(scope: TestScope, files: FakeFiles = FakeFiles(), current: ItemId?) {
        val files = files
        val tracks = FakeTracks(mutableListOf("English", "External"))
        var currentItemId: ItemId? = current
        val added = mutableListOf<DeviceSubtitle>()
        val failures = mutableListOf<DeviceSubtitleFailure>()
        val deviceSubtitles =
            DeviceSubtitleTracks(
                files,
                tracks,
                scope,
                currentItemId = { currentItemId },
                // As the player does: the file is a new track at the end of the list.
                addToPlaying = {
                    added += it
                    tracks.labels += it.name
                },
                failed = { failures += it },
            )
    }

    private fun TestScope.setup(files: FakeFiles = FakeFiles(), current: ItemId? = movie) =
        Setup(this, files, current)

    private fun Setup.load(uri: String, subtitle: DeviceSubtitle, scope: TestScope) {
        files.copies[uri] = DeviceSubtitleCopy.Copied(subtitle)
        deviceSubtitles.load(uri)
        scope.runCurrent()
    }

    @Test
    fun `a new file becomes a track of the item and is selected`() = runTest {
        val s = setup()

        s.load("content://dutch", dutch, this)

        assertEquals(listOf(dutch), s.added)
        assertEquals(listOf(dutch), s.deviceSubtitles.of(movie))
        assertEquals(listOf(2), s.tracks.selections)
        assertEquals(dutch, s.deviceSubtitles.fileOfTrack(2))
        assertNull(s.deviceSubtitles.fileOfTrack(1))
        assertTrue(s.failures.isEmpty())
    }

    @Test
    fun `the same file again is the same track, selected again`() = runTest {
        val s = setup()
        s.load("content://dutch", dutch, this)
        s.tracks.selected = 0

        s.load("content://dutch-again", dutch.copy(name = "Copy of Movie.nl.srt"), this)

        assertEquals(listOf(dutch), s.added)
        assertEquals(listOf(2, 2), s.tracks.selections)
    }

    @Test
    fun `a pick of a device track is not remembered for the series`() = runTest {
        val s = setup()
        s.load("content://dutch", dutch, this)
        s.load("content://french", french, this)

        // A device track: not remembered, it is the item's subtitle now.
        assertTrue(s.deviceSubtitles.onPicked(C.TRACK_TYPE_TEXT, 2))
        // The item's own tracks, subtitles off, and other kinds of track are remembered.
        assertFalse(s.deviceSubtitles.onPicked(C.TRACK_TYPE_TEXT, 0))
        assertFalse(s.deviceSubtitles.onPicked(C.TRACK_TYPE_TEXT, -1))
        assertFalse(s.deviceSubtitles.onPicked(C.TRACK_TYPE_AUDIO, 3))
    }

    @Test
    fun `the device file is selected again after a reload or the series' choice`() = runTest {
        val s = setup()
        s.load("content://dutch", dutch, this)
        s.load("content://french", french, this)
        assertTrue(s.deviceSubtitles.onPicked(C.TRACK_TYPE_TEXT, 2))

        // The tracks are listed again and the series' choice selected the item's own track.
        s.tracks.selected = 0
        s.deviceSubtitles.onTracks()
        assertEquals(2, s.tracks.selected)

        // Still selected: nothing to do.
        val before = s.tracks.selections.size
        s.deviceSubtitles.onTracks()
        assertEquals(before, s.tracks.selections.size)
    }

    @Test
    fun `a pick of the item's own track ends the device file's hold`() = runTest {
        val s = setup()
        s.load("content://dutch", dutch, this)
        assertFalse(s.deviceSubtitles.onPicked(C.TRACK_TYPE_TEXT, 0))
        s.tracks.selected = 0

        s.deviceSubtitles.onTracks()

        assertEquals(0, s.tracks.selected)
    }

    @Test
    fun `a file read while the player moved on is not added, and the user hears so`() = runTest {
        val s = setup()
        s.files.pending["content://dutch"] = CompletableDeferred()
        s.files.copies["content://dutch"] = DeviceSubtitleCopy.Copied(dutch)
        s.deviceSubtitles.load("content://dutch")
        runCurrent()

        s.currentItemId = episode
        s.files.pending.getValue("content://dutch").complete(Unit)
        runCurrent()

        assertEquals(listOf(DeviceSubtitleFailure.UNREADABLE), s.failures)
        assertTrue(s.added.isEmpty())
        assertTrue(s.deviceSubtitles.of(movie).isEmpty())
        assertTrue(s.deviceSubtitles.of(episode).isEmpty())
        // The copy stays until the player closes.
        assertEquals(0, s.files.closeCalls)
        s.deviceSubtitles.close()
        assertEquals(1, s.files.closeCalls)
    }

    @Test
    fun `without an item a file is refused as unreadable, and not read`() = runTest {
        val s = setup(current = null)

        s.deviceSubtitles.load("content://dutch")
        runCurrent()

        assertEquals(listOf(DeviceSubtitleFailure.UNREADABLE), s.failures)
        assertTrue(s.files.copied.isEmpty())
    }

    @Test
    fun `a file that fails is reported with its reason`() = runTest {
        val s = setup()
        s.files.copies["content://notes"] =
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE)

        s.deviceSubtitles.load("content://notes")
        runCurrent()

        assertEquals(listOf(DeviceSubtitleFailure.NOT_SUBTITLE), s.failures)
        assertTrue(s.added.isEmpty())
    }

    @Test
    fun `close retires only its own session and is idempotent`() = runTest {
        val first = setup()
        first.load("content://dutch", dutch, this)
        val second = setup()
        second.load("content://same", dutch, this)
        first.deviceSubtitles.close()
        first.deviceSubtitles.close()
        assertEquals(1, first.files.closeCalls)
        assertEquals(0, second.files.closeCalls)
        assertEquals(listOf(dutch), second.deviceSubtitles.of(movie))
        second.deviceSubtitles.onTracks()
        assertEquals(2, second.tracks.selected)
    }

    @Test
    fun `late copy after close never attaches or reports failure`() = runTest {
        val s = setup()
        s.files.pending["content://dutch"] = CompletableDeferred()
        s.files.copies["content://dutch"] = DeviceSubtitleCopy.Copied(dutch)
        s.deviceSubtitles.load("content://dutch")
        runCurrent()
        s.deviceSubtitles.close()
        s.files.pending.getValue("content://dutch").complete(Unit)
        runCurrent()
        s.deviceSubtitles.load("content://again")
        runCurrent()
        assertEquals(listOf("content://dutch"), s.files.copied)
        assertTrue(s.added.isEmpty())
        assertTrue(s.failures.isEmpty())
        assertTrue(s.deviceSubtitles.of(movie).isEmpty())
        assertEquals(1, s.files.closeCalls)
    }

    @Test
    fun `copy from an item left and revisited cannot attach to the new visit`() = runTest {
        val s = setup()
        val uri = "content://dutch"
        s.files.pending[uri] = CompletableDeferred()
        s.files.copies[uri] = DeviceSubtitleCopy.Copied(dutch)
        s.deviceSubtitles.load(uri)
        runCurrent()

        s.currentItemId = episode
        s.deviceSubtitles.onItemTransition(episode)
        s.currentItemId = movie
        s.deviceSubtitles.onItemTransition(movie)
        s.files.pending.getValue(uri).complete(Unit)
        runCurrent()

        assertTrue(s.added.isEmpty())
        assertTrue(s.deviceSubtitles.of(movie).isEmpty())
        assertTrue(s.tracks.selections.isEmpty())
        assertEquals(listOf(DeviceSubtitleFailure.UNREADABLE), s.failures)
        s.load("content://fresh", french, this)
        assertEquals(listOf(french), s.added)
        assertEquals(listOf(french), s.deviceSubtitles.of(movie))
    }

    @Test
    fun `same item reload does not retire a pending copy`() = runTest {
        val s = setup()
        val uri = "content://dutch"
        s.files.pending[uri] = CompletableDeferred()
        s.files.copies[uri] = DeviceSubtitleCopy.Copied(dutch)
        s.deviceSubtitles.load(uri)
        runCurrent()

        s.deviceSubtitles.onItemTransition(movie)
        s.files.pending.getValue(uri).complete(Unit)
        runCurrent()

        assertEquals(listOf(dutch), s.added)
        assertEquals(listOf(dutch), s.deviceSubtitles.of(movie))
        assertTrue(s.failures.isEmpty())
    }

    @Test
    fun `picker reserves one request and consumes its result once`() = runTest {
        val s = setup()
        val uri = "content://dutch"
        s.files.copies[uri] = DeviceSubtitleCopy.Copied(dutch)
        assertTrue(s.deviceSubtitles.beginPicker())
        assertTrue(s.deviceSubtitles.pickerPending)
        assertFalse(s.deviceSubtitles.beginPicker())
        s.deviceSubtitles.finishPicker(uri)
        assertFalse(s.deviceSubtitles.pickerPending)
        s.deviceSubtitles.finishPicker(uri)
        runCurrent()
        assertEquals(listOf(uri), s.files.copied)
        assertEquals(listOf(dutch), s.added)
    }

    @Test
    fun `picker result after leaving and revisiting item is refused before copy`() = runTest {
        val s = setup()
        assertTrue(s.deviceSubtitles.beginPicker())
        s.currentItemId = episode
        s.deviceSubtitles.onItemTransition(episode)
        s.currentItemId = movie
        s.deviceSubtitles.onItemTransition(movie)
        assertFalse(s.deviceSubtitles.beginPicker())
        s.deviceSubtitles.finishPicker("content://stale")
        runCurrent()
        assertTrue(s.files.copied.isEmpty())
        assertEquals(listOf(DeviceSubtitleFailure.UNREADABLE), s.failures)
        assertTrue(s.deviceSubtitles.beginPicker())
        s.deviceSubtitles.finishPicker(null)
        assertFalse(s.deviceSubtitles.pickerPending)
        assertTrue(s.deviceSubtitles.beginPicker())
    }

    @Test
    fun `picker cannot start without item or attach after close`() = runTest {
        val s = setup(current = null)
        assertFalse(s.deviceSubtitles.beginPicker())
        s.currentItemId = movie
        assertTrue(s.deviceSubtitles.beginPicker())
        s.deviceSubtitles.close()
        assertFalse(s.deviceSubtitles.pickerPending)
        s.deviceSubtitles.finishPicker("content://stale")
        assertFalse(s.deviceSubtitles.beginPicker())
        runCurrent()
        assertTrue(s.files.copied.isEmpty())
        assertTrue(s.failures.isEmpty())
    }

    @Test
    fun `picker retains explicit Turkish fallback only for its own result`() = runTest {
        val s = setup()
        s.files.copies["content://old"] = DeviceSubtitleCopy.Copied(dutch)
        s.files.copies["content://normal"] = DeviceSubtitleCopy.Copied(french)
        assertTrue(s.deviceSubtitles.beginPicker(true))
        assertFalse(s.deviceSubtitles.beginPicker(false))
        s.deviceSubtitles.finishPicker(null)
        assertTrue(s.deviceSubtitles.beginPicker())
        s.deviceSubtitles.finishPicker("content://normal")
        assertTrue(s.deviceSubtitles.beginPicker(true))
        s.deviceSubtitles.finishPicker("content://old")
        runCurrent()
        assertEquals(listOf("content://normal", "content://old"), s.files.copied)
        assertEquals(listOf(false, true), s.files.legacyChoices)
    }
}
