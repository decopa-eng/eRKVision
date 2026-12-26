package dev.jdtech.jellyfin.core.presentation.household

import kotlinx.coroutines.CompletableDeferred

/**
 * Complete the subtitle lifetime fence even if an earlier disposal stage fails.
 * A failed release retains potentially live files; detach/restore failures must not skip release.
 * Called by the owning player effect, once, on the player thread.
 */
internal fun completeLocalPlayerRelease(
    completion: CompletableDeferred<Boolean>,
    detach: () -> Unit,
    restore: () -> Unit,
    release: () -> Unit,
) {
    try {
        detach()
    } finally {
        try {
            restore()
        } finally {
            var released = false
            try {
                release()
                released = true
            } finally {
                completion.complete(released)
            }
        }
    }
}
