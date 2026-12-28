package dev.jdtech.jellyfin.player.local.engine.mpv

/**
 * Explicit application-thread play requests. A denied request leaves the previous false
 * intent intact, including before preparation, and the next Play can request focus again.
 * Do not publish intent before the native command is queued: listeners may reenter.
 */
internal inline fun applyMpvPlayRequest(
    released: Boolean,
    current: Boolean,
    requested: Boolean,
    ready: Boolean,
    requestFocus: () -> Boolean,
    setPaused: (Boolean) -> Unit,
    publish: (Boolean) -> Unit,
) {
    if (released || current == requested) return
    if (requested && !requestFocus()) {
        setPaused(true)
        return
    }
    // An unprepared/error player applies the admitted intent when playback restarts.
    if (ready) setPaused(!requested)
    publish(requested)
}
