package dev.jdtech.jellyfin.domain.playback.rule

import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.Confirmation
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.Advance
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.AfterAutoPlay
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.AfterOutroUpNext
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.AtEnd
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.OutroSkip
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.UpNextFacts
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/**
 * [EndOfItemSteps] against the table of today's order under P7 in ADR 0003: one test per row, named
 * by its row (E: the end of an item, C: the prompt confirmed, U: the "Up next" card, O: the outro
 * skip, S: play after the sleep timer). A row that looks wrong today says so in its name.
 */
class EndOfItemStepsTest {
    private val sleepTimer = SleepTimer()
    private val upNext = UpNextCountdown()

    // One monotonic clock for both inactivity and the prompt deadline.
    private val elapsedStart = 5_000L

    private fun steps(
        autoAdvanceThreshold: Int = StillWatchingTracker.OFF,
        inactivityMs: Long = StillWatchingTracker.OFF_MS,
    ): Pair<EndOfItemSteps, StillWatchingTracker> {
        val tracker = StillWatchingTracker(autoAdvanceThreshold, inactivityMs)
        tracker.reset(nowMs = elapsedStart)
        return EndOfItemSteps(sleepTimer, upNext, tracker, PROMPT_SECONDS) to tracker
    }

    /** An episode with a next item, 100 s long, at 90 s: inside the card's window. */
    private fun facts(
        itemId: String? = "a",
        isEpisode: Boolean = true,
        nextInQueue: Boolean = true,
        hasNextItem: Boolean = true,
        idleOrEnded: Boolean = false,
        stillWatchingShown: Boolean = false,
        positionMs: Long = 90_000L,
        durationMs: Long? = 100_000L,
        outroStartMs: Long? = null,
        isPlaying: Boolean = true,
    ) =
        UpNextFacts(
            itemId = itemId,
            isEpisode = isEpisode,
            nextInQueue = nextInQueue,
            hasNextItem = hasNextItem,
            idleOrEnded = idleOrEnded,
            stillWatchingShown = stillWatchingShown,
            positionMs = positionMs,
            durationMs = durationMs,
            outroStartMs = outroStartMs,
            isPlaying = isPlaying,
        )

    @Test
    fun `paused up next does not consume the automatic advance`() {
        val (steps, tracker) = steps()
        val outro = facts(outroStartMs = 60_000L, positionMs = 60_000L)
        assertEquals(UpNextDecision.Show(15, 1f), steps.upNext(outro, true, elapsedStart))
        val paused = outro.copy(positionMs = 80_000L, isPlaying = false)
        repeat(2) {
            assertEquals(UpNextDecision.Show(0, 0f), steps.upNext(paused, true, elapsedStart))
        }
        assertEquals(0, tracker.currentAutoAdvanceCount)
        assertEquals(UpNextDecision.Advance, steps.upNext(paused.copy(isPlaying = true), true, elapsedStart))
        assertEquals(UpNextDecision.Hidden, steps.upNext(paused.copy(isPlaying = true), true, elapsedStart))
    }

    // The end of an item: onPlayWhenReadyChanged, then advanceOrAskStillWatching.

    @Test
    fun `E1 the sleep timer at the end of the item takes the end, without the autoplay wait`() {
        val (steps, _) = steps()
        sleepTimer.set(SleepTimerOption.EndOfItem, nowMs = 0L, itemId = "a")

        assertEquals(AtEnd.SleepTimerStops(endedItemId = "a"), steps.atEnd("a", hasNextItem = true, nowMs = elapsedStart))
    }

    @Test
    fun `E2 a sleep timer that fired earlier takes the end, on the last item too`() {
        val (steps, _) = steps()
        sleepTimer.set(SleepTimerOption.Duration(15), nowMs = 0L, itemId = "a")
        sleepTimer.fire()

        assertEquals(
            AtEnd.SleepTimerStops(endedItemId = "a"),
            steps.atEnd("a", hasNextItem = false, nowMs = elapsedStart),
        )
    }

    @Test
    fun `E3 the sleep timer comes before a cancelled card`() {
        val (steps, _) = steps()
        sleepTimer.set(SleepTimerOption.EndOfItem, nowMs = 0L, itemId = "a")
        upNext.cancel("a")

        assertEquals(AtEnd.SleepTimerStops(endedItemId = "a"), steps.atEnd("a", hasNextItem = true, nowMs = elapsedStart))
    }

    @Test
    fun `E4 a cancelled card ends the item without the autoplay wait`() {
        val (steps, _) = steps()
        upNext.cancel("a")

        assertEquals(AtEnd.EndWithoutAdvancing, steps.atEnd("a", hasNextItem = true, nowMs = elapsedStart))
    }

    @Test
    fun `E5 a card cancelled for another item does not count`() {
        val (steps, _) = steps()
        upNext.cancel("b")

        assertEquals(AtEnd.NeedsAutoPlay(endedItemId = "a"), steps.atEnd("a", hasNextItem = true, nowMs = elapsedStart))
    }

    @Test
    fun `E6 a cancelled card on the last item takes the normal path`() {
        val (steps, _) = steps()
        upNext.cancel("a")

        assertEquals(AtEnd.LastItem, steps.atEnd("a", hasNextItem = false, nowMs = elapsedStart))
    }

    @Test
    fun `E7 the last item takes the normal path and counts no advance`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)

        assertEquals(AtEnd.LastItem, steps.atEnd("a", hasNextItem = false, nowMs = elapsedStart))
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `E8 with a next item the autoplay setting is awaited for the ended item`() {
        val (steps, tracker) = steps()

        assertEquals(AtEnd.NeedsAutoPlay(endedItemId = "a"), steps.atEnd("a", hasNextItem = true, nowMs = elapsedStart))
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `E9 autoplay off ends the item without advancing`() {
        val (steps, _) = steps()

        assertEquals(
            AfterAutoPlay.EndWithoutAdvancing,
            steps.afterAutoPlay(endedItemId = "a", itemId = "a", autoPlay = false, contextStillValid = true, nowMs = elapsedStart),
        )
    }

    @Test
    fun `E10 autoplay on goes on to the advance`() {
        val (steps, _) = steps()

        assertEquals(
            AfterAutoPlay.GoOn,
            steps.afterAutoPlay(endedItemId = "a", itemId = "a", autoPlay = true, contextStillValid = true, nowMs = elapsedStart),
        )
    }

    @Test
    fun `E11 a slow answer after the user moved on leaves nothing to do`() {
        val (steps, _) = steps()
        val ended = steps.atEnd("a", hasNextItem = true, nowMs = elapsedStart) as AtEnd.NeedsAutoPlay
        // The user pressed next while the server was slow to answer.

        for (autoPlay in listOf(true, false)) {
            assertEquals(
                AfterAutoPlay.ItemLeft,
                steps.afterAutoPlay(ended.endedItemId, itemId = "b", autoPlay = autoPlay, contextStillValid = true, nowMs = elapsedStart),
            )
        }
    }

    @Test
    fun `E12 a sleep timer set during a slow answer takes priority`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        val ended = steps.atEnd("a", hasNextItem = true, nowMs = elapsedStart) as AtEnd.NeedsAutoPlay
        sleepTimer.set(SleepTimerOption.EndOfItem, nowMs = 0L, itemId = "a")
        upNext.cancel("a")

        for (autoPlay in listOf(true, false)) {
            assertEquals(
                AfterAutoPlay.SleepTimerStops,
                steps.afterAutoPlay(ended.endedItemId, itemId = "a", autoPlay = autoPlay, contextStillValid = true, nowMs = elapsedStart),
            )
        }
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `a timer fired during the autoplay wait keeps the item paused`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        val ended = steps.atEnd("a", true, nowMs = elapsedStart) as AtEnd.NeedsAutoPlay
        sleepTimer.set(SleepTimerOption.Duration(15), nowMs = 0L, itemId = "a")
        sleepTimer.fire()
        assertEquals(AfterAutoPlay.SleepTimerStops, steps.afterAutoPlay(ended.endedItemId, "a", true, contextStillValid = true, nowMs = elapsedStart))
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `cancelling up next during the autoplay wait stops advancement`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        val ended = steps.atEnd("a", true, nowMs = elapsedStart) as AtEnd.NeedsAutoPlay
        upNext.cancel("a")
        assertEquals(AfterAutoPlay.EndWithoutAdvancing, steps.afterAutoPlay(ended.endedItemId, "a", true, contextStillValid = true, nowMs = elapsedStart))
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `invalidated same-item end never advances or closes after a late answer`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        val ended = steps.atEnd("a", true, nowMs = elapsedStart) as AtEnd.NeedsAutoPlay
        for (autoPlay in listOf(true, false)) {
            assertEquals(AfterAutoPlay.ItemLeft,
                steps.afterAutoPlay(ended.endedItemId, "a", autoPlay, contextStillValid = false, nowMs = elapsedStart))
        }
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `invalidated end cannot fire a new timer or honor cancellation`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        val ended = steps.atEnd("a", true, nowMs = elapsedStart) as AtEnd.NeedsAutoPlay
        sleepTimer.set(SleepTimerOption.EndOfItem, 0L, "a")
        upNext.cancel("a")
        assertEquals(AfterAutoPlay.ItemLeft,
            steps.afterAutoPlay(ended.endedItemId, "a", true, contextStillValid = false, nowMs = elapsedStart))
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `a late answer cannot stop a different item even with new local controls`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        val ended = steps.atEnd("a", true, nowMs = elapsedStart) as AtEnd.NeedsAutoPlay
        sleepTimer.set(SleepTimerOption.EndOfItem, nowMs = 0L, itemId = "b")
        upNext.cancel("b")
        assertEquals(AfterAutoPlay.ItemLeft, steps.afterAutoPlay(ended.endedItemId, "b", true, contextStillValid = true, nowMs = elapsedStart))
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `E13 below both thresholds the advance goes on and is counted`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 3)

        assertEquals(Advance.Next, steps.advance(true, elapsedStart))
        assertEquals(1, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `E14 the count threshold asks, with the deadline on the monotonic clock`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 3)

        assertEquals(Advance.Next, steps.advance(true, elapsedStart))
        assertEquals(Advance.Next, steps.advance(true, elapsedStart))
        assertEquals(
            Advance.AskStillWatching(promptEndsAtMs = elapsedStart + PROMPT_SECONDS * 1000L),
            steps.advance(true, elapsedStart),
        )
        assertEquals(3, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `E15 inactivity and the prompt deadline share a monotonic clock`() {
        val (steps, _) = steps(inactivityMs = HOUR_MS)

        assertEquals(Advance.Next, steps.advance(true, elapsedStart + HOUR_MS - 1))
        // The same elapsed clock reaches the hour and starts the prompt.
        assertEquals(
            Advance.AskStillWatching(promptEndsAtMs = elapsedStart + HOUR_MS + PROMPT_SECONDS * 1000L),
            steps.advance(true, elapsedStart + HOUR_MS),
        )
    }

    @Test
    fun `E16 without a next item the advance is not counted`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1, inactivityMs = 1L)

        assertEquals(Advance.Next, steps.advance(false, elapsedStart + HOUR_MS))
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `elapsed threshold card and confirmation agree on the same timeline`() {
        val (steps, tracker) = steps(inactivityMs = HOUR_MS)
        val dueAt = elapsedStart + HOUR_MS
        assertTrue(steps.upNext(facts(), true, dueAt - 1) is UpNextDecision.Show)
        assertEquals(UpNextDecision.Hidden, steps.upNext(facts(), true, dueAt))
        assertEquals(0, tracker.currentAutoAdvanceCount)
        val prompt = steps.advance(true, dueAt)
        assertEquals(Advance.AskStillWatching(dueAt + PROMPT_SECONDS * 1000L), prompt)
        val confirmedAt = dueAt + 12_000L
        assertEquals(Confirmation.Next, steps.confirmStillWatching(true, confirmedAt))
        assertEquals(0, tracker.currentAutoAdvanceCount)
        assertFalse(tracker.shouldPrompt(confirmedAt + HOUR_MS - 1))
        assertTrue(tracker.shouldPrompt(confirmedAt + HOUR_MS))
    }

    @Test
    fun `due duration takes natural end before the periodic tick including last item`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        sleepTimer.set(SleepTimerOption.Duration(1), elapsedStart, "a")
        val due = elapsedStart + 60_000L
        assertEquals(AtEnd.NeedsAutoPlay("a"), steps.atEnd("a", true, due - 1))
        assertEquals(AtEnd.SleepTimerStops("a"), steps.atEnd("a", true, due))
        assertEquals(AtEnd.SleepTimerStops("a"), steps.atEnd("a", false, due))
        assertEquals(0, tracker.currentAutoAdvanceCount)
        assertEquals(SleepTimerOption.Duration(1), sleepTimer.option)
    }

    @Test
    fun `duration due during autoplay wait wins but stale context still loses`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        sleepTimer.set(SleepTimerOption.Duration(1), elapsedStart, "a")
        val due = elapsedStart + 60_000L
        assertEquals(AfterAutoPlay.GoOn, steps.afterAutoPlay("a", "a", true, true, due - 1))
        for (autoplay in listOf(true, false)) {
            assertEquals(AfterAutoPlay.SleepTimerStops, steps.afterAutoPlay("a", "a", autoplay, true, due))
            assertEquals(AfterAutoPlay.ItemLeft, steps.afterAutoPlay("a", "a", autoplay, false, due))
            assertEquals(AfterAutoPlay.ItemLeft, steps.afterAutoPlay("a", "b", autoplay, true, due))
        }
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `due duration hides countdown and refuses advance before counting or prompting`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 2)
        val due = elapsedStart + 60_000L
        sleepTimer.set(SleepTimerOption.Duration(1), elapsedStart, "a")
        assertTrue(steps.upNext(facts(), true, due - 1) is UpNextDecision.Show)
        assertEquals(Advance.Next, steps.advance(true, due - 1))
        assertEquals(1, tracker.currentAutoAdvanceCount)
        assertEquals(UpNextDecision.Hidden, steps.upNext(facts(), true, due))
        assertEquals(Advance.SleepTimerStops, steps.advance(true, due))
        assertEquals(1, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `duration due at outro admission or after wait stops automatic next item`() {
        val (steps, _) = steps()
        sleepTimer.set(SleepTimerOption.Duration(1), elapsedStart, "a")
        val due = elapsedStart + 60_000L
        assertEquals(OutroSkip.UpdateUpNextFirst, steps.atOutroSkip(SkipTarget.NextItem, due - 1))
        assertEquals(OutroSkip.SleepTimerStops, steps.atOutroSkip(SkipTarget.NextItem, due))
        assertEquals(EndOfItemSteps.OutroWait.UpdateCard, steps.afterOutroWait(true, true, due - 1))
        assertEquals(EndOfItemSteps.OutroWait.SleepTimerStops, steps.afterOutroWait(true, true, due))
        assertEquals(EndOfItemSteps.OutroWait.Ignore, steps.afterOutroWait(false, true, due))
    }

    // The prompt confirmed: acknowledgeStillWatching.

    @Test
    fun `C1 a confirmed prompt starts the tracker again at elapsed time and goes on`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1, inactivityMs = HOUR_MS)
        steps.advance(true, elapsedStart)

        assertEquals(Confirmation.Next, steps.confirmStillWatching(hasNextItem = true, nowMs = elapsedStart + HOUR_MS))
        assertEquals(0, tracker.currentAutoAdvanceCount)
        assertFalse(tracker.shouldPrompt(elapsedStart + 2 * HOUR_MS - 1))
    }

    @Test
    fun `C2 a confirmed prompt without a next item does not go on`() {
        val (steps, _) = steps()

        assertEquals(Confirmation.Stay, steps.confirmStillWatching(hasNextItem = false, nowMs = elapsedStart))
    }

    @Test
    fun `a duration timer due at confirmation takes precedence at the exact boundary`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        steps.advance(true, elapsedStart)
        sleepTimer.set(SleepTimerOption.Duration(1), elapsedStart, "a")
        assertEquals(Confirmation.FireSleepTimer, steps.confirmStillWatching(true, elapsedStart + 60_000))
        assertEquals(1, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `end of item and fired sleep timer holds take precedence at confirmation`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        steps.advance(true, elapsedStart)
        sleepTimer.set(SleepTimerOption.EndOfItem, elapsedStart, "a")
        assertEquals(Confirmation.SleepTimerStops, steps.confirmStillWatching(true, elapsedStart))
        sleepTimer.fire()
        assertEquals(Confirmation.SleepTimerStops, steps.confirmStillWatching(true, elapsedStart))
        assertEquals(1, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `a not yet due duration timer does not block timely confirmation`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        steps.advance(true, elapsedStart)
        sleepTimer.set(SleepTimerOption.Duration(1), elapsedStart, "a")
        assertEquals(Confirmation.Next, steps.confirmStillWatching(true, elapsedStart + 59_999))
        assertEquals(0, tracker.currentAutoAdvanceCount)
    }

    // The "Up next" card: updateUpNext.

    @Test
    fun `U1 an episode with a next item counts down in the window with autoplay`() {
        val (steps, _) = steps()

        assertEquals(
            UpNextDecision.Show(secondsLeft = 10, fractionLeft = 10_000f / 15_000f),
            steps.upNext(facts(), autoPlay = true, nowMs = elapsedStart),
        )
    }

    @Test
    fun `U2 without autoplay the card shows without a countdown`() {
        val (steps, _) = steps()

        assertEquals(
            UpNextDecision.Show(secondsLeft = null, fractionLeft = null),
            steps.upNext(facts(), autoPlay = false, nowMs = elapsedStart),
        )
    }

    @Test
    fun `U3 not an episode, no card`() {
        val (steps, _) = steps()

        assertEquals(UpNextDecision.Hidden, steps.upNext(facts(isEpisode = false), true, elapsedStart))
    }

    @Test
    fun `U4 no next item in the queue or in the player, no card`() {
        val (steps, _) = steps()

        assertEquals(
            UpNextDecision.Hidden,
            steps.upNext(facts(nextInQueue = false), true, elapsedStart),
        )
        assertEquals(
            UpNextDecision.Hidden,
            steps.upNext(facts(hasNextItem = false), true, elapsedStart),
        )
    }

    @Test
    fun `U5 an idle or ended player, no card`() {
        val (steps, _) = steps()

        assertEquals(
            UpNextDecision.Hidden,
            steps.upNext(facts(idleOrEnded = true), true, elapsedStart),
        )
    }

    @Test
    fun `U6 the sleep timer at the end of the item, no card`() {
        val (steps, _) = steps()
        sleepTimer.set(SleepTimerOption.EndOfItem, nowMs = 0L, itemId = "a")

        assertEquals(UpNextDecision.Hidden, steps.upNext(facts(), true, elapsedStart))
    }

    @Test
    fun `U7 the still-watching prompt on screen, no card`() {
        val (steps, _) = steps()

        assertEquals(
            UpNextDecision.Hidden,
            steps.upNext(facts(stillWatchingShown = true), true, elapsedStart),
        )
    }

    @Test
    fun `U8 with autoplay, a prompt due at the next advance hides the card, on the elapsed clock`() {
        val (steps, tracker) = steps(inactivityMs = HOUR_MS)

        assertEquals(UpNextDecision.Hidden, steps.upNext(facts(), true, elapsedStart + HOUR_MS))
        assertEquals(0, tracker.currentAutoAdvanceCount)
        val (fresh, _) = steps(inactivityMs = HOUR_MS)
        assertTrue(fresh.upNext(facts(), true, elapsedStart + HOUR_MS - 1) is UpNextDecision.Show)
    }

    @Test
    fun `U9 without autoplay, a prompt due at the next advance does not hide the card`() {
        val (steps, _) = steps(autoAdvanceThreshold = 1)

        assertEquals(
            UpNextDecision.Show(secondsLeft = null, fractionLeft = null),
            steps.upNext(facts(), autoPlay = false, nowMs = elapsedStart),
        )
    }

    @Test
    fun `U10 an unknown duration, no card`() {
        val (steps, _) = steps()

        assertEquals(UpNextDecision.Hidden, steps.upNext(facts(durationMs = null), true, elapsedStart))
    }

    @Test
    fun `U11 a countdown that runs out in an outro advances once, through the prompt`() {
        val (steps, tracker) = steps(inactivityMs = HOUR_MS)
        // An outro from 60 s, while the prompt is not due yet.
        val outro = facts(outroStartMs = 60_000L)

        assertEquals(
            UpNextDecision.Show(secondsLeft = 15, fractionLeft = 1f),
            steps.upNext(outro.copy(positionMs = 60_000L), true, elapsedStart),
        )
        assertEquals(
            UpNextDecision.Advance,
            steps.upNext(outro.copy(positionMs = 75_000L), true, elapsedStart),
        )
        assertEquals(
            UpNextDecision.Hidden,
            steps.upNext(outro.copy(positionMs = 76_000L), true, elapsedStart),
        )
        // The caller then calls advance, which may ask: here the hour ran out meanwhile.
        assertEquals(
            Advance.AskStillWatching(elapsedStart + HOUR_MS + PROMPT_SECONDS * 1000L),
            steps.advance(true, elapsedStart + HOUR_MS),
        )
        assertEquals(1, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `U12 with the card turned off, no card and no countdown, with or without autoplay`() {
        val (steps, _) = steps()
        val outro = facts(outroStartMs = 60_000L)

        for (autoPlay in listOf(true, false)) {
            assertEquals(
                UpNextDecision.Hidden,
                steps.upNext(facts().copy(cardTurnedOn = false), autoPlay, elapsedStart),
            )
        }
        // In an outro the countdown would have run out here; turned off, it never advances.
        assertEquals(
            UpNextDecision.Hidden,
            steps.upNext(outro.copy(positionMs = 75_000L, cardTurnedOn = false), true, elapsedStart),
        )
        // The end of the item goes on as autoplay says.
        assertEquals(AtEnd.NeedsAutoPlay(endedItemId = "a"), steps.atEnd("a", hasNextItem = true, nowMs = elapsedStart))
    }

    @Test
    fun `O8 with the card turned off, an outro skip to the next item follows autoplay`() {
        val (steps, _) = steps()
        val card =
            steps.upNext(
                facts(outroStartMs = 60_000L, positionMs = 60_000L).copy(cardTurnedOn = false),
                true,
                elapsedStart,
            )

        assertEquals(AfterOutroUpNext.AdvanceThroughPolicy, steps.afterOutroUpNext(card, "a", true))
    }

    // The outro skip: updateCurrentSegment's AutoSkip.

    @Test
    fun `O1 a skip to a position is done at once, whatever the sleep timer`() {
        val (steps, _) = steps()
        sleepTimer.set(SleepTimerOption.EndOfItem, nowMs = 0L, itemId = "a")

        assertEquals(
            OutroSkip.Skip(SkipTarget.SeekTo(30_000L)),
            steps.atOutroSkip(SkipTarget.SeekTo(30_000L), nowMs = elapsedStart),
        )
    }

    @Test
    fun `O2 the sleep timer takes an outro skip to the next item`() {
        val (steps, _) = steps()
        sleepTimer.set(SleepTimerOption.EndOfItem, nowMs = 0L, itemId = "a")

        assertEquals(OutroSkip.SleepTimerStops, steps.atOutroSkip(SkipTarget.NextItem, nowMs = elapsedStart))
    }

    @Test
    fun `O3 an outro skip to the next item updates the card first`() {
        val (steps, _) = steps()

        assertEquals(OutroSkip.UpdateUpNextFirst, steps.atOutroSkip(SkipTarget.NextItem, nowMs = elapsedStart))
    }

    @Test
    fun `O4 a card that counts down takes the outro over`() {
        val (steps, _) = steps()
        val card =
            steps.upNext(facts(outroStartMs = 60_000L, positionMs = 60_000L), true, elapsedStart)

        assertEquals(AfterOutroUpNext.CountdownTakesOver, steps.afterOutroUpNext(card, "a", true))
    }

    @Test
    fun `O5 a card without a countdown leaves the skip to autoplay, which is off`() {
        val (steps, _) = steps()
        val card =
            steps.upNext(facts(outroStartMs = 60_000L, positionMs = 60_000L), false, elapsedStart)

        assertEquals(AfterOutroUpNext.Skip(SkipTarget.EndItem), steps.afterOutroUpNext(card, "a", false))
    }

    @Test
    fun `O6 a cancelled card ends the item`() {
        val (steps, _) = steps()
        upNext.cancel("a")
        val card =
            steps.upNext(facts(outroStartMs = 60_000L, positionMs = 60_000L), true, elapsedStart)

        assertEquals(UpNextDecision.Hidden, card)
        assertEquals(
            AfterOutroUpNext.Skip(SkipTarget.EndItem),
            steps.afterOutroUpNext(card, itemId = "a", autoPlay = true),
        )
    }

    @Test
    fun `O7 automatic outro routes through the still watching policy`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 1)
        val card =
            steps.upNext(facts(outroStartMs = 60_000L, positionMs = 60_000L), true, elapsedStart)

        assertEquals(UpNextDecision.Hidden, card)
        assertEquals(AfterOutroUpNext.AdvanceThroughPolicy, steps.afterOutroUpNext(card, "a", true))
        assertEquals(0, tracker.currentAutoAdvanceCount)
        assertEquals(Advance.AskStillWatching(elapsedStart + PROMPT_SECONDS * 1000L),
            steps.advance(true, elapsedStart))
        assertEquals(1, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `O8 a countdown advance must not be handled twice`() {
        val (steps, tracker) = steps(autoAdvanceThreshold = 3)
        assertEquals(Advance.Next, steps.advance(true, elapsedStart))
        for (autoPlay in listOf(true, false)) {
            assertEquals(AfterOutroUpNext.AdvanceHandled,
                steps.afterOutroUpNext(UpNextDecision.Advance, "a", autoPlay))
        }
        assertEquals(1, tracker.currentAutoAdvanceCount)
    }

    @Test
    fun `O9 the outro decision respects the resolved autoplay preference`() {
        val (steps, _) = steps()
        assertEquals(AfterOutroUpNext.AdvanceThroughPolicy, steps.afterOutroUpNext(UpNextDecision.Hidden, "a", true))
        assertEquals(AfterOutroUpNext.Skip(SkipTarget.EndItem), steps.afterOutroUpNext(UpNextDecision.Hidden, "a", false))
    }

    @Test
    fun `late outro wait rejects stale context even with sleep timer`() {
        val (steps, _) = steps()
        sleepTimer.set(SleepTimerOption.EndOfItem, 0L, "b")
        assertEquals(EndOfItemSteps.OutroWait.Ignore, steps.afterOutroWait(false, true, nowMs = elapsedStart))
    }

    @Test
    fun `late outro wait gives timer precedence over paused intent`() {
        val (steps, _) = steps()
        assertEquals(OutroSkip.UpdateUpNextFirst, steps.atOutroSkip(SkipTarget.NextItem, nowMs = elapsedStart))
        sleepTimer.set(SleepTimerOption.EndOfItem, 0L, "a")
        assertEquals(EndOfItemSteps.OutroWait.SleepTimerStops, steps.afterOutroWait(true, false, nowMs = elapsedStart))
        sleepTimer.fire()
        assertEquals(EndOfItemSteps.OutroWait.SleepTimerStops, steps.afterOutroWait(true, true, nowMs = elapsedStart))
    }

    @Test
    fun `late outro wait only updates card with current playing intent`() {
        val (steps, _) = steps()
        assertEquals(EndOfItemSteps.OutroWait.Ignore, steps.afterOutroWait(true, false, nowMs = elapsedStart))
        assertEquals(EndOfItemSteps.OutroWait.UpdateCard, steps.afterOutroWait(true, true, nowMs = elapsedStart))
    }

    // Play after the sleep timer stopped at the end: continueAfterSleepTimerEnd.

    @Test
    fun `S1 play at the end of the same item goes on to the next one, autoplay unread`() {
        val (steps, _) = steps()

        assertTrue(steps.resumeAfterSleepTimer("a", "a", 98_000L, 100_000L, hasNextItem = true))
    }

    @Test
    fun `S2 play after a seek back of more than two seconds plays on`() {
        val (steps, _) = steps()

        assertFalse(steps.resumeAfterSleepTimer("a", "a", 97_999L, 100_000L, hasNextItem = true))
    }

    @Test
    fun `S3 play on another item plays on`() {
        val (steps, _) = steps()

        assertFalse(steps.resumeAfterSleepTimer("a", "b", 100_000L, 100_000L, hasNextItem = true))
    }

    @Test
    fun `S4 play at the end of the last item plays on`() {
        val (steps, _) = steps()

        assertFalse(steps.resumeAfterSleepTimer("a", "a", 100_000L, 100_000L, hasNextItem = false))
    }

    @Test
    fun `S5 play with an unknown duration plays on`() {
        val (steps, _) = steps()

        assertFalse(steps.resumeAfterSleepTimer("a", "a", 100_000L, null, hasNextItem = true))
    }

    private companion object {
        const val PROMPT_SECONDS = 30
        const val HOUR_MS = 3_600_000L
    }
}
