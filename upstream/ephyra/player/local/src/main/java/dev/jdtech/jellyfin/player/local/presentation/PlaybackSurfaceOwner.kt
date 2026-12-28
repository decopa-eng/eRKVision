package dev.jdtech.jellyfin.player.local.presentation

/**
 * Synchronous, application-thread ownership of one playback surface.
 * The view callback must attach/detach its player synchronously. The owning session closes
 * this registry before destroying its engine; late view destruction cannot detach a newer view.
 */
internal class PlaybackSurfaceOwner<T : Any> {
    private class Binding<T>(val owner: Any, val player: T, val apply: (T?) -> Unit) {
        var attached = false
    }
    private var binding: Binding<T>? = null
    private var closed = false
    private var attaching = false
    private var detaching = false

    fun bind(owner: Any, player: T, apply: (T?) -> Unit): Boolean {
        if (closed || attaching || detaching) return false
        val previous = binding
        if (previous != null && previous.attached && previous.owner === owner && previous.player === player) return true
        detachCurrent()
        // Detach can synchronously close the session through a view callback.
        if (closed) return false
        // Retain ownership even if attaching throws after touching the view.
        val next = Binding(owner, player, apply)
        binding = next
        attaching = true
        try {
            apply(player)
        } finally {
            attaching = false
        }
        // A reentrant close/unbind may already have revoked this binding.
        if (closed || binding !== next) return false
        next.attached = true
        return true
    }

    /** Transfer the existing view callback to a replacement player without changing its owner.
     * A missing view is a valid background state; stale or partial bindings are not.
     * On failure retain the binding that still needs cleanup. Caller must abort the handoff.
     */
    fun rebindPlayer(expected: T, replacement: T): Boolean {
        if (closed || attaching || detaching) return false
        val current = binding ?: return true
        if (!current.attached || current.player !== expected) return false
        return bind(current.owner, replacement, current.apply)
    }

    fun unbind(owner: Any) {
        if (binding?.owner === owner) detachCurrent()
    }

    fun close() {
        closed = true
        detachCurrent()
    }

    private fun detachCurrent() {
        val current = binding ?: return
        // A close/unbind from the detach callback must not recurse or attach a new view.
        if (detaching) return
        detaching = true
        try {
            // On failure retain the binding so another cleanup attempt can retry it.
            current.apply(null)
            if (binding === current) binding = null
        } finally {
            detaching = false
        }
    }
}
