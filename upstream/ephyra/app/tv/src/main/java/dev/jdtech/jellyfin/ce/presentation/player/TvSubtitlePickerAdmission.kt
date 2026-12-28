package dev.jdtech.jellyfin.ce.presentation.player

/**
 * One document request belongs to the item playing when the picker was opened.
 * Kept in the screen composition, not persisted across recreation. The shared
 * loader also checks the current item after its asynchronous file copy.
 */
internal class TvSubtitlePickerAdmission {
    private var pendingItem: String? = null
    private var invalidated = false

    fun begin(mediaId: String?): Boolean {
        if (pendingItem != null || mediaId.isNullOrBlank()) return false
        pendingItem = mediaId
        invalidated = false
        return true
    }

    // Keep the outstanding request reserved until its callback arrives, even after a transition.
    fun invalidate() {
        if (pendingItem != null) invalidated = true
    }

    fun finish(currentMediaId: String?, uri: String?): String? {
        val expected = pendingItem
        val valid = !invalidated
        pendingItem = null
        invalidated = false
        return uri?.takeIf { valid && expected != null && expected == currentMediaId && it.isNotBlank() }
    }
}
