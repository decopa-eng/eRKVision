package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.log.port.AppLog
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.playback.model.SeriesTrackPreference
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import dev.jdtech.jellyfin.domain.playback.rule.TrackCandidate
import dev.jdtech.jellyfin.testing.FakeCurrentAccount
import dev.jdtech.jellyfin.testing.FakeSeriesTrackPreferences
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * #970 (step 16): the order in which the player resets the track selection, reads the saved choice
 * and applies it, and what a track picked by hand is remembered as (#296, #580, #596). The player
 * itself carries out each result on media3's track selection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrackPreferencesTest {
    private val store = FakeSeriesTrackPreferences()
    private val account = FakeCurrentAccount()
    private val series = id()
    private val episode = TrackedItem(id(), series)
    private val nextEpisode = TrackedItem(id(), series)
    private val movie = TrackedItem(id(), null)

    private val dutch = TrackCandidate("dut", "Nederlands")
    private val english = TrackCandidate("eng", "English")
    private val nameless = TrackCandidate(null, null)

    /**
     * The player's scope as a scope of the test's scheduler, so [advanceUntilIdle] runs its saves
     * and reads; a read left waiting at the end does not fail the test.
     */
    private fun TestScope.preferences(port: SeriesTrackPreferences = store): TrackPreferences {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return TrackPreferences(
            port,
            account,
            CoroutineScope(SupervisorJob() + dispatcher),
            dispatcher,
            AppLog.NONE,
        )
    }

    private fun saved(kind: TrackKind, language: String?, title: String?, position: Int?) =
        SeriesTrackPreference(
            account.getUserId(),
            series,
            kind.storedType,
            disabled = false,
            language = language,
            title = title,
            positionInLanguage = position,
        )

    // The order of reset, read and apply when an item's tracks change.

    @Test
    fun `an item without a series and without picks is only reset`() = runTest {
        val choice = preferences().onTracks(movie.itemId.toString(), 2, movie)

        assertSame(TracksChoice.Reset, choice)
        assertEquals(emptyList(), store.calls, message = "a movie has nothing saved to read")
    }

    @Test
    fun `an item the player has no item for is only reset`() = runTest {
        assertSame(TracksChoice.Reset, preferences().onTracks("unknown", 2, null))
    }

    @Test
    fun `a series without a signed-in user is only reset and reads nothing`() = runTest {
        account.user = null

        val choice = preferences().onTracks(episode.itemId.toString(), 2, episode)

        assertSame(TracksChoice.Reset, choice)
        assertEquals(emptyList(), store.calls)
    }

    @Test
    fun `the series' choice read ahead is applied with the reset in one selection`() = runTest {
        store.rows += saved(TrackKind.AUDIO, "nld", "Nederlands", 0)
        val preferences = preferences()
        preferences.readAhead(series)
        advanceUntilIdle()

        val choice = preferences.onTracks(episode.itemId.toString(), 2, episode)

        assertIs<TracksChoice.Apply>(choice)
        assertTrue(choice.ready, "read while the item buffered")
        assertEquals(
            listOf(TrackPick(TrackKind.AUDIO, StoredChoice("nld", "Nederlands", 0))),
            choice.picks(),
        )
        assertEquals(listOf("read $series"), store.calls, message = "read once")
    }

    @Test
    fun `a choice still being read is applied after the reset, once it is read`() = runTest {
        store.rows += saved(TrackKind.SUBTITLE, "eng", null, 0)
        store.readGate = CompletableDeferred()
        val preferences = preferences()

        val choice = preferences.onTracks(episode.itemId.toString(), 2, episode)

        assertIs<TracksChoice.Apply>(choice)
        assertFalse(choice.ready, "the reset goes in first")
        val picks = async { choice.picks() }
        advanceUntilIdle()
        assertFalse(picks.isCompleted, "the picks wait for the read")
        store.readGate!!.complete(Unit)
        assertEquals(
            listOf(TrackPick(TrackKind.SUBTITLE, StoredChoice("eng", null, 0))),
            picks.await(),
        )
    }

    @Test
    fun `the series' choice is read once and kept for its next items`() = runTest {
        val preferences = preferences()
        preferences.readAhead(series)
        advanceUntilIdle()

        preferences.onTracks(episode.itemId.toString(), 2, episode)
        preferences.onTracks(nextEpisode.itemId.toString(), 2, nextEpisode)
        preferences.readAhead(series)
        advanceUntilIdle()

        assertEquals(listOf("read $series"), store.calls)
    }

    @Test
    fun `another series is read on its own`() = runTest {
        val preferences = preferences()
        preferences.readAhead(series)
        val other = TrackedItem(id(), id())

        preferences.onTracks(other.itemId.toString(), 2, other)
        advanceUntilIdle()

        assertEquals(listOf("read $series", "read ${other.seriesId}"), store.calls)
    }

    @Test
    fun `a read that fails gives no choice, as if none was saved`() = runTest {
        store.failReads = true
        val preferences = preferences()

        val choice = preferences.onTracks(episode.itemId.toString(), 2, episode)

        assertIs<TracksChoice.Apply>(choice)
        assertEquals(emptyList(), choice.picks())
    }

    @Test
    fun `a series with nothing saved applies no pick after the reset`() = runTest {
        val choice = preferences().onTracks(episode.itemId.toString(), 2, episode)

        assertIs<TracksChoice.Apply>(choice)
        assertEquals(emptyList(), choice.picks())
    }

    // CE (#1215): the item's own audio language, with "Original language" as the preference.

    @Test
    fun `an item with a start language starts in it when nothing was picked`() = runTest {
        val japanese = movie.copy(audioLanguage = "jpn")

        val choice = preferences().onTracks(japanese.itemId.toString(), 2, japanese)

        assertIs<TracksChoice.Apply>(choice)
        assertTrue(choice.ready)
        assertEquals(
            listOf(TrackPick(TrackKind.AUDIO, StoredChoice("jpn", null, null))),
            choice.picks(),
        )
    }

    @Test
    fun `the series' audio choice wins over the start language`() = runTest {
        store.rows += saved(TrackKind.AUDIO, "nld", "Nederlands", 0)
        val japanese = episode.copy(audioLanguage = "jpn")

        val choice = preferences().onTracks(japanese.itemId.toString(), 2, japanese)

        assertIs<TracksChoice.Apply>(choice)
        assertEquals(
            listOf(TrackPick(TrackKind.AUDIO, StoredChoice("nld", "Nederlands", 0))),
            choice.picks(),
        )
    }

    @Test
    fun `a series' subtitle choice keeps the start language for audio`() = runTest {
        store.rows += saved(TrackKind.SUBTITLE, "eng", "English", 0)
        val japanese = episode.copy(audioLanguage = "jpn")

        val choice = preferences().onTracks(japanese.itemId.toString(), 2, japanese)

        assertIs<TracksChoice.Apply>(choice)
        assertEquals(
            listOf(
                TrackPick(TrackKind.SUBTITLE, StoredChoice("eng", "English", 0)),
                TrackPick(TrackKind.AUDIO, StoredChoice("jpn", null, null)),
            ),
            choice.picks(),
        )
    }

    @Test
    fun `an audio track picked while the series' choice is read keeps the start language out`() =
        runTest {
            store.readGate = CompletableDeferred()
            val japanese = episode.copy(audioLanguage = "jpn")
            val preferences = preferences()

            val choice = preferences.onTracks(japanese.itemId.toString(), 2, japanese)
            assertIs<TracksChoice.Apply>(choice)
            assertFalse(choice.ready)
            preferences.remember(japanese, TrackKind.AUDIO, listOf(dutch, english), 1)
            val picks = async { choice.picks() }
            store.readGate!!.complete(Unit)
            advanceUntilIdle()

            assertEquals(emptyList(), picks.await(), "the pick by hand was applied already")
        }

    @Test
    fun `audio turned off while the series' choice is read keeps the start language out`() =
        runTest {
            store.readGate = CompletableDeferred()
            val japanese = episode.copy(audioLanguage = "jpn")
            val preferences = preferences()

            val choice = preferences.onTracks(japanese.itemId.toString(), 2, japanese)
            assertIs<TracksChoice.Apply>(choice)
            preferences.remember(japanese, TrackKind.AUDIO, listOf(dutch, english), -1)
            val picks = async { choice.picks() }
            store.readGate!!.complete(Unit)
            advanceUntilIdle()

            assertEquals(emptyList(), picks.await())
        }

    @Test
    fun `a saved audio choice read after a pick by hand is not applied over it`() = runTest {
        store.rows += saved(TrackKind.AUDIO, "nld", "Nederlands", 0)
        store.rows += saved(TrackKind.SUBTITLE, "eng", "English", 0)
        store.readGate = CompletableDeferred()
        val preferences = preferences()

        val choice = preferences.onTracks(episode.itemId.toString(), 2, episode)
        assertIs<TracksChoice.Apply>(choice)
        preferences.remember(episode, TrackKind.AUDIO, listOf(dutch, english), 1)
        val picks = async { choice.picks() }
        store.readGate!!.complete(Unit)
        advanceUntilIdle()

        assertEquals(
            listOf(TrackPick(TrackKind.SUBTITLE, StoredChoice("eng", "English", 0))),
            picks.await(),
            "the subtitle choice still applies",
        )
    }

    @Test
    fun `an audio track picked in a movie wins over the start language`() = runTest {
        val japanese = movie.copy(audioLanguage = "jpn")
        val preferences = preferences()
        preferences.remember(japanese, TrackKind.AUDIO, listOf(dutch, english), 1)

        val choice = preferences.onTracks(japanese.itemId.toString(), 2, japanese)

        assertIs<TracksChoice.Apply>(choice)
        assertEquals(
            listOf(TrackPick(TrackKind.AUDIO, StoredChoice("eng", "English", 0))),
            choice.picks(),
        )
    }

    @Test
    fun `the same tracks of an item get their choice once`() = runTest {
        val preferences = preferences()
        val id = movie.itemId.toString()

        assertSame(TracksChoice.Reset, preferences.onTracks(id, 2, movie))
        assertNull(preferences.onTracks(id, 2, movie))
    }

    @Test
    fun `an item that gets more tracks gets its choice again`() = runTest {
        // mpv: the stream's own tracks first, the subtitle files after them (#596).
        val preferences = preferences()
        val id = movie.itemId.toString()
        preferences.onTracks(id, 2, movie)

        assertSame(TracksChoice.Reset, preferences.onTracks(id, 4, movie))
    }

    @Test
    fun `new streams for the queue get their choice again`() = runTest {
        // A quality or audio switch reloads the queue with the same tracks.
        val preferences = preferences()
        val id = movie.itemId.toString()
        preferences.onTracks(id, 2, movie)

        preferences.tracksReplaced()

        assertSame(TracksChoice.Reset, preferences.onTracks(id, 2, movie))
    }

    // A pick made by hand.

    @Test
    fun `a pick in a movie is kept for the open player and applied at once`() = runTest {
        val preferences = preferences()
        preferences.remember(movie, TrackKind.AUDIO, listOf(english, dutch), 1)
        preferences.remember(movie, TrackKind.SUBTITLE, listOf(english), -1)

        val choice = preferences.onTracks(movie.itemId.toString(), 3, movie)

        assertIs<TracksChoice.Apply>(choice)
        assertTrue(choice.ready)
        assertEquals(
            listOf(
                TrackPick(TrackKind.AUDIO, StoredChoice("nld", "Nederlands", 0)),
                TrackPick(TrackKind.SUBTITLE, null),
            ),
            choice.picks(),
        )
        assertEquals(emptyList(), store.calls, message = "nothing saved for a movie")
    }

    @Test
    fun `a nameless track picked in a movie forgets the earlier pick of its kind`() = runTest {
        val preferences = preferences()
        preferences.remember(movie, TrackKind.AUDIO, listOf(english, nameless), 0)
        preferences.remember(movie, TrackKind.AUDIO, listOf(english, nameless), 1)

        assertSame(TracksChoice.Reset, preferences.onTracks(movie.itemId.toString(), 2, movie))
    }

    @Test
    fun `picks in a movie belong to that item`() = runTest {
        val preferences = preferences()
        preferences.remember(movie, TrackKind.AUDIO, listOf(english, dutch), 1)
        val other = TrackedItem(id(), null)

        assertSame(TracksChoice.Reset, preferences.onTracks(other.itemId.toString(), 2, other))
    }

    @Test
    fun `audio switched off is never remembered`() = runTest {
        val preferences = preferences()
        preferences.remember(movie, TrackKind.AUDIO, listOf(english), -1)
        preferences.remember(episode, TrackKind.AUDIO, listOf(english), -1)
        advanceUntilIdle()

        assertSame(TracksChoice.Reset, preferences.onTracks(movie.itemId.toString(), 2, movie))
        assertEquals(emptyList(), store.calls)
    }

    @Test
    fun `a pick in a series is saved, read back, and applied to the next episode`() = runTest {
        val preferences = preferences()
        preferences.readAhead(series)
        advanceUntilIdle()

        preferences.remember(episode, TrackKind.AUDIO, listOf(english, dutch), 1)
        val choice = preferences.onTracks(nextEpisode.itemId.toString(), 2, nextEpisode)
        assertIs<TracksChoice.Apply>(choice)
        assertFalse(choice.ready, "the write is not done yet")
        advanceUntilIdle()

        assertEquals(
            listOf("read $series", "save $series ${TrackKind.AUDIO.storedType}", "read $series"),
            store.calls,
        )
        assertEquals(
            listOf(TrackPick(TrackKind.AUDIO, StoredChoice("nld", "Nederlands", 0))),
            choice.picks(),
        )
        assertEquals(account.getUserId(), store.rows.single().userId)
    }

    @Test
    fun `subtitles switched off in a series are saved as off`() = runTest {
        val preferences = preferences()

        preferences.remember(episode, TrackKind.SUBTITLE, listOf(english), -1)
        advanceUntilIdle()

        val row = store.rows.single()
        assertEquals(TrackKind.SUBTITLE.storedType, row.trackType)
        assertTrue(row.disabled)
        assertNull(row.language)
        val choice = preferences.onTracks(nextEpisode.itemId.toString(), 2, nextEpisode)
        assertIs<TracksChoice.Apply>(choice)
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, null)), choice.picks())
    }

    @Test
    fun `a nameless track picked in a series is not saved`() = runTest {
        val preferences = preferences()

        preferences.remember(episode, TrackKind.AUDIO, listOf(english, nameless), 1)
        advanceUntilIdle()

        assertEquals(emptyList(), store.calls)
    }

    @Test
    fun `without a signed-in user a pick in a series is not saved`() = runTest {
        account.user = null
        val preferences = preferences()

        preferences.remember(episode, TrackKind.AUDIO, listOf(english, dutch), 1)
        advanceUntilIdle()

        assertEquals(emptyList(), store.calls)
    }

    @Test
    fun `a save that fails still reads the series' choice back`() = runTest {
        store.rows += saved(TrackKind.AUDIO, "eng", "English", 0)
        store.failSaves = true
        val preferences = preferences()

        preferences.remember(episode, TrackKind.AUDIO, listOf(english, dutch), 1)
        val choice = preferences.onTracks(nextEpisode.itemId.toString(), 2, nextEpisode)
        assertIs<TracksChoice.Apply>(choice)

        assertEquals(
            listOf(TrackPick(TrackKind.AUDIO, StoredChoice("eng", "English", 0))),
            choice.picks(),
        )
    }

    @Test
    fun `a switch in a series waits until the pick is written and read back`() = runTest {
        val preferences = preferences()
        preferences.remember(episode, TrackKind.AUDIO, listOf(english, dutch), 1)

        val waited = async {
            preferences.awaitSaved(episode)
            store.calls.toList()
        }

        assertEquals(
            listOf("save $series ${TrackKind.AUDIO.storedType}", "read $series"),
            waited.await(),
        )
    }

    @Test
    fun `a switch in a movie has nothing to wait for`() = runTest {
        store.readGate = CompletableDeferred()
        val preferences = preferences()
        preferences.readAhead(series)

        preferences.awaitSaved(movie)
    }

    // What the picks select among an item's tracks.

    @Test
    fun `a pick selects the track its choice matches`() {
        val selections =
            trackSelections(listOf(TrackPick(TrackKind.AUDIO, StoredChoice("nl", null, 0)))) {
                listOf(english, dutch)
            }

        assertEquals(listOf(TrackSelection.Select(TrackKind.AUDIO, 1)), selections)
    }

    @Test
    fun `a pick of no track turns subtitles off and leaves audio alone`() {
        val asked = mutableListOf<TrackKind>()
        val selections =
            trackSelections(
                listOf(TrackPick(TrackKind.AUDIO, null), TrackPick(TrackKind.SUBTITLE, null)),
            ) {
                asked += it
                listOf(english)
            }

        assertEquals(listOf(TrackSelection.Off(TrackKind.SUBTITLE)), selections)
        assertEquals(emptyList(), asked, message = "no tracks are needed to turn a type off")
    }

    @Test
    fun `a pick that matches no track is left out, and the others keep their order`() {
        val picks =
            listOf(
                TrackPick(TrackKind.SUBTITLE, StoredChoice("eng", null, 0)),
                TrackPick(TrackKind.AUDIO, StoredChoice("jpn", null, 0)),
                TrackPick(TrackKind.AUDIO, StoredChoice("dut", "Nederlands", 0)),
            )
        val tracks =
            mapOf(TrackKind.AUDIO to listOf(english, dutch), TrackKind.SUBTITLE to listOf(english))

        val selections = trackSelections(picks) { tracks.getValue(it) }

        assertEquals(
            listOf(
                TrackSelection.Select(TrackKind.SUBTITLE, 0),
                TrackSelection.Select(TrackKind.AUDIO, 1),
            ),
            selections,
        )
    }

    @Test
    fun `a late saved subtitle cannot replace a manual Turkish selection`() = runTest {
        store.rows += saved(TrackKind.SUBTITLE, "eng", "English", 0)
        store.rows += saved(TrackKind.AUDIO, "nld", "Nederlands", 0)
        store.readGate = CompletableDeferred()
        val preferences = preferences()
        val choice = assertIs<TracksChoice.Apply>(preferences.onTracks(episode.itemId.toString(), 3, episode))
        preferences.remember(episode, TrackKind.SUBTITLE, listOf(english, TrackCandidate("tur", "Türkçe")), 1)
        val picks = async { choice.picks() }
        store.readGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(TrackPick(TrackKind.AUDIO, StoredChoice("nld", "Nederlands", 0))), picks.await())
    }

    @Test
    fun `late saved subtitle cannot undo None and later episodes retain None`() = runTest {
        store.rows += saved(TrackKind.SUBTITLE, "tur", null, 0)
        store.readGate = CompletableDeferred()
        val preferences = preferences()
        val choice = assertIs<TracksChoice.Apply>(preferences.onTracks(episode.itemId.toString(), 2, episode))
        preferences.remember(episode, TrackKind.SUBTITLE, listOf(english), -1)
        val picks = async { choice.picks() }
        store.readGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList(), picks.await())
        val next = assertIs<TracksChoice.Apply>(preferences.onTracks(nextEpisode.itemId.toString(), 2, nextEpisode))
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, null)), next.picks())
    }

    @Test
    fun `device subtitle protects current manual choice without saving it to the series`() = runTest {
        store.rows += saved(TrackKind.SUBTITLE, "tur", null, 0)
        store.readGate = CompletableDeferred()
        val preferences = preferences()
        val choice = assertIs<TracksChoice.Apply>(preferences.onTracks(episode.itemId.toString(), 2, episode))
        preferences.deviceSubtitlePicked()
        val picks = async { choice.picks() }
        store.readGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList(), picks.await())
        assertEquals(listOf("read $series"), store.calls)
        val next = assertIs<TracksChoice.Apply>(preferences.onTracks(nextEpisode.itemId.toString(), 2, nextEpisode))
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, StoredChoice("tur", null, 0))), next.picks())
    }

    @Test
    fun `leaving and returning before tracks arrive retires the older pending decision`() = runTest {
        store.rows += saved(TrackKind.SUBTITLE, "tur", null, 0)
        store.readGate = CompletableDeferred()
        val preferences = preferences()
        val mediaId = episode.itemId.toString()
        val old = assertIs<TracksChoice.Apply>(preferences.onTracks(mediaId, 2, episode))
        val oldPicks = async { old.picks() }
        preferences.onItemTransition(nextEpisode.itemId.toString())
        preferences.onItemTransition(mediaId)
        val fresh = assertIs<TracksChoice.Apply>(preferences.onTracks(mediaId, 2, episode))
        assertFalse(old.isCurrent)
        assertTrue(fresh.isCurrent)
        store.readGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList(), oldPicks.await())
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, StoredChoice("tur", null, 0))), fresh.picks())
    }

    @Test
    fun `a newer track set or same-item stream replacement retires the previous decision`() = runTest {
        val preferences = preferences()
        val mediaId = episode.itemId.toString()
        val old = assertIs<TracksChoice.Apply>(preferences.onTracks(mediaId, 2, episode))
        preferences.onItemTransition(mediaId)
        assertTrue(old.isCurrent, "same-ID transition alone does not retire")
        val newer = assertIs<TracksChoice.Apply>(preferences.onTracks(mediaId, 3, episode))
        assertFalse(old.isCurrent)
        assertTrue(newer.isCurrent)
        preferences.tracksReplaced()
        assertFalse(newer.isCurrent)
        assertEquals(emptyList(), newer.picks())
    }

    @Test
    fun `rapid same-series picks persist in selection order across a series switch`() = runTest {
        val firstWrite = CompletableDeferred<Unit>()
        val started = mutableListOf<SeriesTrackPreference>()
        val port = object : SeriesTrackPreferences by store {
            override suspend fun saveSeriesTrackPreference(preference: SeriesTrackPreference) {
                started += preference
                if (started.size == 1) firstWrite.await()
                store.saveSeriesTrackPreference(preference)
            }
        }
        val preferences = preferences(port)
        preferences.remember(episode, TrackKind.SUBTITLE, listOf(english), 0)
        advanceUntilIdle()
        assertEquals(1, started.size)
        preferences.remember(episode, TrackKind.SUBTITLE, listOf(english), -1)
        val other = TrackedItem(id(), id())
        preferences.onTracks(other.itemId.toString(), 2, other)
        val next = assertIs<TracksChoice.Apply>(preferences.onTracks(nextEpisode.itemId.toString(), 2, nextEpisode))
        val waited = async { preferences.awaitSaved(nextEpisode) }
        advanceUntilIdle()
        assertEquals(1, started.size, "newer write must not pass the suspended first write")
        assertFalse(next.ready)
        assertFalse(waited.isCompleted)
        firstWrite.complete(Unit)
        advanceUntilIdle()
        waited.await()
        assertEquals(listOf(false, true), started.map { it.disabled })
        assertTrue(store.rows.single().disabled)
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, null)), next.picks())
        // Completed writes must not become a permanent cache across a later series switch.
        preferences.onTracks(other.itemId.toString(), 2, other)
        advanceUntilIdle()
        store.rows.clear()
        store.rows += saved(TrackKind.SUBTITLE, "eng", null, 0)
        val reloaded = assertIs<TracksChoice.Apply>(preferences.onTracks(episode.itemId.toString(), 2, episode))
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, StoredChoice("eng", null, 0))), reloaded.picks())
    }

    @Test
    fun `queued preferences do not start a save after the account changes`() = runTest {
        val firstWrite = CompletableDeferred<Unit>()
        val started = mutableListOf<SeriesTrackPreference>()
        val port = object : SeriesTrackPreferences by store {
            override suspend fun saveSeriesTrackPreference(preference: SeriesTrackPreference) {
                started += preference
                firstWrite.await()
                store.saveSeriesTrackPreference(preference)
            }
        }
        val preferences = preferences(port)
        preferences.remember(episode, TrackKind.SUBTITLE, listOf(english), 0)
        advanceUntilIdle()
        preferences.remember(episode, TrackKind.SUBTITLE, listOf(english), -1)
        account.user = null
        firstWrite.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, started.size)
        assertFalse(store.rows.single().disabled)
    }

    @Test
    fun `account change reloads same item instead of reusing previous account choices`() = runTest {
        val oldUser = account.getUserId()
        store.rows += saved(TrackKind.SUBTITLE, "tur", null, 0)
        val preferences = preferences()
        val first = assertIs<TracksChoice.Apply>(preferences.onTracks(episode.itemId.toString(), 2, episode))
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, StoredChoice("tur", null, 0))), first.picks())
        account.user = UUID.randomUUID().toString().toUserId()
        // Fake deliberately returns rows from both accounts, unlike the real scoped store.
        store.rows += saved(TrackKind.SUBTITLE, "eng", null, 0)
        assertFalse(first.isCurrent)
        val next = assertIs<TracksChoice.Apply>(preferences.onTracks(episode.itemId.toString(), 2, episode))
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, StoredChoice("eng", null, 0))), next.picks())
        assertEquals(listOf("read $series", "read $series"), store.calls)
        account.user = oldUser
        val returned = assertIs<TracksChoice.Apply>(preferences.onTracks(episode.itemId.toString(), 2, episode))
        assertEquals(listOf(TrackPick(TrackKind.SUBTITLE, StoredChoice("tur", null, 0))), returned.picks())
        assertFalse(next.isCurrent)
        assertFalse(first.isCurrent)
    }

    @Test
    fun `pending read cannot apply after account loss and movie picks are retired`() = runTest {
        store.rows += saved(TrackKind.SUBTITLE, "tur", null, 0)
        store.readGate = CompletableDeferred()
        val preferences = preferences()
        preferences.remember(movie, TrackKind.SUBTITLE, listOf(english), -1)
        val old = assertIs<TracksChoice.Apply>(preferences.onTracks(episode.itemId.toString(), 2, episode))
        val picks = async { old.picks() }
        advanceUntilIdle()
        account.user = null
        assertFalse(old.isCurrent)
        store.readGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList(), picks.await())
        assertSame(TracksChoice.Reset, preferences.onTracks(episode.itemId.toString(), 2, episode))
        assertSame(TracksChoice.Reset, preferences.onTracks(movie.itemId.toString(), 2, movie))
    }

    private fun id() = UUID.randomUUID().toString().toItemId()
}
