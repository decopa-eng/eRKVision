package dev.jdtech.jellyfin.player.local.mapping

/**
 * Ownership of a displayed track list. A click can arrive before the UI consumes the
 * latest track event, so the actual item and revision must still match the displayed rows.
 */
data class TrackDialogSnapshot(val itemId: String?, val tracksVersion: Int) {
    fun canSelect(currentItemId: String?, currentTracksVersion: Int, index: Int, rowCount: Int): Boolean =
        itemId != null && itemId == currentItemId && tracksVersion == currentTracksVersion &&
            index in 0 until rowCount
}
