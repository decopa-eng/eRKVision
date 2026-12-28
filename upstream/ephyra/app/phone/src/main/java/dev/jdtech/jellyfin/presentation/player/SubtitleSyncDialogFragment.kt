package dev.jdtech.jellyfin.presentation.player

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import com.google.android.material.R as MaterialR
import dev.jdtech.jellyfin.BasePlayerActivity
import dev.jdtech.jellyfin.PlayerActivity
import dev.jdtech.jellyfin.player.local.mapping.TrackDialogSnapshot

class SubtitleSyncDialogFragment : DialogFragment() {
    private val playerActivity by lazy { requireActivity() as BasePlayerActivity }
    private val viewModel by lazy { playerActivity.viewModel }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                PlayerTheme(playerActivity.dynamicColors) {
                    // Observed, so the sheet starts over with the next item's tracks when the
                    // queue moves on while it is open.
                    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                    key(uiState.currentItemId) {
                        // Read again on each track change: the next item's tracks come after
                        // its id, and a pick here is only playing once the tracks change.
                        val tracksVersion by viewModel.tracksVersion.collectAsStateWithLifecycle()
                        val snapshot = remember(tracksVersion) {
                            TrackDialogSnapshot(viewModel.player.currentMediaItem?.mediaId, viewModel.tracksVersion.value)
                        }
                        val choices =
                            remember(snapshot) { viewModel.trackChoices(C.TRACK_TYPE_TEXT) }
                        var selectedTrackIndex by
                            remember(choices) { mutableIntStateOf(choices.selected) }
                        val delayMs by viewModel.subtitleDelay.collectAsStateWithLifecycle()

                        val cues by viewModel.activeCues.collectAsStateWithLifecycle()
                        val isLoadingCues by viewModel.isLoadingCues.collectAsStateWithLifecycle()

                        SubtitleCueLoadEffect(selectedTrackIndex, tracksVersion, viewModel::loadCuesForActiveTrack)

                        val tracks =
                            remember(choices, selectedTrackIndex) {
                                choices.names.mapIndexed { index, name ->
                                    SubtitleTrackItem(
                                        index = index,
                                        name = name,
                                        isSelected = index == selectedTrackIndex,
                                    )
                                }
                            }

                        PlayerSubtitleSyncSheet(
                            tracks = tracks,
                            selectedTrackIndex = selectedTrackIndex,
                            subtitleDelayMs = delayMs,
                            getCurrentPositionMs = {
                                viewModel.player.currentPosition.coerceAtLeast(0L)
                            },
                            availableCues = cues,
                            isLoadingCues = isLoadingCues,
                            initialTab = playerActivity.subtitleSheetTab,
                            onTabChanged = { playerActivity.subtitleSheetTab = it },
                            onTrackSelected = { newIndex ->
                                if (snapshot.canSelect(
                                        viewModel.player.currentMediaItem?.mediaId,
                                        viewModel.tracksVersion.value, newIndex + 1, choices.names.size + 1,
                                    )
                                ) {
                                    selectedTrackIndex = newIndex
                                    viewModel.switchToTrack(C.TRACK_TYPE_TEXT, newIndex)
                                }
                            },
                            onDelayChanged = { newDelay -> viewModel.setSubtitleDelay(newDelay) },
                            onDismiss = { dismiss() },
                            // CE (#853): the sheet stays open; the new track shows up in it.
                            onLoadFromDevice =
                                (playerActivity as? PlayerActivity)?.let { player -> { player.pickDeviceSubtitle() } },
                            onLoadTurkishFromDevice =
                                (playerActivity as? PlayerActivity)?.let { player -> { player.pickDeviceSubtitle(true) } },
                        )
                    }
                }
            }
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        dialog.window?.let { window ->
            window.requestFeature(Window.FEATURE_NO_TITLE)
            window.setBackgroundDrawableResource(android.R.color.transparent)
            // #1221: in and out as the player's Material dialogs: a fade, growing from 80 %.
            window.setWindowAnimations(MaterialR.style.MaterialAlertDialog_Material3_Animation)
            window.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog
            ?.window
            ?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun onDestroy() {
        super.onDestroy()
        activity?.window?.let {
            WindowCompat.getInsetsController(it, it.decorView).apply {
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    companion object {
        fun newInstance(): SubtitleSyncDialogFragment = SubtitleSyncDialogFragment()
    }
}

/** A stream replacement can change the selected track's identity without changing its index. */
@Composable
internal fun SubtitleCueLoadEffect(
    selectedTrackIndex: Int,
    tracksVersion: Int,
    loadCues: (Int) -> Unit,
) {
    // The ViewModel deduplicates unchanged cue keys. A new track snapshot must get a
    // chance to reload after onTracksChanged has cleared the previous track's cues.
    LaunchedEffect(selectedTrackIndex, tracksVersion) {
        loadCues(selectedTrackIndex)
    }
}
