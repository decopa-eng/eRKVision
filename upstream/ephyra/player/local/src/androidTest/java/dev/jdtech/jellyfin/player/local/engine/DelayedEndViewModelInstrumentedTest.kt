package dev.jdtech.jellyfin.player.local.engine

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.SurfaceHolder
import androidx.media3.common.C
import androidx.annotation.OptIn
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.device.port.NetworkSignals
import dev.jdtech.jellyfin.application.log.port.AppLog
import dev.jdtech.jellyfin.application.log.service.PlaybackLog
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.playback.port.PlaybackReports
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.application.playback.service.PlaybackEvents
import dev.jdtech.jellyfin.application.playback.service.PlaybackReporter
import dev.jdtech.jellyfin.application.playback.service.ResolvePlayback
import dev.jdtech.jellyfin.application.server.port.CurrentAccount
import dev.jdtech.jellyfin.application.settings.port.MediaSegmentSettings
import dev.jdtech.jellyfin.application.settings.port.PlayerSettings
import dev.jdtech.jellyfin.application.settings.port.StillWatchingSettings
import dev.jdtech.jellyfin.domain.catalog.model.*
import dev.jdtech.jellyfin.domain.common.model.*
import dev.jdtech.jellyfin.domain.playback.model.*
import dev.jdtech.jellyfin.domain.playback.port.DeviceCodecs
import dev.jdtech.jellyfin.player.local.*
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.player.local.engine.exo.ExoEngine
import dev.jdtech.jellyfin.player.local.engine.mpv.MpvEngine
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import androidx.media3.exoplayer.ExoPlayer
import dev.jdtech.jellyfin.player.local.presentation.AndroidPlayerMediaSessions
import dev.jdtech.jellyfin.player.local.presentation.PlayerEvents
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.http.MediaHttpClient
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.presentation.enums.AppVariant
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith

/** Real ViewModel, selected production engine and MediaSession; catalog/account/media/report ports are synthetic.
 * No injected player callbacks, private state mutation, or HTTP timeout assumption. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class DelayedEndViewModelInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = inst.runOnMainSync { action() }
    private fun await(label: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            var ok = false
            main { ok = predicate() }
            if (ok) return
            Thread.sleep(50)
        }
        error("Timeout: $label")
    }

    @Test fun delayedTrueWithoutInterventionAdvances() = scenario("control", true, false)
    @Test fun delayedTrueAfterReplayDoesNotAdvance() = scenario("replay_true", true, true)
    @Test fun delayedFalseAfterReplayDoesNotClose() = scenario("replay_false", false, true)

    @Test fun delayedTrueAfterReplayThenPauseDoesNotAdvance() =
        scenario("paused_true", true, true, pauseReplay = true)
    @Test fun delayedFalseAfterReplayThenPauseDoesNotClose() =
        scenario("paused_false", false, true, pauseReplay = true)
    @Test fun releaseCancelsPendingEndDecision() =
        scenario("release", true, false, releaseDuringWait = true)

    @Test fun lateFirstVisitSegmentsCannotOverwriteNewVisit() =
        scenario("segments_aba", false, false, metadataMode = true)
    @Test fun releaseCancelsPendingSegmentLoad() =
        scenario("segments_release", false, false, metadataMode = true, releaseMetadata = true)

    @Test fun pausedClosingOutroRetriesOnlyAfterResume() =
        scenario("outro_pause", true, false, outroMode = true)
    @Test fun replacedStreamRejectsPendingOutroDecision() =
        scenario("outro_replace", true, false, outroMode = true, replaceStream = true)

    private fun scenario(
        label: String, preference: Boolean, replay: Boolean,
        pauseReplay: Boolean = false, releaseDuringWait: Boolean = false,
        metadataMode: Boolean = false, releaseMetadata: Boolean = false,
        outroMode: Boolean = false, replaceStream: Boolean = false,
    ) {
        check(!replaceStream || outroMode)
        check(!outroMode || (!metadataMode && !replay && !releaseDuringWait && preference))
        check(!releaseMetadata || metadataMode)
        check(!metadataMode || (!replay && !releaseDuringWait))
        check(!pauseReplay || replay)
        check(!releaseDuringWait || !replay)
        val backend = InstrumentationRegistry.getArguments().getString("delayedEndEngine", "exoplayer")
        check(backend == "exoplayer" || backend == "mpv")
        val mpv = backend == "mpv"
        val app = inst.targetContext.applicationContext as Application
        val file = File.createTempFile("delayed-end-", ".mp4", app.cacheDir)
        val replacement = File(app.cacheDir, file.nameWithoutExtension + "-replacement.mp4")
        val outro = Segment(SegmentType.OUTRO, 4000L, 24000L)
        val outroLoads = mutableListOf<ItemId>()
        val replacementRequests = CopyOnWriteArrayList<ItemId>()
        var cap = 0
        val requestEntered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Boolean>()
        val responseReturned = CompletableDeferred<Unit>()
        val requestCancelled = CompletableDeferred<Unit>()
        // Distinct segment types and end positions, in the PlaybackMedia port's milliseconds.
        val oldA = Segment(SegmentType.INTRO, 1000L, 6000L)
        val newA = Segment(SegmentType.RECAP, 1000L, 9000L)
        val segmentB = Segment(SegmentType.PREVIEW, 1000L, 7000L)
        val segmentGates = List(3) { CompletableDeferred<List<Segment>>() }
        val segmentRequests = mutableListOf<ItemId>()
        val segmentReturns = mutableListOf<Int>()
        val segmentCancellations = mutableListOf<Int>()
        val events = CopyOnWriteArrayList<PlayerEvents>()
        val stops = CopyOnWriteArrayList<ItemId>()
        val transitions = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val prefsName = "ci-delayed-end-" + UUID.randomUUID()
        val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val account = object : CurrentAccount {
            override suspend fun getServerInfo() = error("unexpected server info")
            override fun getUserId() = "00000000-0000-0000-0000-000000000009".toUserId()
            override suspend fun refreshCurrentUserImage() = error("unexpected image")
            override suspend fun autoPlayNextEpisode(): Boolean {
                check(requestEntered.complete(Unit))
                val answer = try { response.await() } catch (e: CancellationException) {
                    check(requestCancelled.complete(Unit))
                    throw e
                }
                check(responseReturned.complete(Unit))
                return answer
            }
        }
        val settings = object : PlayerSettings {
            override val backend = if (mpv) "mpv" else "exoplayer"
            override val backgroundAudio = false
            override val autoPlayNext = AutoPlayNextSetting.SERVER
            override val upNextCard = false
            override val trickplay = false
            override val matchRefreshRate = false
            override val directPlayDolbyVision = false
            override val preferredAudioLanguage: String? = null
            override val preferOriginalAudioLanguage = false
            override fun maxBitrate(network: QualityNetwork) = cap
            override fun setMaxBitrate(network: QualityNetwork, bitrate: Int) {
                check(replaceStream)
                check(bitrate == 0 || bitrate == 1_000_000)
                cap = bitrate
            }
        }
        val connectivity = object : NetworkConnectivity {
            override fun isOnline() = true
            override fun isMetered() = false
            override fun isRoaming() = false
        }
        val http = OkHttpClient()
        val source = ItemSource(
            id = "00000000-0000-0000-0000-000000000008".toMediaSourceId(),
            name = "synthetic AVC", type = ItemSourceType.REMOTE,
            path = Uri.fromFile(file).toString(), size = 0, mediaStreams = emptyList(),
            runtimeTicks = 240_000_000L,
        )
        val series = "00000000-0000-0000-0000-000000000003".toItemId()
        val season = "00000000-0000-0000-0000-000000000004".toItemId()
        val episodes = (1..2).map { index ->
            Episode(id = ("00000000-0000-0000-0000-00000000000" + index).toItemId(),
                name = "Episode $index", originalTitle = null, overview = "",
                indexNumber = index, indexNumberEnd = null, parentIndexNumber = 1,
                sources = listOf(source), played = false, favorite = false, canPlay = true,
                canDownload = false, runtimeTicks = 240_000_000L, playbackPositionTicks = 0,
                premiereDate = null, seriesId = series, seriesName = "Synthetic series",
                seasonId = season, seasonName = "Season 1", communityRating = null,
                people = emptyList(), images = ItemImages(), chapters = emptyList(), trickplayInfo = null)
        }
        val first = episodes.first().id.asString()
        val second = episodes.last().id.asString()
        val catalog = object : ItemCatalog {
            override suspend fun getItem(itemId: ItemId) = episodes.singleOrNull { it.id == itemId }
            override suspend fun getEpisode(itemId: ItemId) = episodes.single { it.id == itemId }
            override suspend fun getMovie(itemId: ItemId): Movie = error("unexpected movie")
            override suspend fun getShow(itemId: ItemId): Show = error("unexpected show")
            override suspend fun getSeason(itemId: ItemId): Season = error("unexpected season")
            override suspend fun getSeasons(seriesId: ItemId, offline: Boolean): List<Season> = emptyList()
            override suspend fun getEpisodes(seriesId: ItemId, seasonId: ItemId?,
                fields: Set<EpisodeField>?, startItemId: ItemId?, limit: Int?, offline: Boolean): List<Episode> {
                check(seriesId == series && seasonId == season)
                return episodes
            }
            override suspend fun getNextUp(seriesId: ItemId?) = episodes.take(1)
            override suspend fun getPerson(personId: ItemId): Person = error("unexpected person")
            override suspend fun getPersonItems(personIds: List<ItemId>, includeTypes: List<ItemKind>?,
                recursive: Boolean, limit: Int?): List<Item> = error("unexpected person items")
            override fun seasonBackdropUrl(seasonId: ItemId): String? = null
        }
        val media = object : PlaybackMedia {
            override suspend fun getMediaSources(itemId: ItemId, includePath: Boolean,
                transcodeDolbyVision: Boolean, maxBitrate: Int?): List<ItemSource> = error("unexpected download")
            override suspend fun getPlaybackSources(itemId: ItemId, target: PlaybackTarget,
                mediaSourceId: MediaSourceId?, audioStreamIndex: Int?, maxBitrate: Int?): List<ItemSource> {
                check(episodes.any { it.id == itemId })
                if (replaceStream && maxBitrate == 1_000_000) {
                    replacementRequests.add(itemId)
                    return listOf(source.copy(path = Uri.fromFile(replacement).toString()))
                }
                return listOf(source)
            }
            override suspend fun getSegments(itemId: ItemId): List<Segment> {
                if (outroMode) {
                    outroLoads.add(itemId)
                    return if (itemId == episodes.first().id) listOf(outro) else emptyList()
                }
                if (!metadataMode) return emptyList()
                val index = segmentRequests.size
                segmentRequests.add(itemId)
                check(index < segmentGates.size)
                check(itemId == if (index == 1) episodes.last().id else episodes.first().id)
                val result = try { segmentGates[index].await() } catch (e: CancellationException) {
                    segmentCancellations.add(index)
                    throw e
                }
                segmentReturns.add(index)
                return result
            }
            override suspend fun getTrickplayData(itemId: ItemId, width: Int, index: Int,
                mediaSourceId: MediaSourceId?): ByteArray? = error("unexpected trickplay")
            override fun chapterImageUrl(itemId: ItemId, chapterIndex: Int, tag: String): String? = null
        }
        val tracks = object : SeriesTrackPreferences {
            override suspend fun getSeriesTrackPreferences(seriesId: ItemId): List<SeriesTrackPreference> = emptyList()
            override suspend fun saveSeriesTrackPreference(preference: SeriesTrackPreference) = Unit
        }
        val reports = object : PlaybackReports {
            override suspend fun postPlaybackStart(itemId: ItemId, positionTicks: Long?, transcoded: Boolean) = Unit
            override suspend fun postPlaybackStop(itemId: ItemId, positionTicks: Long, playedPercentage: Int?) {
                stops.add(itemId)
            }
            override suspend fun postPlaybackProgress(itemId: ItemId, positionTicks: Long,
                isPaused: Boolean, transcoded: Boolean) = Unit
        }
        val playbackEvents = PlaybackEvents()
        val resolve = ResolvePlayback(media, settings, connectivity, false)
        var activity: DisplayFixtureActivity? = null
        var surfaceCreated = false
        var firstFrame = false
        var store: PlaybackSessionStore? = null
        try {
            inst.context.assets.open("matched-avc.mp4").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            if (replaceStream) file.copyTo(replacement)
            val window = inst.startActivitySync(Intent(inst.targetContext, DisplayFixtureActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DisplayFixtureActivity
            activity = window
            lateinit var vm: PlayerViewModel
            lateinit var surface: SurfaceView
            var naturalEnds = 0
            main {
                val sessionStore = PlaybackSessionStore().also { store = it }
                val factory = object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T {
                        check(modelClass == PlayerViewModel::class.java)
                        return PlayerViewModel(
                            device = AndroidPlayerDevice(app), texts = AndroidPlayerTexts(app),
                            mediaSessions = AndroidPlayerMediaSessions(app),
                            playlistManager = PlaylistManager(catalog, tracks, resolve),
                            media = media, savedTrackPreferences = tracks, account = account,
                            playerSettings = settings,
                            stillWatchingSettings = object : StillWatchingSettings {
                                override val enabled = false
                                override val afterEpisodes = 0
                                override val afterMinutes = 0
                                override val promptTimeoutSeconds = 30
                            },
                            segmentSettings = object : MediaSegmentSettings {
                                override val actions = when {
                                    outroMode -> mapOf("OUTRO" to "SKIP")
                                    metadataMode -> mapOf("INTRO" to "ASK", "RECAP" to "ASK", "PREVIEW" to "ASK")
                                    else -> emptyMap()
                                }
                                override val skipButtonDurationSeconds = if (metadataMode) 10L else 0L
                                override val nextEpisodeThresholdMs = if (outroMode) 1000L else 0L
                                override val autoSkipMode = "always"
                                override val onSeekBar = metadataMode || outroMode
                            },
                            savedStateHandle = SavedStateHandle(), playbackEvents = playbackEvents,
                            sessionStore = sessionStore, mediaHttpClient = MediaHttpClient { http },
                            appVariant = AppVariant.PHONE,
                            engines = if (mpv) {
                                mapOf(PlayerEngineId.MPV to MpvEngine(app, AppPreferences(prefs)))
                            } else {
                                mapOf(PlayerEngineId.EXOPLAYER to ExoEngine(app, AppPreferences(prefs), DeviceCodecs.NONE))
                            },
                            playbackReporter = PlaybackReporter(reports, playbackEvents, scope, Dispatchers.IO, AppLog.NONE),
                            resolvePlayback = resolve,
                            networkSignals = object : NetworkSignals {
                                override fun hasNetwork() = true
                                override fun defaultNetworkChanges() = emptyFlow<Unit>()
                                override fun internetNetworkAvailable() = emptyFlow<Unit>()
                            },
                            connectivity = connectivity, playbackLog = PlaybackLog(),
                            deviceSubtitleFiles = AndroidDeviceSubtitleFiles(app, Dispatchers.IO, scope),
                        ) as T
                    }
                }
                vm = ViewModelProvider(sessionStore, factory)[PlayerViewModel::class.java]
                sessionStore.onUiAttached()
                scope.launch { vm.eventsChannelFlow.collect { events.add(it) } }
                surface = SurfaceView(window)
                // Register engine first, then observe the actual surface callback.
                // MPV deselects video without a surface; a video-only source must not
                // be prepared before surface creation.
                vm.player.setVideoSurfaceView(surface)
                surface.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        surfaceCreated = holder.surface.isValid
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceCreated = false }
                })
                window.setContentView(surface)
                vm.player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { firstFrame = true }
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        mediaItem?.mediaId?.let { transitions.add(it) }
                    }
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                            naturalEnds++
                        }
                    }
                })
            }
            await("actual surface created before initial media load") {
                surfaceCreated && surface.holder.surface.isValid && surface.width > 0 && surface.height > 0
            }
            main {
                Log.i(TAG, "SURFACE case=$label ready-before-load=1")
                vm.initializePlayer(episodes.first().id, ItemKind.EPISODE.serialName, true)
            }
            val player = vm.player
            main {
                check(if (mpv) player is MPVPlayer else player is ExoPlayer)
                Log.i(TAG, "ENGINE case=$label backend=$backend")
            }
            await("actual initial video track and first frame") {
                check(player.playerError == null) {
                    "Initial playback error: " + player.playerError?.errorCode + " " + player.playerError?.message
                }
                player.currentMediaItem?.mediaId == first &&
                    player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                    firstFrame && player.isPlaying && player.currentPosition >= 500L
            }
            main { Log.i(TAG, "VIDEO case=$label selected=1 first-frame=1") }
            if (outroMode) {
                await("first item and closing outro metadata ready with held preference") {
                    check(player.playerError == null)
                    requestEntered.isCompleted && !response.isCompleted &&
                        vm.uiState.value.currentSegments == listOf(outro) &&
                        player.currentMediaItem?.mediaId == first && player.isPlaying &&
                        player.hasNextMediaItem() && player.currentPosition >= 500L
                }
                main {
                    check(player.duration in 23_900L..24_100L)
                    player.seekTo(5000L)
                }
                await("playing inside closing outro") {
                    check(player.playerError == null)
                    player.currentMediaItem?.mediaId == first && player.isPlaying &&
                        player.currentPosition in 5000L..9000L && !response.isCompleted
                }
                lateinit var pending: Deferred<Unit>
                main {
                    check(vm.shouldPollSegments())
                    trace.add("outro-entered")
                    // Match updateCurrentSegment's Dispatchers.Main exactly: withContext then
                    // enters inline. Undispatched launch must suspend at the held decision,
                    // not merely queue a dispatcher switch. A synchronous return fails the gate.
                    pending = scope.async(Dispatchers.Main, start = CoroutineStart.UNDISPATCHED) {
                        vm.updateCurrentSegment()
                        Unit
                    }
                    check(pending.isActive && !pending.isCompleted && !response.isCompleted)
                    check(transitions.count { it == second } == 0 && stops.isEmpty())
                    trace.add("outro-poll-held")
                    if (replaceStream) vm.selectMaxBitrate(1_000_000) else player.pause()
                }
                var pausedPosition = 0L
                if (replaceStream) {
                    await("same item new stream ready before old decision completes") {
                        check(player.playerError == null)
                        player.currentMediaItem?.mediaId == first && player.isPlaying &&
                            player.currentMediaItem?.localConfiguration?.uri == Uri.fromFile(replacement) &&
                            player.hasNextMediaItem() && player.currentPosition in 4000L..16000L &&
                            // MPV deliberately emits no same-ID media transition on reload:
                            // the existing metadata remains valid. Exo refreshes it.
                            (if (mpv) outroLoads.count { it == episodes.first().id } == 1
                             else outroLoads.count { it == episodes.first().id } >= 2) &&
                            vm.uiState.value.currentSegments == listOf(outro) &&
                            replacementRequests.containsAll(episodes.map { it.id }) &&
                            cap == 1_000_000 && pending.isActive && !response.isCompleted
                    }
                    main { trace.add("replacement-ready") }
                } else {
                    await("paused inside same outro with held decision") {
                        check(player.playerError == null)
                        player.currentMediaItem?.mediaId == first && !player.playWhenReady &&
                            !player.isPlaying && player.playbackState == Player.STATE_READY &&
                            player.currentPosition in 4000L..12000L &&
                            pending.isActive && !response.isCompleted
                    }
                    main {
                        pausedPosition = player.currentPosition
                        trace.add("outro-paused")
                    }
                }
                main {
                    check(naturalEnds == 0 && stops.isEmpty() && transitions.count { it == second } == 0)
                    check(response.complete(true))
                    trace.add("response-released")
                }
                runBlocking { withTimeout(5000L) { pending.await() } }
                inst.waitForIdleSync()
                main {
                    check(responseReturned.isCompleted && !pending.isCancelled)
                    check(player.currentMediaItem?.mediaId == first && player.hasNextMediaItem())
                    check(transitions.count { it == second } == 0 && stops.isEmpty())
                    check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                    if (replaceStream) {
                        check(player.currentMediaItem?.localConfiguration?.uri == Uri.fromFile(replacement))
                        check(player.isPlaying)
                    } else {
                        check(!player.playWhenReady && !player.isPlaying)
                        check(kotlin.math.abs(player.currentPosition - pausedPosition) <= 250L)
                        player.play()
                    }
                    trace.add("old-decision-rejected")
                }
                await("actual playback active in current outro before new poll") {
                    check(player.playerError == null)
                    player.currentMediaItem?.mediaId == first && player.isPlaying &&
                        player.currentPosition in 4000L..20000L && naturalEnds == 0
                }
                // No intervening segment poll or re-entry on resume: the abandoned reservation
                // must permit the next poll to perform the skip.
                runBlocking { withTimeout(5000L) { vm.updateCurrentSegment() } }
                await("fresh poll advances exactly once") {
                    check(player.playerError == null)
                    player.currentMediaItem?.mediaId == second && player.isPlaying &&
                        player.currentPosition >= 2500L &&
                        transitions.count { it == second } == 1 &&
                        stops.count { it == episodes.first().id } == 1
                }
                main {
                    check(naturalEnds == 0 && stops.size == 1)
                    check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                    trace.add("fresh-poll-advanced")
                    Log.i(TAG, "TRACE case=$label events=" + trace.joinToString("|"))
                    Log.i(TAG, "PASS outro=$label rejected=1 next_transitions=1 stops=1 natural_end=0")
                }
                return
            }
            if (metadataMode) {
                // Resolve the unrelated autoplay preference; only metadata calls are held.
                main { check(response.complete(false)) }
                await("first A metadata request held, first item actually playing") {
                    check(player.playerError == null)
                    segmentRequests == listOf(episodes.first().id) && segmentReturns.isEmpty() &&
                        vm.uiState.value.currentItemId == episodes.first().id &&
                        vm.uiState.value.currentSegments.isEmpty() &&
                        player.currentMediaItem?.mediaId == first && player.isPlaying &&
                        player.currentPosition >= 500L && player.hasNextMediaItem()
                }
                main { trace.add("old-a-held") }
                if (releaseMetadata) {
                    main {
                        requireNotNull(store).clear()
                        store = null
                        trace.add("release")
                    }
                    await("segment request cancelled and release report") {
                        segmentCancellations == listOf(0) && stops.size == 1
                    }
                    main {
                        check(stops.single() == episodes.first().id)
                        check(segmentReturns.isEmpty())
                        check(segmentGates[0].complete(listOf(oldA)))
                        trace.add("old-a-offered-after-release")
                    }
                    inst.waitForIdleSync()
                    val until = SystemClock.elapsedRealtime() + 1000L
                    while (SystemClock.elapsedRealtime() < until) {
                        main {
                            check(segmentRequests == listOf(episodes.first().id))
                            check(segmentCancellations == listOf(0) && segmentReturns.isEmpty())
                            check(vm.uiState.value.currentSegments.isEmpty())
                            check(playbackEvents.playingItemId.value == null)
                            check(stops.size == 1 && transitions.count { it == second } == 0)
                            check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                        }
                        Thread.sleep(50)
                    }
                    main {
                        trace.add("cancelled-no-metadata")
                        Log.i(TAG, "TRACE case=$label events=" + trace.joinToString("|"))
                        Log.i(TAG, "PASS metadata=$label requests=1 returned=0 cancelled=1")
                    }
                    return
                }
                main { player.seekToNextMediaItem(); player.play() }
                await("B metadata request while old A still pending") {
                    check(player.playerError == null)
                    segmentRequests == listOf(episodes.first().id, episodes.last().id) &&
                        segmentReturns.isEmpty() && player.currentMediaItem?.mediaId == second &&
                        vm.uiState.value.currentItemId == episodes.last().id
                }
                main { check(segmentGates[1].complete(listOf(segmentB))) }
                await("B metadata published") {
                    segmentReturns == listOf(1) &&
                        vm.uiState.value.currentSegments == listOf(segmentB) &&
                        player.currentMediaItem?.mediaId == second && player.isPlaying
                }
                main {
                    trace.add("b-published")
                    check(player.currentMediaItemIndex > 0)
                    val previousIndex = player.currentMediaItemIndex - 1
                    check(player.getMediaItemAt(previousIndex).mediaId == first)
                    player.seekTo(previousIndex, 0L)
                    player.play()
                }
                await("new visit to A requests fresh metadata") {
                    check(player.playerError == null)
                    segmentRequests == listOf(episodes.first().id, episodes.last().id, episodes.first().id) &&
                        segmentReturns == listOf(1) && player.currentMediaItem?.mediaId == first &&
                        vm.uiState.value.currentItemId == episodes.first().id &&
                        vm.uiState.value.currentSegments.isEmpty() && player.isPlaying
                }
                main { check(segmentGates[2].complete(listOf(newA))) }
                await("new A metadata published") {
                    segmentReturns == listOf(1, 2) && vm.uiState.value.currentSegments == listOf(newA)
                }
                main {
                    trace.add("new-a-published")
                    check(segmentGates[0].complete(listOf(oldA)))
                }
                await("old A returned last") { segmentReturns == listOf(1, 2, 0) }
                inst.waitForIdleSync()
                main {
                    trace.add("old-a-returned")
                    check(vm.uiState.value.currentSegments == listOf(newA))
                    player.pause()
                    player.seekTo(2000L)
                }
                await("same new A paused inside distinct overlapping segments") {
                    check(player.playerError == null)
                    player.currentMediaItem?.mediaId == first &&
                        player.playbackState == Player.STATE_READY && !player.playWhenReady &&
                        player.currentPosition in (if (mpv) 1500L..2500L else 1900L..2100L)
                }
                // Public poll: verifies the tracker's actual Ask decision as well as the seek bar.
                runBlocking { withTimeout(5000L) { vm.updateCurrentSegment() } }
                main {
                    check(vm.uiState.value.currentSegments == listOf(newA))
                    check(vm.uiState.value.currentSegment == newA)
                    check(vm.uiState.value.skipButtonInWindow)
                    check(segmentCancellations.isEmpty())
                    check(segmentRequests.size == 3 && segmentReturns == listOf(1, 2, 0))
                    check(transitions.count { it == second } == 1)
                    check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                    trace.add("new-a-ask-retained")
                    Log.i(TAG, "TRACE case=$label events=" + trace.joinToString("|"))
                    Log.i(TAG, "PASS metadata=$label requests=3 returned=3 cancelled=0")
                }
                return
            }
            await("request held and actual first episode ready with queued next") {
                check(player.playerError == null)
                requestEntered.isCompleted && !response.isCompleted &&
                    player.currentMediaItem?.mediaId == first && player.isPlaying &&
                    player.hasNextMediaItem() && player.currentPosition >= 500
            }
            main {
                check(player.duration in 23_900L..24_100L)
                trace.add("request-held")
                player.seekTo(player.duration - 2500)
            }
            await("real natural end while preference pending") {
                check(player.playerError == null)
                naturalEnds == 1 && !player.playWhenReady && player.playbackState == Player.STATE_READY &&
                    player.currentMediaItem?.mediaId == first && player.hasNextMediaItem() &&
                    !response.isCompleted && !responseReturned.isCompleted
            }
            // The actual end callback was dispatched while the account Deferred is held.
            // Drain main work and require the unchanged paused item before intervention.
            inst.waitForIdleSync()
            main {
                check(naturalEnds == 1 && player.currentMediaItem?.mediaId == first && !player.playWhenReady)
                check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                check(stops.isEmpty() && transitions.count { it == second } == 0)
                trace.add("natural-end-held")
                if (replay) { player.seekTo(1000); player.play() }
            }
            if (releaseDuringWait) {
                main {
                    trace.add("release")
                    requireNotNull(store).clear()
                    check(!requireNotNull(store).hasSession)
                    store = null
                }
                await("account cancelled and single release stop") {
                    requestCancelled.isCompleted && stops.size == 1
                }
                main {
                    check(!responseReturned.isCompleted)
                    check(stops.single() == episodes.first().id)
                    check(response.complete(preference))
                    trace.add("response-offered-after-release")
                }
                inst.waitForIdleSync()
                // Hold the reporting scope open while observing late effects; cancellation is
                // explicitly observed, not passed off as a delivered delayed response.
                val until = SystemClock.elapsedRealtime() + 1000
                while (SystemClock.elapsedRealtime() < until) {
                    main {
                        check(requestCancelled.isCompleted && !responseReturned.isCompleted)
                        check(stops.size == 1 && transitions.count { it == second } == 0)
                        check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                        check(playbackEvents.playingItemId.value == null)
                    }
                    Thread.sleep(50)
                }
                main {
                    trace.add("cancelled-no-late-effect")
                    Log.i(TAG, "TRACE case=$label events=" + trace.joinToString("|"))
                    Log.i(TAG, "PASS case=$label natural_end=1 next_transitions=0 stops=1 navigate_back=0")
                }
                return
            }
            var pausedPosition = 0L
            if (replay) {
                await("actual same-item replay before response") {
                    check(player.playerError == null)
                    player.currentMediaItem?.mediaId == first && player.isPlaying &&
                        player.currentPosition in 1500L..8000L && !response.isCompleted
                }
                main { trace.add("same-item-replay") }
                if (pauseReplay) {
                    main { player.pause() }
                    await("same ID and paused intent before response") {
                        player.currentMediaItem?.mediaId == first && !player.playWhenReady &&
                            !player.isPlaying && player.playbackState == Player.STATE_READY &&
                            player.hasNextMediaItem() && !response.isCompleted
                    }
                    main {
                        pausedPosition = player.currentPosition
                        check(pausedPosition in 1500L..9000L)
                        trace.add("same-item-paused")
                    }
                }
            }
            main { check(response.complete(preference)); trace.add("response-released") }
            await("account response returned") { responseReturned.isCompleted }
            if (pauseReplay) {
                inst.waitForIdleSync()
                val until = SystemClock.elapsedRealtime() + 1000
                while (SystemClock.elapsedRealtime() < until) {
                    main {
                        check(player.playerError == null)
                        check(player.currentMediaItem?.mediaId == first && !player.playWhenReady &&
                            !player.isPlaying && player.hasNextMediaItem())
                        check(kotlin.math.abs(player.currentPosition - pausedPosition) <= 250)
                        check(stops.isEmpty() && transitions.count { it == second } == 0)
                        check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                    }
                    Thread.sleep(50)
                }
                main { trace.add("paused-unchanged"); player.play() }
            }
            if (replay) {
                var position = 0L
                main { position = player.currentPosition }
                await("same item continues after actual response") {
                    check(player.playerError == null)
                    check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                    check(transitions.count { it == second } == 0 && stops.isEmpty())
                    player.currentMediaItem?.mediaId == first && player.isPlaying &&
                        player.currentPosition >= position + 2500
                }
            } else {
                await("real next item advances once") {
                    check(player.playerError == null)
                    player.currentMediaItem?.mediaId == second && player.isPlaying &&
                        player.currentPosition >= 2500 && transitions.count { it == second } == 1 &&
                        stops.count { it == episodes.first().id } == 1
                }
            }
            main {
                check(naturalEnds == 1 && stops.size == if (replay) 0 else 1)
                check(events.none { it is PlayerEvents.NavigateBack || it is PlayerEvents.PlayerError })
                trace.add(if (replay) "first-progress" else "second-progress")
                Log.i(TAG, "TRACE case=$label events=" + trace.joinToString("|"))
                Log.i(TAG, "PASS case=$label natural_end=1 next_transitions=" +
                    transitions.count { it == second } + " stops=" + stops.size + " navigate_back=0")
            }
        } finally {
            main { store?.clear(); activity?.finish() }
            scope.cancel()
            file.delete()
            replacement.delete()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
            app.deleteSharedPreferences(prefsName)
        }
    }

    private companion object { const val TAG = "eRKVISION.DelayedEndVM" }
}
