package dev.jdtech.jellyfin.presentation.player

import android.app.Dialog
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.DialogFragment
import androidx.media3.common.C
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jdtech.jellyfin.BasePlayerActivity
import dev.jdtech.jellyfin.player.local.R
import dev.jdtech.jellyfin.player.local.mapping.TrackDialogSnapshot
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import java.lang.IllegalStateException

class TrackSelectionDialogFragment : DialogFragment() {
    private val viewModel: PlayerViewModel
        get() = (requireActivity() as BasePlayerActivity).viewModel

    private val type: @C.TrackType Int
        get() = requireArguments().getInt(ARG_TYPE)

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val titleResource =
            when (type) {
                C.TRACK_TYPE_AUDIO -> R.string.select_audio_track
                C.TRACK_TYPE_TEXT -> R.string.select_subtitle_track
                else -> throw IllegalStateException("TrackType must be AUDIO or TEXT")
            }
        return activity?.let { activity ->
            // CE (#596): the view model says what to list: during a transcode the audio tracks
            // are the file's, not the one track the stream carries.
            val vm = viewModel
            val snapshot = TrackDialogSnapshot(vm.player.currentMediaItem?.mediaId, vm.tracksVersion.value)
            val choices = vm.trackChoices(type)
            val builder = MaterialAlertDialogBuilder(activity)
            builder.setTitle(getString(titleResource)).setSingleChoiceItems(
                arrayOf(getString(R.string.none)) +
                    choices.names, // Add "None" at the top of the list
                choices.selected + 1, // Add 1 to the index to account for the "None" item
            ) { dialog, which ->
                // Do not apply an old list position to a new item or replaced stream.
                if (snapshot.canSelect(vm.player.currentMediaItem?.mediaId, vm.tracksVersion.value, which, choices.names.size + 1)) {
                    vm.switchToTrack(type, which - 1)
                }
                dialog.dismiss()
            }
            builder.create()
        } ?: throw IllegalStateException("Activity cannot be null")
    }

    override fun onDestroy() {
        super.onDestroy()
        // Fix for hiding the system bars on API < 30
        activity?.window?.let {
            WindowCompat.getInsetsController(it, it.decorView).apply {
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    companion object {
        private const val ARG_TYPE = "type"

        fun newInstance(type: @C.TrackType Int): TrackSelectionDialogFragment =
            TrackSelectionDialogFragment().apply {
                arguments = Bundle().apply { putInt(ARG_TYPE, type) }
            }
    }
}
