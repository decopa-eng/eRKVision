package dev.jdtech.jellyfin.ce.presentation.player

/**
 * One document request belongs to the item playing when the picker was opened.
 * Kept in the screen composition, not persisted across recreation. The shared
 * loader also checks the current item after its asynchronous file copy.
 */
internal class TvSubtitlePickerAdmission {
    private var pendingItem: String? = null

    fun begin(mediaId: String?): Boolean {
        if (pendingItem != null || mediaId.isNullOrBlank()) return false
        pendingItem = mediaId
        return true
    }

    fun finish(currentMediaId: String?, uri: String?): String? {
        val expected = pendingItem
        pendingItem = null
        return uri?.takeIf { expected != null && expected == currentMediaId && it.isNotBlank() }
    }
}
