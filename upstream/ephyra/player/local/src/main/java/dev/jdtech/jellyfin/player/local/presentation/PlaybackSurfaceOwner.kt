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

    fun bind(owner: Any, player: T, apply: (T?) -> Unit): Boolean {
        if (closed) return false
        val previous = binding
        if (previous != null && previous.attached && previous.owner === owner && previous.player === player) return true
        detachCurrent()
        // Retain ownership even if attaching throws after touching the view.
        val next = Binding(owner, player, apply)
        binding = next
        apply(player)
        next.attached = true
        return true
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
        // On failure retain the binding so another cleanup attempt can retry it.
        current.apply(null)
        binding = null
    }
}
