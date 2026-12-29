package dev.jdtech.jellyfin.domain.playback.rule

/**
 * CE (ADR 0003, P7): what happens when an item ends, in steps: autoplay, the "Up next" card, "Are
 * you still watching?" and the sleep timer. It holds no state of its own; it reads and updates the
 * three trackers the player owns.
 *
 * Each step decides from what is known at that moment and returns what to do next. The caller
 * carries the result out (pause, report, seek, show a card), and awaits the autoplay setting only
 * where a step asks for it, then calls the next step. So a slow server never holds up the sleep
 * timer, and an advance that is not reached is not counted.
 *
 * The steps follow the order under P7 in ADR 0003, with a fresh sleep/cancel decision after
 * awaiting autoplay. Other historical rows remain covered by the named tests. The local player's
 * view model carries their results out (step 12 of the ADR).
 *
 * All inactivity timestamps and prompt deadlines use the same monotonic elapsed clock.
 * Changes to the calendar clock must not affect a playback session.
 *
 * @param promptTimeoutSeconds how long the still-watching prompt waits for an answer.
 */
class EndOfItemSteps(
    private val sleepTimer: SleepTimer,
    private val upNextCountdown: UpNextCountdown,
    private val stillWatching: StillWatchingTracker,
    private val promptTimeoutSeconds: Int,
) {
    /**
     * The first step at a new end of item [itemId]. The sleep timer comes first, even on the last
     * item; a cancelled "Up next" card counts only when there is a next item.
     */
    fun atEnd(itemId: String?, hasNextItem: Boolean, nowMs: Long): AtEnd =
        when {
            sleepTimerTakesEnd(nowMs) -> AtEnd.SleepTimerStops(endedItemId = itemId)
            hasNextItem && upNextCountdown.isCancelled(itemId) -> AtEnd.EndWithoutAdvancing
            hasNextItem -> AtEnd.NeedsAutoPlay(endedItemId = itemId)
            else -> AtEnd.LastItem
        }

    /**
     * After the autoplay setting came in for the item [AtEnd.NeedsAutoPlay] named. [itemId] is the
     * item that plays now: the user may have moved on during the wait. Recheck the sleep timer
     * and cancellation before advancing. The caller supplies fresh playback-context validity;
     * a seek, replay, item change or release invalidates an earlier end even for the same ID.
     */
    fun afterAutoPlay(
        endedItemId: String?, itemId: String?, autoPlay: Boolean, contextStillValid: Boolean, nowMs: Long,
    ): AfterAutoPlay =
        when {
            !contextStillValid || itemId != endedItemId -> AfterAutoPlay.ItemLeft
            sleepTimerTakesEnd(nowMs) -> AfterAutoPlay.SleepTimerStops
            upNextCountdown.isCancelled(itemId) || !autoPlay -> AfterAutoPlay.EndWithoutAdvancing
            else -> AfterAutoPlay.GoOn
        }

    /**
     * The automatic move to the next item: ask "Are you still watching?" first, or go on. With a
     * next item this counts the advance in the tracker, at [nowMs]; without one nothing is
     * counted. The prompt's deadline uses that same monotonic timestamp.
     */
    fun advance(hasNextItem: Boolean, nowMs: Long): Advance =
        when {
            sleepTimerTakesEnd(nowMs) -> Advance.SleepTimerStops
            hasNextItem && stillWatching.onAutoAdvance(nowMs = nowMs) ->
                Advance.AskStillWatching(promptEndsAtMs = nowMs + promptTimeoutSeconds * 1000L)
            else -> Advance.Next
        }

    // The periodic timer tick may not yet have run at an automatic transition boundary.
    private fun sleepTimerTakesEnd(nowMs: Long): Boolean =
        sleepTimer.isDue(nowMs) || sleepTimer.stopsAtEndOfItem

    /** Recheck local timer policy after a timely, consumed prompt decision.
     * A timer that became due while the dialog was open wins over advancing.
     */
    fun confirmStillWatching(hasNextItem: Boolean, nowMs: Long): Confirmation {
        if (sleepTimer.isDue(nowMs)) return Confirmation.FireSleepTimer
        if (sleepTimer.stopsAtEndOfItem) return Confirmation.SleepTimerStops
        stillWatching.onUserInteraction(nowMs = nowMs)
        return if (hasNextItem) Confirmation.Next else Confirmation.Stay
    }

    enum class Confirmation { FireSleepTimer, SleepTimerStops, Next, Stay }

    /**
     * The "Up next" card at the current position, a few times a second and at an outro skip. The
     * caller awaits [autoPlay] before this step, every time. On [UpNextDecision.Advance] the caller
     * hides the card and calls [advance].
     *
     * With the card turned off ([UpNextFacts.cardTurnedOn], #1222) it never shows and never counts
     * down: the item plays to its end, where [atEnd] goes on as autoplay says, and an outro skip
     * goes on through [afterOutroUpNext] as when there is no card.
     */
    fun upNext(facts: UpNextFacts, autoPlay: Boolean, nowMs: Long): UpNextDecision {
        val eligible =
            facts.cardTurnedOn &&
                facts.isEpisode &&
                facts.nextInQueue &&
                facts.hasNextItem &&
                !facts.idleOrEnded &&
                !sleepTimerTakesEnd(nowMs) &&
                !facts.stillWatchingShown &&
                !(autoPlay && stillWatching.wouldPromptOnAutoAdvance(nowMs))
        return upNextCountdown.update(
            itemId = facts.itemId,
            positionMs = facts.positionMs,
            durationMs = facts.durationMs ?: 0L,
            outroStartMs = facts.outroStartMs,
            eligible = eligible,
            autoPlay = autoPlay,
            speed = facts.speed,
            isPlaying = facts.isPlaying,
        )
    }

    /**
     * The first step of an automatic skip to [target]. Only a skip to the next item (an outro that
     * runs to the end) is about the end of the item; any other target is skipped to at once.
     */
    fun atOutroSkip(target: SkipTarget, nowMs: Long): OutroSkip =
        when {
            target != SkipTarget.NextItem -> OutroSkip.Skip(target)
            sleepTimerTakesEnd(nowMs) -> OutroSkip.SleepTimerStops
            else -> OutroSkip.UpdateUpNextFirst
        }

    /**
     * After [upNext] ran for an outro skip, using the already resolved autoplay preference.
     * Advance means the caller has already handled the countdown's advance; never do it twice.
     */
    fun afterOutroUpNext(upNext: UpNextDecision, itemId: String?, autoPlay: Boolean): AfterOutroUpNext =
        when {
            upNext == UpNextDecision.Advance -> AfterOutroUpNext.AdvanceHandled
            upNext is UpNextDecision.Show && upNext.secondsLeft != null ->
                AfterOutroUpNext.CountdownTakesOver
            upNextCountdown.isCancelled(itemId) || !autoPlay -> AfterOutroUpNext.Skip(SkipTarget.EndItem)
            else -> AfterOutroUpNext.AdvanceThroughPolicy
        }

    /** Recheck context and local controls after awaiting the autoplay preference. */
    fun afterOutroWait(contextStillValid: Boolean, isPlaying: Boolean, nowMs: Long): OutroWait =
        when {
            !contextStillValid -> OutroWait.Ignore
            sleepTimerTakesEnd(nowMs) -> OutroWait.SleepTimerStops
            !isPlaying -> OutroWait.Ignore
            else -> OutroWait.UpdateCard
        }

    enum class OutroWait { Ignore, SleepTimerStops, UpdateCard }

    /**
     * Play was pressed after the sleep timer stopped at the end of [endedItemId]: go on to the next
     * item, as autoplay would have, unless the user moved to another item or seeked back. The
     * autoplay setting is not read.
     */
    fun resumeAfterSleepTimer(
        endedItemId: String,
        itemId: String?,
        positionMs: Long,
        durationMs: Long?,
        hasNextItem: Boolean,
    ): Boolean =
        itemId == endedItemId &&
            durationMs != null &&
            durationMs - positionMs <= RESUME_END_TOLERANCE_MS &&
            hasNextItem

    /**
     * What the "Up next" step needs to know about the player, read by the caller.
     *
     * @param itemId the playing item.
     * @param isEpisode the playing item is known and is an episode (it has a series or a number).
     * @param nextInQueue the queue has an item after this one.
     * @param hasNextItem the player has a next item.
     * @param idleOrEnded the player is idle or has ended.
     * @param stillWatchingShown the still-watching prompt is on screen.
     * @param durationMs the item's duration, or null when it is not known yet.
     * @param outroStartMs where an outro that runs to the end starts, or null.
     * @param speed the playback speed.
     * @param isPlaying whether playback is active (not paused, buffering or suppressed).
     * @param cardTurnedOn the user's setting for the "Up next" card (#1222): false hides it.
     */
    data class UpNextFacts(
        val itemId: String?,
        val isEpisode: Boolean,
        val nextInQueue: Boolean,
        val hasNextItem: Boolean,
        val idleOrEnded: Boolean,
        val stillWatchingShown: Boolean,
        val positionMs: Long,
        val durationMs: Long?,
        val outroStartMs: Long?,
        val speed: Float = 1f,
        val isPlaying: Boolean,
        val cardTurnedOn: Boolean = true,
    )

    /** The first step at the end of an item. */
    sealed interface AtEnd {
        /**
         * The sleep timer takes the end: fire it and stay paused on the last frame, remember
         * [endedItemId] for [resumeAfterSleepTimer], and report the pause.
         */
        data class SleepTimerStops(val endedItemId: String?) : AtEnd

        /** The "Up next" card was cancelled: report the stop and close the player. */
        data object EndWithoutAdvancing : AtEnd

        /** Await the autoplay setting, then call [afterAutoPlay] with [endedItemId]. */
        data class NeedsAutoPlay(val endedItemId: String?) : AtEnd

        /** No next item: the normal path, a play that ends the playlist. Nothing is counted. */
        data object LastItem : AtEnd
    }

    /** The step after the autoplay wait at the end of an item. */
    sealed interface AfterAutoPlay {
        /** Another item plays now: nothing left to do. */
        data object ItemLeft : AfterAutoPlay

        /** A sleep timer now owns this item end; remain paused and keep the player open. */
        data object SleepTimerStops : AfterAutoPlay

        /** Autoplay is off or the card was cancelled: report the stop and close the player. */
        data object EndWithoutAdvancing : AfterAutoPlay

        /** Call [advance]. */
        data object GoOn : AfterAutoPlay
    }

    /** The automatic move to the next item. */
    sealed interface Advance {
        /** A timer owns the transition even before its next periodic tick. */
        data object SleepTimerStops : Advance

        /**
         * Pause, report the stop, and ask "Are you still watching?" until [promptEndsAtMs] on the
         * monotonic clock.
         */
        data class AskStillWatching(val promptEndsAtMs: Long) : Advance

        /** Go to the next item and play (on the last item, the seek does nothing). */
        data object Next : Advance
    }

    /** The first step of an automatic skip. */
    sealed interface OutroSkip {
        /** Skip to [target] now. */
        data class Skip(val target: SkipTarget) : OutroSkip

        /**
         * The sleep timer takes the end: fire it while the outro plays. Unlike [AtEnd], no item is
         * remembered, and the pause is reported as any pause is.
         */
        data object SleepTimerStops : OutroSkip

        /** Run [upNext] (with its autoplay wait), then call [afterOutroUpNext]. */
        data object UpdateUpNextFirst : OutroSkip
    }

    /** The step of an outro skip after the "Up next" update. */
    sealed interface AfterOutroUpNext {
        /** The card counts down: leave the end to it. */
        data object CountdownTakesOver : AfterOutroUpNext

        /** Skip to [target] now. */
        data class Skip(val target: SkipTarget) : AfterOutroUpNext

        /** The countdown advance has already been handled by the caller. */
        data object AdvanceHandled : AfterOutroUpNext

        /** Apply the normal still-watching/advance policy exactly once. */
        data object AdvanceThroughPolicy : AfterOutroUpNext
    }

    companion object {
        /** How close to the end the item must still be for play to go on after the sleep timer. */
        const val RESUME_END_TOLERANCE_MS = 2_000L
    }
}
