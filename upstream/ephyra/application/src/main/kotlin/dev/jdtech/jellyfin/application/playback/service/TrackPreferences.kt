package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.log.port.AppLog
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.application.server.port.CurrentAccount
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.playback.model.SeriesTrackPreference
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import dev.jdtech.jellyfin.domain.playback.rule.TrackCandidate
import dev.jdtech.jellyfin.domain.playback.rule.matchSeriesTrack
import dev.jdtech.jellyfin.domain.playback.rule.seriesTrackChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * The kinds of track a choice is kept for.
 *
 * @property storedType the number a saved choice has for it ([SeriesTrackPreference.trackType]):
 *   media3's `C.TRACK_TYPE_AUDIO` and `C.TRACK_TYPE_TEXT`, which the rows saved before #970 hold.
 */
enum class TrackKind(val storedType: Int) {
    AUDIO(1),
    SUBTITLE(3);

    companion object {
        /** The kind a saved choice of [storedType] is for, or null for a type no choice keeps. */
        fun ofStored(storedType: Int): TrackKind? = entries.firstOrNull {
            it.storedType == storedType
        }
    }
}

/**
 * A track picked by hand, to apply again when an item's stream is loaded: the track [choice]
 * describes, or, when it is null, the [kind] turned off.
 */
data class TrackPick(val kind: TrackKind, val choice: StoredChoice?)

/** A saved choice as a pick; null for a track type no choice keeps. */
internal fun SeriesTrackPreference.toTrackPick(): TrackPick? =
    TrackKind.ofStored(trackType)?.let {
        TrackPick(it, if (disabled) null else StoredChoice(language, title, positionInLanguage))
    }

/**
 * Names the tracks a choice was applied to: the item, and how many audio and subtitle tracks it
 * had. The choice is applied once per key, so again when the item gets more tracks: mpv lists an
 * item's subtitle files after the tracks of its stream.
 */
internal fun trackPreferenceKey(itemId: String, selectableTracks: Int): String =
    "$itemId:$selectableTracks"

/**
 * CE (#596): the tracks picked by hand in items without a series, such as a movie, for as long as
 * the player is open. A series has its saved choice ([SeriesTrackPreference]); a movie had nothing,
 * so it went back to its default tracks whenever its stream was loaded again: on a quality switch,
 * and on an audio switch while the server transcodes.
 */
internal class SessionTrackPicks {
    private val picks = HashMap<ItemId, MutableMap<TrackKind, TrackPick>>()

    /** Keeps [pick] for [itemId], in place of an earlier pick of the same kind. */
    fun remember(itemId: ItemId, pick: TrackPick) {
        picks.getOrPut(itemId) { LinkedHashMap() }[pick.kind] = pick
    }

    /** Drops the pick of [kind] for [itemId]: the item's own default applies again. */
    fun forget(itemId: ItemId, kind: TrackKind) {
        picks[itemId]?.remove(kind)
    }

    fun of(itemId: ItemId): List<TrackPick> = picks[itemId]?.values?.toList().orEmpty()

    fun clear() = picks.clear()
}

/**
 * An item as the track choice sees it: a series' episode, or an item without one. [audioLanguage]
 * is the audio language to start it in when nothing was picked for it: with "Original language" as
 * the preferred audio language, the item's own (#1215). Null leaves it to the player's preferred
 * language and the file's defaults.
 */
data class TrackedItem(
    val itemId: ItemId,
    val seriesId: ItemId?,
    val audioLanguage: String? = null,
)

/** What the player does with the tracks of an item, see [TrackPreferences.onTracks]. */
sealed interface TracksChoice {
    /** Nothing to apply: back to the global behaviour (no override, no track type off). */
    data object Reset : TracksChoice

    /**
     * The picks to apply after the reset. [ready] is true when they are known now: then they go in
     * with the reset, as one track selection; otherwise the reset goes in at once and the picks
     * once [picks] returns.
     */
    class Apply
    internal constructor(
        private val series: Deferred<List<SeriesTrackPreference>>?,
        private val session: List<TrackPick>,
        private val start: List<TrackPick> = emptyList(),
        private val noAudioPickSince: () -> Boolean = { true },
        private val noSubtitlePickSince: () -> Boolean = { true },
        private val stillCurrent: () -> Boolean = { true },
    ) : TracksChoice {
        val ready: Boolean = series?.isCompleted ?: true
        val isCurrent: Boolean get() = stillCurrent()

        /**
         * The series' saved choice, read back from the store, or the picks of this session; then
         * the item's start language (#1215) for a kind neither has a pick of. When audio was picked
         * by hand (or turned off) while the series' choice was read, no audio pick: the one by hand
         * is in place already, and the choice read is the one from before it.
         * The same independent protection applies to subtitles, including None and device files.
         */
        suspend fun picks(): List<TrackPick> {
            val picks = series?.await()?.mapNotNull { it.toTrackPick() } ?: session
            if (!isCurrent) return emptyList()
            return (picks + start.filter { pick -> picks.none { it.kind == pick.kind } })
                .filter { pick ->
                    when (pick.kind) {
                        TrackKind.AUDIO -> noAudioPickSince()
                        TrackKind.SUBTITLE -> noSubtitlePickSince()
                    }
                }
        }
    }
}

/** How a pick is applied to an item's tracks, see [trackSelections]. */
sealed interface TrackSelection {
    val kind: TrackKind

    /** Turn [kind] off. */
    data class Off(override val kind: TrackKind) : TrackSelection

    /** Select the track at [index] of the item's candidates of [kind], and turn it on. */
    data class Select(override val kind: TrackKind, val index: Int) : TrackSelection
}

/**
 * What [picks] select among the tracks [candidates] lists per kind, in the order of [picks]: a pick
 * of no track turns subtitles off (never audio); a choice selects the track it matches, and one
 * that matches none is left out. [candidates] is asked when a pick needs it.
 */
fun trackSelections(
    picks: List<TrackPick>,
    candidates: (TrackKind) -> List<TrackCandidate>,
): List<TrackSelection> = picks.mapNotNull { pick ->
    val choice = pick.choice
    if (choice == null) {
        if (pick.kind == TrackKind.SUBTITLE) TrackSelection.Off(pick.kind) else null
    } else {
        matchSeriesTrack(choice, candidates(pick.kind))?.let {
            TrackSelection.Select(pick.kind, it)
        }
    }
}

/**
 * #970 (step 16): the audio and subtitle tracks a player chooses on its own, and what it remembers
 * of a track picked by hand: for the rest of a series, saved per user (#296, #580), or, in an item
 * without a series, for as long as the player is open (#596). The player resets its track selection
 * and applies the picks ([onTracks], [trackSelections]); matching media3's track groups to
 * candidates stays in the player. The audio a transcode is asked for is [TranscodeAudio]'s.
 *
 * Called on the main thread only, like the player: its state has no lock. [scope] is the player's;
 * the saves and reads run in it on [io].
 */
class TrackPreferences(
    private val saved: SeriesTrackPreferences,
    private val account: CurrentAccount,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val log: AppLog,
) {
    /**
     * The item whose audio and subtitle choice was last applied, and how many audio and subtitle
     * tracks it had then ([trackPreferenceKey]), so it happens once per set of tracks. CE (#596):
     * mpv lists the subtitle files of an item after the tracks of the stream, and a choice for one
     * of those found nothing to select when it was applied to the first list only.
     */
    private var appliedKey: String? = null
    private var decisionEpoch = 0L
    private var observedMediaId: String? = null

    /** A different item visit invalidates pending decisions even before its tracks arrive. */
    fun onItemTransition(mediaId: String?) {
        if (mediaId == observedMediaId) return
        observedMediaId = mediaId
        tracksReplaced()
    }

    /**
     * CE (#296): the playing series' saved audio and subtitle choice, read from the store while its
     * first item buffers. See [seriesChoice].
     */
    private data class SeriesOwner(val userId: UserId, val seriesId: ItemId)
    private var series: Pair<SeriesOwner, Deferred<List<SeriesTrackPreference>>>? = null
    private var observedUserId: UserId? = null

    // Serialize writes for each series in selection order, even across a temporary series switch.
    private val pendingSaves = mutableMapOf<SeriesOwner, Deferred<List<SeriesTrackPreference>>>()

    /** CE (#596): the tracks picked by hand in an item without a series, such as a movie. */
    private val sessionPicks = SessionTrackPicks()

    /** CE (#1215): how many audio tracks were picked by hand, see [TracksChoice.Apply.picks]. */
    private var audioPicks = 0
    private var subtitlePicks = 0

    /** A device subtitle is a manual choice, but must never become a saved series pick. */
    fun deviceSubtitlePicked() { subtitlePicks++ }

    /**
     * Reads the saved choice of [seriesId] alongside buffering, so it is there when the tracks are.
     */
    fun readAhead(seriesId: ItemId) {
        val userId = observeAccount() ?: return
        seriesChoice(SeriesOwner(userId, seriesId))
    }

    /**
     * The tracks of the item [mediaId] changed, to [selectableTracks] audio and subtitle tracks;
     * [item] is the player's item for it, if it has one. Null when these tracks had their choice
     * applied already. Otherwise the player resets the track selection to the global behaviour
     * first, so a choice made in an earlier episode or series does not carry over, and then applies
     * what the result says.
     */
    fun onTracks(mediaId: String, selectableTracks: Int, item: TrackedItem?): TracksChoice? {
        val userId = observeAccount()
        onItemTransition(mediaId)
        val key = trackPreferenceKey(mediaId, selectableTracks)
        if (key == appliedKey) return null
        appliedKey = key
        val epoch = ++decisionEpoch
        val preferences = item?.seriesId?.let { id -> userId?.let { seriesChoice(SeriesOwner(it, id)) } }
        // CE (#596): an item without a series has the picks of this session instead.
        val session =
            if (item != null && item.seriesId == null) sessionPicks.of(item.itemId) else emptyList()
        // CE (#1215): the item's own audio language, when nothing was picked for it.
        val start =
            item?.audioLanguage?.let {
                listOf(TrackPick(TrackKind.AUDIO, StoredChoice(it, null, null)))
            } ?: emptyList()
        if (preferences == null && session.isEmpty() && start.isEmpty()) return TracksChoice.Reset
        val audioPicksNow = audioPicks
        val subtitlePicksNow = subtitlePicks
        return TracksChoice.Apply(preferences, session, start,
            noAudioPickSince = { audioPicks == audioPicksNow },
            noSubtitlePickSince = { subtitlePicks == subtitlePicksNow },
            stillCurrent = { decisionEpoch == epoch && signedInUserId() == userId })
    }

    /**
     * The player's items have new streams: their choice is applied again when their tracks come.
     */
    fun tracksReplaced() {
        appliedKey = null
        decisionEpoch++
    }

    /**
     * Remembers the track of [kind] at [index] of [candidates], picked by hand in [item]: for the
     * rest of the series, or, in an item without a series (CE, #596), for as long as the player is
     * open. Without that a movie fell back to its default tracks on every reload of the stream: a
     * quality switch, or an audio switch while the server transcodes. -1 is the kind turned off.
     */
    fun remember(item: TrackedItem, kind: TrackKind, candidates: List<TrackCandidate>, index: Int) {
        val currentUser = observeAccount()
        // CE (#1215): also audio turned off, which is not remembered but is still a pick.
        if (kind == TrackKind.AUDIO) audioPicks++ else subtitlePicks++
        // Only subtitles can be remembered as off. Silent audio for a whole series is never wanted.
        if (index == -1 && kind != TrackKind.SUBTITLE) return
        val choice = if (index == -1) null else seriesTrackChoice(candidates, index)
        val seriesId = item.seriesId
        if (seriesId == null) {
            // A track with neither a language nor a title cannot be found again after a reload.
            if (index != -1 && choice == null) {
                sessionPicks.forget(item.itemId, kind)
            } else {
                sessionPicks.remember(item.itemId, TrackPick(kind, choice))
            }
            return
        }
        val userId = currentUser ?: return
        val owner = SeriesOwner(userId, seriesId)
        val preference =
            if (index == -1) {
                SeriesTrackPreference(userId, seriesId, kind.storedType, disabled = true)
            } else {
                if (choice == null) return
                SeriesTrackPreference(
                    userId,
                    seriesId,
                    kind.storedType,
                    disabled = false,
                    language = choice.language,
                    title = choice.title,
                    positionInLanguage = choice.positionInLanguage,
                )
            }
        // Also the choice for the series' next items, read back once written (#296).
        pendingSaves.entries.removeAll { it.value.isCompleted }
        val previous = pendingSaves[owner]
        val write = scope.async(io) {
            previous?.await()
            // The port writes for the current account; never replay a queued pick into another.
            if (signedInUserId() != userId) return@async emptyList()
            try {
                saved.saveSeriesTrackPreference(preference)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(e)
            }
            read(owner)
        }
        pendingSaves[owner] = write
        series = owner to write
    }

    /**
     * Waits until the series' choice of [item] is written and read back, so a request made after it
     * finds it. An item without a series has nothing to wait for.
     */
    suspend fun awaitSaved(item: TrackedItem) {
        val seriesId = item.seriesId ?: return
        val userId = observeAccount() ?: return
        val owner = SeriesOwner(userId, seriesId)
        (pendingSaves[owner] ?: series?.takeIf { it.first == owner }?.second)?.await()
    }

    /**
     * The saved choice for [seriesId], read on [io] once per series and kept for its next items.
     * Null without a logged-in user. A read error gives no choice, as if none was saved.
     */
    private fun seriesChoice(owner: SeriesOwner): Deferred<List<SeriesTrackPreference>> {
        series?.let { (id, preferences) -> if (id == owner) return preferences }
        pendingSaves.entries.removeAll { it.value.isCompleted }
        pendingSaves[owner]?.let { preferences ->
            series = owner to preferences
            return preferences
        }
        val preferences = scope.async(io) { read(owner) }
        series = owner to preferences
        return preferences
    }

    /** Retire cached series and movie decisions when the player observes a different account. */
    private fun observeAccount(): UserId? {
        val userId = signedInUserId()
        if (observedUserId != userId) {
            observedUserId = userId
            series = null
            sessionPicks.clear()
            tracksReplaced()
        }
        return userId
    }

    /**
     * The signed-in user, or null without one: the repository throws then, and the player keeps no
     * track choice.
     */
    private fun signedInUserId(): UserId? =
        try {
            account.getUserId()
        } catch (_: IllegalStateException) {
            null
        }

    private suspend fun read(owner: SeriesOwner): List<SeriesTrackPreference> =
        try {
            if (signedInUserId() != owner.userId) emptyList()
            else {
                val rows = saved.getSeriesTrackPreferences(owner.seriesId)
                if (signedInUserId() != owner.userId) emptyList()
                else rows.filter { it.userId == owner.userId && it.seriesId == owner.seriesId }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e)
            emptyList()
        }
}
