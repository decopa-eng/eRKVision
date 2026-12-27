package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.model.QualityNetwork
import dev.jdtech.jellyfin.testing.FakeNetworkConnectivity
import dev.jdtech.jellyfin.testing.FakePlayerSettings
import dev.jdtech.jellyfin.testing.asItemIdOrNull
import dev.jdtech.jellyfin.testing.fakeRole
import dev.jdtech.jellyfin.testing.kotlinName
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * CE (#766): the player decides who plays, with which cap, and which source plays. #970 (step 15):
 * over the settings port; which preference each setting is, is `AppPreferencesPlayerSettingsTest`'s
 * in `core`.
 */
class ResolvePlaybackTest {
    private val itemId = UUID.randomUUID().toString().toItemId()

    /** The arguments of each getPlaybackSources call, after the item id. */
    private val requests = mutableListOf<List<Any?>>()

    /** What getPlaybackSources answers. */
    private var answer: List<ItemSource> = emptyList()

    @Test
    fun `the engine comes from the backend preference`() {
        val resolve = resolve(FakePlayerSettings(backend = "mpv"))

        assertEquals(PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, true), resolve.localTarget())
    }

    @Test
    fun `the defaults are ExoPlayer with Dolby Vision direct play and no cap`() {
        val resolve = resolve()

        assertEquals(
            PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, true),
            resolve.localTarget(),
        )
        assertNull(resolve.maxBitrate())
    }

    @Test
    fun `an unknown backend value plays on ExoPlayer`() {
        val resolve = resolve(FakePlayerSettings(backend = "vlc"))

        assertEquals(PlayerEngineId.EXOPLAYER, resolve.localTarget().engine)
    }

    @Test
    fun `the Dolby Vision flag comes from its preference`() {
        val resolve = resolve(FakePlayerSettings(directPlayDolbyVision = false))

        assertEquals(false, resolve.localTarget().directPlayDolbyVision)
    }

    @Test
    fun `a cap of 0 means no cap`() {
        assertNull(resolve(caps(wifi = 0)).maxBitrate())
        assertEquals(8_000_000, resolve(caps(wifi = 8_000_000)).maxBitrate())
    }

    @Test
    fun `sources asks with the target and the cap the settings have`() {
        val settings =
            caps(wifi = 4_000_000).apply {
                backend = "mpv"
                directPlayDolbyVision = false
            }
        val resolve = resolve(settings)

        runBlocking { resolve.sources(itemId, "source".toMediaSourceId(), audioStreamIndex = 2) }

        assertEquals(
            listOf(
                listOf<Any?>(
                    PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, false),
                    "source",
                    2,
                    4_000_000,
                ),
            ),
            requests,
        )
    }

    @Test
    fun `sources passes no source, no audio and no cap when there are none`() {
        val resolve = resolve()

        runBlocking { resolve.sources(itemId) }

        assertEquals(
            listOf(
                listOf<Any?>(
                    PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, true),
                    null,
                    null,
                    null,
                ),
            ),
            requests,
        )
    }

    @Test
    fun `a finished download wins over the server's source`() {
        val download = source("source", ItemSourceType.LOCAL, "/films/film.mkv")
        val remote = source("source", ItemSourceType.REMOTE, "https://server/film")

        assertEquals(download, resolve().pick(listOf(remote, download), "source".toMediaSourceId()))
        assertEquals(download, resolve().pick(listOf(remote, download), null))
    }

    @Test
    fun `an unfinished download is skipped`() {
        val partial = source("source", ItemSourceType.LOCAL, "/films/film.mkv.download")
        val remote = source("source", ItemSourceType.REMOTE, "https://server/film")

        assertEquals(remote, resolve().pick(listOf(partial, remote), "source".toMediaSourceId()))
        assertNull(resolve().pick(listOf(partial), "source".toMediaSourceId()))
    }

    @Test
    fun `the source with the asked id plays, or the first one when none has it`() {
        val first = source("first", ItemSourceType.REMOTE, "https://server/first")
        val second = source("second", ItemSourceType.REMOTE, "https://server/second")

        assertEquals(second, resolve().pick(listOf(first, second), "second".toMediaSourceId()))
        assertEquals(first, resolve().pick(listOf(first, second), "other".toMediaSourceId()))
        assertEquals(first, resolve().pick(listOf(first, second), null))
    }

    @Test
    fun `no sources gives null`() {
        assertNull(resolve().pick(emptyList(), null))
        assertNull(resolve().pick(emptyList(), "source".toMediaSourceId()))
    }

    @Test
    fun `on Wi-Fi the Wi-Fi quality applies`() {
        val resolve = resolve(caps(wifi = 0, mobile = 4_000_000))

        assertEquals(QualityNetwork.WIFI, resolve.qualityNetwork())
        assertNull(resolve.maxBitrate())
    }

    @Test
    fun `on mobile data the mobile quality applies`() {
        val resolve = resolve(caps(wifi = 0, mobile = 4_000_000), network = QualityNetwork.MOBILE)

        assertEquals(QualityNetwork.MOBILE, resolve.qualityNetwork())
        assertEquals(4_000_000, resolve.maxBitrate())
        runBlocking { resolve.sources(itemId) }
        assertEquals(4_000_000, requests.single().last(), "the cap asked for")
    }

    @Test
    fun `the TV app keeps its one quality on a metered network`() {
        val resolve =
            resolve(
                caps(wifi = 8_000_000, mobile = 720_000),
                network = QualityNetwork.MOBILE,
                qualityPerNetwork = false,
            )

        assertEquals(QualityNetwork.WIFI, resolve.qualityNetwork())
        assertEquals(8_000_000, resolve.maxBitrate())
    }

    @Test
    fun `a cap given to sources wins over the setting`() {
        val resolve = resolve(caps(wifi = 8_000_000))

        runBlocking { resolve.sources(itemId, maxBitrate = 720_000) }
        runBlocking { resolve.sources(itemId, maxBitrate = 0) }

        assertEquals(listOf<Any?>(720_000, null), requests.map { it.last() }, "the caps asked for")
    }

    @Test
    fun `the stored cap is the one of the network asked for, whatever the network in use`() {
        val resolve =
            resolve(caps(wifi = 8_000_000, mobile = 720_000), network = QualityNetwork.MOBILE)

        assertEquals(8_000_000, resolve.storedMaxBitrate(QualityNetwork.WIFI))
        assertEquals(720_000, resolve.storedMaxBitrate(QualityNetwork.MOBILE))
    }

    @Test
    fun `the cap setting is the one of the network in use`() {
        fun settings() = caps(wifi = 8_000_000, mobile = 0)

        assertEquals(8_000_000, resolve(settings()).maxBitrateSetting())
        assertEquals(0, resolve(settings(), network = QualityNetwork.MOBILE).maxBitrateSetting())
        assertEquals(
            8_000_000,
            resolve(settings(), network = QualityNetwork.MOBILE, qualityPerNetwork = false)
                .maxBitrateSetting(),
        )
    }

    @Test
    fun `storing a cap writes the cap of the network asked for only`() {
        val settings = caps(wifi = 8_000_000)
        val resolve = resolve(settings)

        resolve.storeMaxBitrate(QualityNetwork.MOBILE, 720_000)

        assertEquals(
            mapOf(QualityNetwork.WIFI to 8_000_000, QualityNetwork.MOBILE to 720_000),
            settings.maxBitrates,
        )
        assertEquals(720_000, resolve.storedMaxBitrate(QualityNetwork.MOBILE))
        assertEquals(8_000_000, resolve.maxBitrateSetting(), "Wi-Fi in use: its cap is unchanged")

        resolve.storeMaxBitrate(QualityNetwork.WIFI, 0)

        assertEquals(
            mapOf(QualityNetwork.WIFI to 0, QualityNetwork.MOBILE to 720_000),
            settings.maxBitrates,
        )
        assertNull(resolve.maxBitrate())
        assertEquals(emptyList(), requests, "storing asks the server nothing")
    }

    @Test
    fun `the preferred audio language is the stored one, or null`() {
        assertNull(resolve().preferredAudioLanguage())
        assertEquals(
            "nld",
            resolve(FakePlayerSettings(preferredAudioLanguage = "nld")).preferredAudioLanguage(),
        )
    }

    @Test
    fun `sources returns the server's answer as it is`() {
        answer =
            listOf(
                source("second", ItemSourceType.REMOTE, "https://server/second"),
                source("first", ItemSourceType.LOCAL, "/films/first.mkv"),
            )

        assertEquals(answer, runBlocking { resolve().sources(itemId, "first".toMediaSourceId()) })
    }

    @Test
    fun `resolve asks once with the version and the cap, and gives the server's stream`() {
        val remote =
            source("source", ItemSourceType.REMOTE, "https://server/film")
                .copy(transcoded = true, playSessionId = "session")
        answer = listOf(source("other", ItemSourceType.REMOTE, "https://server/other"), remote)
        val resolve = resolve(caps(wifi = 8_000_000))

        val stream = runBlocking { resolve.resolve(itemId, "source".toMediaSourceId(), 720_000) }

        assertEquals(
            listOf(
                listOf<Any?>(
                    PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, true),
                    "source",
                    null,
                    720_000,
                ),
            ),
            requests,
        )
        assertEquals(ResolvedStream(remote, cap = 720_000), stream)
        assertEquals(false, stream?.downloaded)
        assertEquals("https://server/film", stream?.url)
        assertEquals(true, stream?.transcoded)
        assertEquals("session", stream?.playSessionId)
    }

    @Test
    fun `resolve asks with the cap of the network in use, and the original keeps a cap of 0`() {
        answer = listOf(source("source", ItemSourceType.REMOTE, "https://server/film"))

        val mobile = runBlocking {
            resolve(caps(wifi = 0, mobile = 720_000), network = QualityNetwork.MOBILE)
                .resolve(itemId)
        }
        val original = runBlocking { resolve(caps(wifi = 0)).resolve(itemId) }

        assertEquals(listOf<Any?>(720_000, null), requests.map { it.last() }, "the caps asked for")
        assertEquals(720_000, mobile?.cap)
        assertEquals(0, original?.cap)
        assertNull(original?.playSessionId)
    }

    @Test
    fun `a finished download resolves with no cap, though the request had one`() {
        val download = source("source", ItemSourceType.LOCAL, "/films/film.mkv")
        answer = listOf(source("source", ItemSourceType.REMOTE, "https://server/film"), download)

        val stream = runBlocking { resolve().resolve(itemId, maxBitrate = 4_000_000) }

        assertEquals(4_000_000, requests.single().last())
        assertEquals(ResolvedStream(download, cap = null), stream)
        assertEquals(true, stream?.downloaded)
        assertEquals("/films/film.mkv", stream?.url)
    }

    @Test
    fun `nothing to play resolves to null`() {
        answer = listOf(source("source", ItemSourceType.LOCAL, "/films/film.mkv.download"))

        assertNull(runBlocking { resolve().resolve(itemId) })
        assertEquals(1, requests.size)
    }

    @Test
    fun `sources asked for ahead resolve without a request`() {
        val remote = source("second", ItemSourceType.REMOTE, "https://server/second")
        val sources = listOf(source("first", ItemSourceType.REMOTE, "https://server/first"), remote)

        val stream = resolve().resolved(sources, "second".toMediaSourceId(), 4_000_000)

        assertEquals(ResolvedStream(remote, cap = 4_000_000), stream)
        assertNull(resolve().resolved(emptyList(), null, 4_000_000))
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `engine change requests exact version audio and cap without rewriting settings`() {
        val settings = caps(wifi = 8_000_000).apply { backend = "exoplayer" }
        val resolve = resolve(settings)
        val exact = source("source", ItemSourceType.REMOTE, "https://server/film")
            .copy(transcoded = true, playSessionId = "new-session")
        answer = listOf(source("other", ItemSourceType.REMOTE, "https://server/other"), exact)
        val target = PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, false)
        val result = runBlocking {
            resolve.resolveRemoteForEngineChange(itemId, exact.id, target, 2, 720_000)
        }
        assertEquals(ResolvedStream(exact, 720_000), result)
        assertEquals(listOf(listOf<Any?>(target, "source", 2, 720_000)), requests)
        assertEquals("exoplayer", settings.backend)
        assertEquals(8_000_000, settings.maxBitrates[QualityNetwork.WIFI])
        assertEquals(PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, true), resolve.localTarget())
    }

    @Test
    fun `engine change rejects missing ambiguous and local versions`() {
        val exact = source("source", ItemSourceType.REMOTE, "https://server/film")
        val other = source("other", ItemSourceType.REMOTE, "https://server/other")
        val local = source("source", ItemSourceType.LOCAL, "/films/film.mkv")
        val target = PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, false)
        val resolve = resolve()
        for (sources in listOf(emptyList(), listOf(other), listOf(local),
            listOf(local, exact), listOf(exact, exact.copy(path = "https://server/duplicate")),
            listOf(exact.copy(path = "")))) {
            answer = sources
            assertNull(runBlocking { resolve.resolveRemoteForEngineChange(itemId, exact.id, target, null, 0) })
        }
        assertEquals(6, requests.size)
    }

    @Test
    fun `engine change keeps original quality and no explicit audio when requested`() {
        val exact = source("source", ItemSourceType.REMOTE, "https://server/film")
        answer = listOf(exact)
        val target = PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, true)
        val result = runBlocking { resolve().resolveRemoteForEngineChange(itemId, exact.id, target, null, 0) }
        assertEquals(ResolvedStream(exact, 0), result)
        assertEquals(listOf(listOf<Any?>(target, "source", null, null)), requests)
    }

    @Test
    fun `invalid engine change request does not ask the server`() {
        val resolve = resolve()
        val id = "source".toMediaSourceId()
        val target = PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, false)
        assertFailsWith<IllegalArgumentException> {
            runBlocking { resolve.resolveRemoteForEngineChange(itemId, id, target, null, -1) }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking { resolve.resolveRemoteForEngineChange(itemId, id, target, -1, 0) }
        }
        assertEquals(emptyList(), requests)
    }

    private fun caps(wifi: Int, mobile: Int? = null) =
        FakePlayerSettings(
            maxBitrates =
                listOfNotNull(
                        QualityNetwork.WIFI to wifi,
                        mobile?.let { QualityNetwork.MOBILE to it },
                    )
                    .toMap()
                    .toMutableMap(),
        )

    private fun resolve(
        settings: FakePlayerSettings = FakePlayerSettings(),
        network: QualityNetwork = QualityNetwork.WIFI,
        qualityPerNetwork: Boolean = true,
    ): ResolvePlayback {
        val media =
            fakeRole<PlaybackMedia> { _, method, args ->
                when (method.kotlinName) {
                    "getPlaybackSources" -> {
                        assertEquals(itemId, args[0].asItemIdOrNull())
                        // The last argument is the continuation.
                        requests += args.toList().subList(1, args.size - 1)
                        answer
                    }
                    else -> error("Unexpected call to ${method.kotlinName}")
                }
            }
        return ResolvePlayback(media, settings, FakeNetworkConnectivity(network), qualityPerNetwork)
    }

    private fun source(id: String, type: ItemSourceType, path: String) =
        ItemSource(
            id = id.toMediaSourceId(),
            name = id,
            type = type,
            path = path,
            size = 0L,
            mediaStreams = emptyList(),
        )
}
