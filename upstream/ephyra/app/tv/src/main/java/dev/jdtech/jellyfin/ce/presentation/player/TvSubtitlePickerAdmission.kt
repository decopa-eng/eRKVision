package dev.jdtech.jellyfin.ce.presentation.player

/**
 * One document request belongs to the item playing when the picker was opened.
 * Kept in the screen composition, not persisted across recreation. The shared
 * loader also checks the current item after its asynchronous file copy.
 */
internal class TvSubtitlePickerAdmission {
    private var pendingItem: String? = null
    private var invalidated = false
    private var preferTurkishLegacy = false

    data class Pick(val uri: String, val preferTurkishLegacy: Boolean)

    fun begin(mediaId: String?, preferTurkishLegacy: Boolean = false): Boolean {
        if (pendingItem != null || mediaId.isNullOrBlank()) return false
        pendingItem = mediaId
        this.preferTurkishLegacy = preferTurkishLegacy
        invalidated = false
        return true
    }

    // Keep the outstanding request reserved until its callback arrives, even after a transition.
    fun invalidate() {
        if (pendingItem != null) invalidated = true
    }

    fun finish(currentMediaId: String?, uri: String?): Pick? {
        val expected = pendingItem
        val valid = !invalidated
        val legacy = preferTurkishLegacy
        preferTurkishLegacy = false
        pendingItem = null
        invalidated = false
        return uri?.takeIf {
            valid && expected != null && expected == currentMediaId &&
                it.startsWith("content://") &&
                it.removePrefix("content://").substringBefore('/').substringBefore('?').substringBefore('#').isNotBlank()
        }
            ?.let { Pick(it, legacy) }
    }
}

/** A subtitle is copied immediately, so a temporary content grant is sufficient. */
internal enum class TvSubtitlePickerRoute { OPEN_DOCUMENT, GET_CONTENT }

internal fun chooseTvSubtitlePicker(
    documentAvailable: Boolean,
    contentAvailable: () -> Boolean,
): TvSubtitlePickerRoute? = when {
    documentAvailable -> TvSubtitlePickerRoute.OPEN_DOCUMENT
    contentAvailable() -> TvSubtitlePickerRoute.GET_CONTENT
    else -> null
}

/** Only components returned for the actual document intent may be selected. */
internal data class TvSubtitleHandler(val packageName: String, val className: String)

internal fun chooseTvSubtitleHandler(
    preferred: TvSubtitleHandler?,
    candidates: List<TvSubtitleHandler>,
): TvSubtitleHandler? {
    // These concrete system activities advertise wildcard GET_CONTENT but are
    // photo pickers, not arbitrary document pickers. Do not disable their apps.
    val eligible = candidates.filterNot {
        it == TvSubtitleHandler("com.google.android.photopicker", "com.android.photopicker.PhotopickerGetContentActivity") ||
            it == TvSubtitleHandler("com.google.android.providers.media.module", "com.android.providers.media.photopicker.PhotoPickerGetContentActivity")
    }
    return preferred?.takeIf { it in eligible } ?: eligible.firstOrNull()
}
