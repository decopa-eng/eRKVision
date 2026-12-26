package dev.jdtech.jellyfin.core.presentation.household

import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException

/** Explicit, non-persisted local playback preview choice. Null preserves existing output. */
enum class LocalAudioChoice { NIGHT, CENTRE }

/** Consume the picker intent once. Never silently apply an unknown or unavailable choice. */
internal fun localAudioChoiceForResult(requested: String?, routeAvailable: Boolean, withSubtitle: Boolean): LocalAudioChoice? {
    if (requested == null) return null
    require(routeAvailable && !withSubtitle)
    return LocalAudioChoice.entries.singleOrNull { it.name == requested }
        ?: throw IllegalArgumentException("Invalid local audio choice")
}

internal fun localPickerMayStart(videoOwner: String?, subtitleOwner: String?, checkingAudioResult: Boolean): Boolean =
    videoOwner == null && subtitleOwner == null && !checkingAudioResult

internal fun localAudioResultAllowed(
    requestedProfile: String,
    activeProfile: String?,
    accessible: Boolean,
    localRouteCurrent: Boolean,
): Boolean = requestedProfile == activeProfile && accessible && localRouteCurrent

/** Both preview routes require a real video picker; only ZIP needs a second handler. */
internal fun localPreviewDocumentHandlersAvailable(
    videoPackage: String?,
    videoClass: String?,
    zipRequested: Boolean,
    zipPackage: String?,
    zipClass: String?,
): Boolean =
    zipDocumentHandlerAvailable(videoPackage, videoClass) &&
        (!zipRequested || zipDocumentHandlerAvailable(zipPackage, zipClass))

/** The UI owns the Player lifetime; the read-only observation belongs to that exact session. */
class LocalAudioPreviewSession(val player: Player, val processedSinceFlush: (() -> Boolean)?)

internal enum class LocalAudioObservation { NOT_REQUESTED, UNAVAILABLE, NOT_OBSERVED, OBSERVED }

internal fun localAudioObservation(choice: LocalAudioChoice?, processed: Boolean?): LocalAudioObservation =
    when {
        choice == null -> LocalAudioObservation.NOT_REQUESTED
        processed == null -> LocalAudioObservation.UNAVAILABLE
        processed -> LocalAudioObservation.OBSERVED
        else -> LocalAudioObservation.NOT_OBSERVED
    }

/** Read-only diagnostic: an unavailable/released observation must not crash playback.
 * Cancellation is control flow, not a negative audio observation.
 */
internal fun readLocalAudioObservation(choice: LocalAudioChoice?, read: (() -> Boolean)?): LocalAudioObservation {
    if (choice == null) return LocalAudioObservation.NOT_REQUESTED
    val processed = try {
        read?.invoke()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    return localAudioObservation(choice, processed)
}
