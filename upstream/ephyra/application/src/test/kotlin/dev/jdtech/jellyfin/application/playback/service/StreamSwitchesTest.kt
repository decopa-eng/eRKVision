package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.settings.port.PlayerSettings
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.playback.model.QualityNetwork
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import dev.jdtech.jellyfin.testing.FakeNetworkConnectivity
import dev.jdtech.jellyfin.testing.FakePlayerSettings
import dev.jdtech.jellyfin.testing.FakeRoles
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test

/**
 * CE (#726): quality and audio switches that overlap. Every stream request waits until the test
 * answers it ([answer], [fail]), in any order; the switches run on [Dispatchers.Unconfined], so an
 * answer runs the switch on to its next request or its end before it returns.
 *
 * #970 (step 18): moved from `player/local` with the service. The player's items are [Stream]s
 * here, and the caps per network are [FakePlayerSettings]'s, stored through [ResolvePlayback] on
 * the network [FakeNetworkConnectivity] is on (CE #837), as the view model's host stored them.
 */
class StreamSwitchesTest {
    private val e1 = UUID.randomUUID().toString().toItemId()
    private val e2 = UUID.randomUUID().toString().toItemId()
    private val e3 = UUID.randomUUID().toString().toItemId()
    private val playingAudio = StoredChoice(language = "eng", title = null, positionInLanguage = 0)

    /** A player's item: what it was asked for with is in its [url]. */
    private data class Stream(val itemId: ItemId, val url: String, val audio: Int?)

    /** The queue: e2 plays, at 0 (original quality), with its default audio track. */
    private var queue = listOf(e1, e2, e3).map { item(it, bitrate = 0, audio = null) }

    /** The network in use, and the quality setting of each (CE #837). */
    private val connectivity = FakeNetworkConnectivity(QualityNetwork.WIFI)
    private val stored = FakePlayerSettings()
    private val settingChanges = mutableListOf<Int>()
    private val settings =
        object : PlayerSettings by stored {
            override fun setMaxBitrate(network: QualityNetwork, bitrate: Int) {
                settingChanges += bitrate
                stored.setMaxBitrate(network, bitrate)
            }
        }

    /** The quality setting of the network in use. */
    private var setting: Int
        get() = stored.maxBitrate(connectivity.network)
        set(value) {
            stored.maxBitrates[connectivity.network] = value
        }

    /** The quality the player shows as playing. */
    private var shown = 0
    private val swaps = mutableListOf<List<Stream>>()
    private val errors = mutableListOf<Exception>()
    private val forgotten = mutableListOf<ItemId>()

    /** A stream request on its way: for [item], under [bitrate], with [pickedAudio]. */
    private class Request(
        val item: Stream,
        val bitrate: Int,
        val playingAudio: StoredChoice?,
        val pickedAudio: Int?,
        val response: CompletableDeferred<Stream> = CompletableDeferred(),
    )

    private val requests = mutableListOf<Request>()
    private var nonCooperativeRequests = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val switches =
        StreamSwitches(
            scope,
            ResolvePlayback(
                FakeRoles(PlaybackMedia::class) { _, method, _ -> error("Unexpected $method") }
                    .role<PlaybackMedia>(),
                settings,
                connectivity,
                qualityPerNetwork = true,
            ),
            playingBitrate = 0,
            object : StreamSwitches.Host<Stream> {
                override fun idOf(item: Stream) = item.itemId

                override fun queue() = queue

                override fun playing() = StreamSwitches.Playing(e2, playingAudio)

                override fun forget(itemId: ItemId) {
                    forgotten += itemId
                }

                override suspend fun recreate(
                    item: Stream,
                    bitrate: Int,
                    playingAudio: StoredChoice?,
                    pickedAudio: Int?,
                ): Stream {
                    val request = Request(item, bitrate, playingAudio, pickedAudio)
                    requests += request
                    return if (nonCooperativeRequests) {
                        withContext(NonCancellable) { request.response.await() }
                    } else request.response.await()
                }

                override fun showBitrate(bitrate: Int) {
                    shown = bitrate
                }

                override fun swapIn(rebuilt: List<Stream>) {
                    swaps += rebuilt
                    queue = rebuilt
                }

                override fun failed(error: Exception) {
                    errors += error
                }
            },
        )

    private fun item(id: ItemId, bitrate: Int, audio: Int?) =
        Stream(itemId = id, url = "http://server/$id?bitrate=$bitrate&audio=$audio", audio = audio)

    /** The server answers the oldest open request of the switch that asked under [bitrate]. */
    private fun answer(bitrate: Int) {
        val request = requests.first { !it.response.isCompleted && it.bitrate == bitrate }
        request.response.complete(
            item(request.item.itemId, request.bitrate, request.pickedAudio ?: request.item.audio),
        )
    }

    /** Answers every open request asked under [bitrate], also the ones the answers lead to. */
    private fun answerAll(bitrate: Int) {
        while (requests.any { !it.response.isCompleted && it.bitrate == bitrate }) answer(bitrate)
    }

    /** The server fails the newest open request asked under [bitrate]. */
    private fun fail(bitrate: Int) {
        requests
            .last { !it.response.isCompleted && it.bitrate == bitrate }
            .response
            .completeExceptionally(IllegalStateException("server error"))
    }

    /** The cap and audio track each item of the last swapped-in queue was requested with. */
    private fun lastSwap() = swaps.last().map { it.url.substringAfter('?') }

    @Test
    fun `a second quality switch wins when the first one's streams come in last`() {
        switches.selectBitrate(360)
        // e1 and e2 come in, e3 is asked for under 360.
        answer(360)
        answer(360)
        switches.selectBitrate(720)

        answerAll(720)
        answer(360)

        assertEquals(1, swaps.size, "queues swapped in")
        assertEquals(List(3) { "bitrate=720&audio=null" }, lastSwap(), "the streams that play")
        assertEquals(720, setting, "the quality setting")
    }

    @Test
    fun `a failed older switch does not roll the newer one back`() {
        switches.selectBitrate(360)
        switches.selectBitrate(720)

        fail(360)
        answerAll(720)

        assertEquals(emptyList(), errors, "errors shown")
        assertEquals(listOf(360, 720), settingChanges, "the quality setting's changes")
        assertEquals(List(3) { "bitrate=720&audio=null" }, lastSwap(), "the streams that play")
    }

    @Test
    fun `a failed switch rolls back to the quality that plays`() {
        switches.selectBitrate(360)
        answerAll(360)
        // An audio pick cancels the next quality switch, then fails: 360 plays, not 720.
        switches.selectBitrate(720)
        switches.selectAudio(e2, streamIndex = 2, playingIndex = null)

        fail(720)

        assertEquals(1, errors.size, "errors shown")
        assertEquals(360, setting, "the quality setting")
        assertEquals(List(3) { "bitrate=360&audio=null" }, lastSwap(), "the streams that play")
    }

    @Test
    fun `a quality switch after an audio pick keeps the pick`() {
        switches.selectAudio(e2, streamIndex = 2, playingIndex = null)
        switches.selectBitrate(360)

        answerAll(0)
        answerAll(360)

        assertEquals(1, swaps.size, "queues swapped in")
        assertEquals(
            listOf("bitrate=360&audio=null", "bitrate=360&audio=2", "bitrate=360&audio=null"),
            lastSwap(),
            "the streams that play",
        )
    }

    @Test
    fun `the playing item keeps its track on a quality switch`() {
        switches.selectBitrate(360)
        answerAll(360)

        assertEquals(
            listOf(null, playingAudio, null),
            requests.map { it.playingAudio },
            "the playing track, asked for each item",
        )
    }

    @Test
    fun `picking the playing track again undoes a pick on its way`() {
        switches.selectAudio(e2, streamIndex = 2, playingIndex = 1)
        switches.selectAudio(e2, streamIndex = 1, playingIndex = 1)

        answerAll(0)

        assertEquals("bitrate=0&audio=1", lastSwap()[1], "e2's stream")
    }

    @Test
    fun `closing the player during a switch changes no setting`() {
        switches.selectBitrate(360)
        answer(360)

        scope.cancel()

        assertEquals(listOf(360), settingChanges, "the quality setting's changes")
        assertEquals(emptyList(), errors, "errors shown")
        assertEquals(emptyList(), swaps, "queues swapped in")
    }

    @Test
    fun `a cancelled switch still forgets the items that left the queue`() {
        switches.selectBitrate(360)
        answer(360) // e1
        // A jump in the queue replaces it meanwhile.
        queue = listOf(item(e3, bitrate = 0, audio = null))

        switches.selectBitrate(720)

        assertEquals(listOf(e1), forgotten, "items forgotten")
    }

    @Test
    fun `following the network asks for the queue under its cap and stores nothing`() {
        // CE (#837): the setting of the network in use is 720; the player moved on to an item
        // asked for under 0.
        switches.followBitrate(720)
        answerAll(720)

        assertEquals(List(3) { "bitrate=720&audio=null" }, lastSwap(), "the streams that play")
        assertEquals(720, shown, "the quality shown")
        assertEquals(emptyList(), settingChanges, "the quality setting's changes")
    }

    @Test
    fun `a failed follow stores nothing`() {
        switches.followBitrate(720)
        fail(720)

        assertEquals(1, errors.size, "errors shown")
        assertEquals(0, shown, "the quality shown")
        assertEquals(emptyList(), settingChanges, "the quality setting's changes")
    }

    @Test
    fun `a pick after a follow is stored and wins`() {
        switches.followBitrate(720)
        switches.selectBitrate(360)
        answerAll(720)
        answerAll(360)

        assertEquals(1, swaps.size, "queues swapped in")
        assertEquals(List(3) { "bitrate=360&audio=null" }, lastSwap(), "the streams that play")
        assertEquals(listOf(360), settingChanges, "the quality setting's changes")
    }

    @Test
    fun `following again while that follow is on its way asks once`() {
        switches.followBitrate(720)
        switches.followBitrate(720)
        answerAll(720)

        assertEquals(3, requests.size, "stream requests")
    }

    @Test
    fun `a failed pick puts back the setting of its own network`() {
        // CE (#837): the queue plays at 0 (asked for on Wi-Fi); the network is mobile data now,
        // whose setting is 720.
        setting = 720
        switches.selectBitrate(1500)
        fail(1500)

        assertEquals(720, setting, "the mobile-data setting")
        assertEquals(0, shown, "the quality shown")
    }

    @Test
    fun `picking the quality that plays stores it`() {
        // CE (#837): on mobile data (setting 720) the queue plays at 0; picking 0 keeps it there.
        setting = 720
        switches.selectBitrate(0)

        assertEquals(emptyList(), requests, "stream requests")
        assertEquals(listOf(0), settingChanges, "the quality setting's changes")
    }

    @Test
    fun `an item asked for under another cap shows that cap and a failed pick goes back to it`() {
        switches.playingAt(720)
        assertEquals(720, shown, "the quality shown")

        switches.selectBitrate(360)
        fail(360)

        assertEquals(720, shown, "the quality shown after the failed pick")
    }

    @Test
    fun `a failed pick puts back each network's own setting`() {
        stored.maxBitrates[QualityNetwork.MOBILE] = 720
        switches.selectBitrate(360)
        // The network changes and the user picks again before the first switch is in.
        connectivity.network = QualityNetwork.MOBILE
        switches.selectBitrate(1500)
        fail(1500)

        assertEquals(
            mapOf(QualityNetwork.WIFI to 0, QualityNetwork.MOBILE to 720),
            stored.maxBitrates,
            "the settings",
        )
    }

    @Test
    fun `a follow keeps the pick it cancels, also when it fails`() {
        switches.selectBitrate(360)
        switches.followBitrate(720)
        fail(720)

        assertEquals(360, setting, "the quality setting")
        assertEquals(0, shown, "the quality shown")
    }

    @Test
    fun `a failed switch goes back to the cap of an item that started meanwhile`() {
        switches.selectBitrate(360)
        switches.playingAt(720)
        fail(360)

        assertEquals(720, shown, "the quality shown")
    }

    @Test
    fun `playingAt changes nothing while a switch is on its way`() {
        switches.selectBitrate(360)
        switches.playingAt(720)
        answerAll(360)

        assertEquals(360, shown, "the quality shown")
        assertEquals(List(3) { "bitrate=360&audio=null" }, lastSwap(), "the streams that play")
    }

    // #970 (step 18): what the view model's followNetworkQuality decided, now itemPlays.

    @Test
    fun `an item asked for under the setting of the network in use shows its cap`() {
        setting = 720

        assertNull(switches.itemPlays(e1, streamCap = 720), "the queue asked for again")
        assertEquals(720, shown, "the quality shown")
        assertEquals(emptyList(), requests, "stream requests")
    }

    @Test
    fun `an item asked for on the other network has the queue asked for again`() {
        // The item was asked for under 0 on Wi-Fi; on mobile data the setting is 720.
        stored.maxBitrates[QualityNetwork.MOBILE] = 720
        connectivity.network = QualityNetwork.MOBILE

        assertEquals(720, switches.itemPlays(e2, streamCap = 0), "the queue asked for again")
        answerAll(720)

        assertEquals(List(3) { "bitrate=720&audio=null" }, lastSwap(), "the streams that play")
        assertEquals(720, shown, "the quality shown")
        assertEquals(emptyList(), settingChanges, "the quality setting's changes")
    }

    @Test
    fun `the same item again is not looked at, so a reload during an item keeps its stream`() {
        assertNull(switches.itemPlays(e2, streamCap = 0))
        // The network changes during the item, and the player reports it again (a reload).
        setting = 720

        assertNull(switches.itemPlays(e2, streamCap = 0), "the queue asked for again")
        assertEquals(emptyList(), requests, "stream requests")
    }

    @Test
    fun `a download has no cap to follow`() {
        setting = 720

        assertNull(switches.itemPlays(e1, streamCap = null), "the queue asked for again")
        assertEquals(0, shown, "the quality shown")
        assertEquals(emptyList(), requests, "stream requests")
    }

    @Test
    fun `an item after a download is looked at again`() {
        setting = 720
        switches.itemPlays(e1, streamCap = null)

        assertEquals(720, switches.itemPlays(e2, streamCap = 0), "the queue asked for again")
    }

    @Test fun replacementCancelsOldAudioAndPreservesExplicitQualityPreference() {
        switches.selectAudio(e2, streamIndex = 7, playingIndex = null)
        switches.selectBitrate(360)
        queue = listOf(item(e2, bitrate = 360, audio = null))
        switches.onQueueReplaced(360)
        answerAll(0)
        answerAll(360)

        assertEquals(emptyList(), swaps)
        assertEquals(emptyList(), errors)
        assertEquals(360, setting)
        assertEquals(360, shown)
        switches.selectBitrate(720)
        answerAll(720)
        assertEquals(listOf("bitrate=720&audio=null"), lastSwap())
        assertEquals(null, requests.last().pickedAudio)
    }

    @Test fun retiredNonCooperativeRequestCannotForgetReplacementReservationsOrPublish() {
        nonCooperativeRequests = true
        switches.selectBitrate(360)
        answer(360)
        switches.onQueueReplaced(0)
        queue = listOf(item(e3, bitrate = 0, audio = null))
        nonCooperativeRequests = false
        answerAll(360)

        assertEquals(emptyList(), forgotten)
        assertEquals(emptyList(), swaps)
        assertEquals(emptyList(), errors)
        assertEquals(360, setting)
        assertEquals(0, shown)
    }

    @Test fun replacementOfSameItemReevaluatesNetworkCap() {
        switches.itemPlays(e2, streamCap = 0)
        setting = 720
        switches.onQueueReplaced(0)
        assertEquals(720, switches.itemPlays(e2, streamCap = 0))
        answerAll(720)
        assertEquals(720, shown)
        assertEquals(1, swaps.size)
    }

    @Test fun closingSessionFencesNonCooperativeRebuildAndReservationCleanup() {
        nonCooperativeRequests = true
        switches.selectBitrate(360)
        answer(360)
        switches.close()
        switches.close()
        queue = listOf(item(e3, bitrate = 0, audio = null))
        nonCooperativeRequests = false
        answerAll(360)
        assertEquals(emptyList(), swaps)
        assertEquals(emptyList(), forgotten)
        assertEquals(emptyList(), errors)
        assertEquals(360, setting)
        assertEquals(listOf(360), settingChanges)
        scope.cancel()
    }

    @Test fun closedSessionRejectsLateQualityAudioAndNetworkCommands() {
        switches.close()
        switches.selectBitrate(720)
        switches.selectAudio(e2, streamIndex = 7, playingIndex = null)
        switches.followBitrate(1080)
        switches.playingAt(360)
        switches.onQueueReplaced(1500)
        assertNull(switches.itemPlays(e2, streamCap = 720))
        assertEquals(emptyList(), requests)
        assertEquals(emptyList(), settingChanges)
        assertEquals(emptyList(), swaps)
        assertEquals(emptyList(), errors)
        assertEquals(0, shown)
        scope.cancel()
    }
}
