package dev.jdtech.jellyfin.core.presentation.household

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lifetime fence for an ordinary, unmarked local subtitle session.
 * No cleanup before confirmed player release and completion of admitted readers/writers.
 * On uncertainty retain the root; never extend ZIP marker recovery to plain sessions.
 */
internal class PlainSubtitleWorkspace(private val drainTimeoutMs: Long = 5_000L) {
    private var closing = false
    private var users = 0
    private var drained: CompletableDeferred<Unit>? = null

    init { require(drainTimeoutMs > 0) }

    private fun enter() = synchronized(this) {
        if (closing) throw IOException("Local subtitle workspace closing")
        users++
    }

    private fun leave() = synchronized(this) {
        check(users > 0)
        if (--users == 0) drained?.complete(Unit)
    }

    suspend fun <T> withUse(block: suspend () -> T): T {
        enter()
        return try { block() } finally { leave() }
    }

    suspend fun finish(playerReleased: Boolean, cleanup: () -> Boolean): Boolean {
        val waiting = synchronized(this) {
            check(!closing)
            closing = true
            if (users == 0) null else CompletableDeferred<Unit>().also { drained = it }
        }
        if (!playerReleased) return false
        if (waiting != null && withTimeoutOrNull(drainTimeoutMs) { waiting.await(); true } != true)
            return false
        return cleanup()
    }
}
