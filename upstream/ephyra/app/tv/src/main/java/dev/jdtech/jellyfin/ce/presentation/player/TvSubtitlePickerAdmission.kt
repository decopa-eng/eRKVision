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

/** Only components returned for the actual document intent may be selected. */
internal data class TvSubtitleHandler(val packageName: String, val className: String)

internal fun chooseTvSubtitleHandler(
    preferred: TvSubtitleHandler?,
    candidates: List<TvSubtitleHandler>,
): TvSubtitleHandler? {
    // These concrete TV activities advertise wildcard GET_CONTENT but do not
    // provide arbitrary documents. Reject known photo pickers and framework
    // stubs even when no real file handler remains; never disable their apps.
    val eligible = candidates.filterNot {
        val component = if (it.className.startsWith(".")) it.packageName + it.className else it.className
        when (it.packageName) {
            "com.google.android.photopicker" ->
                component == "com.android.photopicker.PhotopickerGetContentActivity"
            "com.google.android.providers.media.module" ->
                component == "com.android.providers.media.photopicker.PhotoPickerGetContentActivity"
            "com.android.tv.frameworkpackagestubs" ->
                component == "com.android.tv.frameworkpackagestubs.Stubs\$DocumentsStub" ||
                    component == "com.android.tv.frameworkpackagestubs.Stubs\$MediaStub"
            else -> false
        }
    }
    return preferred?.takeIf { it in eligible } ?: eligible.firstOrNull()
}
