package dev.jdtech.jellyfin.ce.presentation.player

/**
 * Ownership of a displayed track list. A click can arrive before Compose consumes the
 * latest track event, so the actual item and revision must still match the displayed rows.
 */
internal data class TvTrackDialogSnapshot(val itemId: String?, val tracksVersion: Int) {
    fun canSelect(currentItemId: String?, currentTracksVersion: Int, index: Int, rowCount: Int): Boolean =
        itemId != null && itemId == currentItemId && tracksVersion == currentTracksVersion &&
            index in 0 until rowCount
}
