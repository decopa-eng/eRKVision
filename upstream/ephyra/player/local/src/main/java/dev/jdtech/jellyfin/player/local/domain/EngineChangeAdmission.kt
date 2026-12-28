package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId

/**
 * A session-owned, serialized-thread admission rule, not a player or a switch executor.
 * One attempt for the entire session; invalidation cannot replenish the attempt budget.
 * The caller must attest all policy checks and capture the identity at the callback source.
 */
internal class EngineChangeAdmission {
    data class Identity(val itemId: ItemId, val sourceId: MediaSourceId, val generation: Long)

    data class Eligibility(
        val engine: PlayerEngineId,
        val verifiedVideoDecoderFailure: Boolean,
        val authorizedRemoteSource: Boolean,
        val compatibleOutputPolicy: Boolean,
        val stateTransferSupported: Boolean,
        val drmFree: Boolean,
        val active: Boolean,
        val localDocumentOnly: Boolean,
    )

    class Attempt internal constructor(val identity: Identity)

    private var current: Identity? = null
    private var lastGeneration: Long? = null
    private var attempted = false
    private var preparationStarted = false
    private var pending: Attempt? = null
    private var closed = false

    /** New load or invalidation boundary. Never reactivate an earlier generation. */
    fun bind(identity: Identity): Boolean {
        if (closed || identity.itemId.asString().isBlank() || identity.sourceId.asString().isBlank() ||
            identity.generation < 0 || lastGeneration?.let { identity.generation <= it } == true
        ) return false
        lastGeneration = identity.generation
        current = identity
        pending = null
        return true
    }

    fun reserve(observed: Identity, eligibility: Eligibility): Attempt? {
        if (closed || attempted || current != observed ||
            eligibility.engine != PlayerEngineId.EXOPLAYER ||
            !eligibility.verifiedVideoDecoderFailure || !eligibility.authorizedRemoteSource ||
            !eligibility.compatibleOutputPolicy || !eligibility.stateTransferSupported ||
            !eligibility.drmFree || !eligibility.active || eligibility.localDocumentOnly
        ) return null
        attempted = true
        return Attempt(observed).also { pending = it }
    }

    /** Non-consuming ownership check for suspended candidate preparation. */
    fun isPending(attempt: Attempt, observed: Identity): Boolean =
        !closed && pending === attempt && current == observed && attempt.identity == observed

    /** Exactly one candidate may be allocated for the reserved attempt. */
    fun beginPreparation(attempt: Attempt, observed: Identity): Boolean {
        if (preparationStarted || !isPending(attempt, observed)) return false
        preparationStarted = true
        return true
    }

    /** Recheck ownership immediately before the caller performs the irreversible handoff. */
    fun consume(attempt: Attempt, observed: Identity): Boolean {
        if (!isPending(attempt, observed)) return false
        pending = null
        return true
    }

    /** A failed/cancelled attempt is never retried automatically. */
    fun cancel(attempt: Attempt) {
        if (pending === attempt) pending = null
    }

    /** Stop, item replacement or loss of ownership; even a same-item reload needs a new token. */
    fun invalidate() {
        current = null
        pending = null
    }

    fun close() {
        closed = true
        invalidate()
    }
}
