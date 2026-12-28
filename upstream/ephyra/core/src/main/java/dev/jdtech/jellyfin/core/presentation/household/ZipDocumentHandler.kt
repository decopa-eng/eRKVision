package dev.jdtech.jellyfin.core.presentation.household

/**
 * Reject absent handlers and the known nonfunctional AOSP TV framework stub.
 * Other handlers are not assumed to support D-pad or provide a valid URI:
 * the actual picker result and profile/URI guards are still mandatory.
 */
fun documentPickerHandlerAvailable(packageName: String?, className: String?): Boolean =
    !packageName.isNullOrBlank() && !className.isNullOrBlank() &&
        !(packageName == "com.android.tv.frameworkpackagestubs" &&
            className.substringAfterLast('.') == "Stubs\$DocumentsStub")

internal fun zipDocumentHandlerAvailable(packageName: String?, className: String?): Boolean =
    documentPickerHandlerAvailable(packageName, className)
