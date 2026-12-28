package dev.jdtech.jellyfin

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.os.BundleCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.ce.ui.focus.DirectionKeyClock
import dev.jdtech.jellyfin.ce.watchnext.WatchNextLink
import dev.jdtech.jellyfin.ce.watchnext.WatchNextSync
import dev.jdtech.jellyfin.application.profiles.service.HouseholdProfileService
import dev.jdtech.jellyfin.application.profiles.port.HouseholdPeerDiscovery
import dev.jdtech.jellyfin.player.local.engine.LocalDocumentPlayerFactory
import dev.jdtech.jellyfin.core.presentation.database.DatabaseStartupError
import dev.jdtech.jellyfin.core.presentation.household.HouseholdStartGate
import dev.jdtech.jellyfin.core.presentation.localnetwork.LocalLocalNetworkBlock
import dev.jdtech.jellyfin.core.presentation.localnetwork.LocalNetworkBlock
import dev.jdtech.jellyfin.core.presentation.posters.LocalPosterSize
import dev.jdtech.jellyfin.core.presentation.session.LocalServerSession
import dev.jdtech.jellyfin.core.presentation.spoiler.LocalSpoilers
import dev.jdtech.jellyfin.core.presentation.spoiler.Spoilers
import dev.jdtech.jellyfin.domain.server.port.ActiveServerHolder
import dev.jdtech.jellyfin.domain.server.port.ServerSession
import dev.jdtech.jellyfin.presentation.theme.FindroidTheme
import dev.jdtech.jellyfin.setup.presentation.localnetwork.LocalNetworkBlockViewModel
import dev.jdtech.jellyfin.viewmodels.MainViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val localNetworkBlockViewModel: LocalNetworkBlockViewModel by viewModels()

    @Inject lateinit var serverSession: Lazy<ServerSession>

    @Inject lateinit var activeServer: Lazy<ActiveServerHolder>

    @Inject lateinit var householdProfiles: HouseholdProfileService
    @Inject lateinit var tmdbUi: dev.jdtech.jellyfin.core.presentation.household.TmdbUiAccess
    @Inject lateinit var householdPairing: dev.jdtech.jellyfin.application.profiles.port.HouseholdPairingControls
    @Inject lateinit var householdPeerDiscovery: HouseholdPeerDiscovery

    @Inject lateinit var localDocumentPlayerFactory: LocalDocumentPlayerFactory

    @Inject lateinit var watchNextSync: WatchNextSync

    /** A Watch Next program the user selected on the launcher (#138), until it is opened. */
    private var watchNextLink by mutableStateOf<WatchNextLink?>(null)

    private var databaseReady = false
    private var pendingWatchNextLink: WatchNextLink? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pendingIntent =
            if (savedInstanceState == null) intent
            else
                BundleCompat.getParcelable(
                    savedInstanceState,
                    PENDING_WATCH_NEXT,
                    Intent::class.java,
                )
        pendingWatchNextLink = WatchNextLink.fromIntent(pendingIntent)

        lifecycleScope.launch {
            databaseReady = (application as BaseApplication).databaseReady.await()
            if (databaseReady) {
                watchNextLink = pendingWatchNextLink?.takeIf(::isCurrentAccountLink)
                pendingWatchNextLink = null
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    localNetworkBlockViewModel.refresh()
                }
                showMainContent()
            } else {
                setContent { FindroidTheme { DatabaseStartupError() } }
            }
        }
    }

    private fun showMainContent() {
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()

            // CE (#571): the error pages know when local network access is what keeps the server
            // out of reach. They only say so: TV has no "Allow access" button.
            val blockState by localNetworkBlockViewModel.state.collectAsStateWithLifecycle()
            val block =
                remember(blockState) {
                    LocalNetworkBlock(
                        blocked = blockState.blocked,
                        settingName = blockState.settingName,
                        refresh = localNetworkBlockViewModel::refresh,
                    )
                }

            FindroidTheme {
                if (!state.isLoading) {
                    HouseholdStartGate(
                        service = householdProfiles,
                        metadataUi = tmdbUi,
                        pairingControls = householdPairing,
                        peerDiscovery = householdPeerDiscovery,
                        createLocalPlayer = localDocumentPlayerFactory::create,
                        createLocalPlayerWithAudio = { scope, delay, duration, choice ->
                            val session = localDocumentPlayerFactory.createAudioSession(
                                scope, delay, duration,
                                when (choice) {
                                    dev.jdtech.jellyfin.core.presentation.household.LocalAudioChoice.NIGHT -> dev.jdtech.jellyfin.player.local.engine.SessionAudioProcessing.PCM_NIGHT
                                    dev.jdtech.jellyfin.core.presentation.household.LocalAudioChoice.CENTRE -> dev.jdtech.jellyfin.player.local.engine.SessionAudioProcessing.PCM_CENTRE
                                },
                            )
                            dev.jdtech.jellyfin.core.presentation.household.LocalAudioPreviewSession(
                                session.player, { session.stereoPcmProcessedSinceFlush },
                            )
                        },
                        bindLocalDisplay = { player, lifecycle -> localDocumentPlayerFactory.bindDisplay(player, window, lifecycle) },
                        importLocalSubtitle = localDocumentPlayerFactory::importSubtitle,
                        prepareLocalZipSubtitle = localDocumentPlayerFactory::prepareManualZipSubtitle,
                        analyzeLocalSubtitle = if (localDocumentPlayerFactory.hasSubtitleAnalysisModel()) localDocumentPlayerFactory::proposeSubtitleDelay else null,
                        translateLocalSubtitle = if (localDocumentPlayerFactory.hasTranslationModel()) localDocumentPlayerFactory::translateLocalSubtitle else null,
                        correctLocalSubtitleDrift = if (localDocumentPlayerFactory.hasSubtitleDriftModel()) localDocumentPlayerFactory::correctLocalSubtitleDrift else null,
                        serverReady = state.hasServers && state.hasCurrentServer && state.hasCurrentUser,
                        openExistingServer = watchNextLink != null,
                    ) {
                    CompositionLocalProvider(
                        LocalLocalNetworkBlock provides block,
                        LocalSpoilers provides Spoilers(state.hideSpoilers),
                        LocalPosterSize provides state.posterSize,
                        LocalServerSession provides serverSession.get(),
                    ) {
                        NavigationRoot(
                            hasServers = state.hasServers,
                            hasCurrentServer = state.hasCurrentServer,
                            hasCurrentUser = state.hasCurrentUser,
                            askUserOnStart = state.askUserOnStart,
                            profileLocked = state.profileLocked,
                            watchNextLink = watchNextLink,
                            isCurrentWatchNextLink = ::isCurrentAccountLink,
                            onWatchNextLinkOpened = { watchNextLink = null },
                        )
                    }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Access may have changed in the system settings.
        if (databaseReady) localNetworkBlockViewModel.refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable(
            PENDING_WATCH_NEXT,
            (pendingWatchNextLink ?: watchNextLink)?.toIntent(this),
        )
    }

    // CE: every D-pad key, also one that no focused element sees (cold start, Main's drawer).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        DirectionKeyClock.onKeyEvent(event)
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val link = WatchNextLink.fromIntent(intent) ?: return
        if (databaseReady) {
            if (isCurrentAccountLink(link)) watchNextLink = link
        } else {
            pendingWatchNextLink = link
        }
    }

    override fun onStop() {
        super.onStop()
        // The launcher's row is what the user sees next: bring it up to date with this session.
        if (databaseReady) watchNextSync.requestSync()
    }

    /** A stale or foreign account link opens the app without playing it. */
    private fun isCurrentAccountLink(link: WatchNextLink): Boolean =
        link.matchesAccount(activeServer.get().value.account)

    private companion object {
        const val PENDING_WATCH_NEXT = "pending_watch_next"
    }
}
