package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class EngineChangeAdmissionTest {
    private val identity = EngineChangeAdmission.Identity("episode".toItemId(), "version".toMediaSourceId(), 1)
    private val eligible = EngineChangeAdmission.Eligibility(
        engine = PlayerEngineId.EXOPLAYER,
        verifiedVideoDecoderFailure = true,
        authorizedRemoteSource = true,
        compatibleOutputPolicy = true,
        stateTransferSupported = true,
        drmFree = true,
        active = true,
        localDocumentOnly = false,
    )

    @Test fun oneReservationAndOneConsumptionForEntireSession() {
        val gate = EngineChangeAdmission()
        assertTrue(gate.bind(identity))
        val token = assertNotNull(gate.reserve(identity, eligible))
        assertNull(gate.reserve(identity, eligible))
        assertTrue(gate.consume(token, identity))
        assertFalse(gate.consume(token, identity))
        val next = identity.copy(itemId = "next".toItemId(), generation = 2)
        assertTrue(gate.bind(next))
        assertNull(gate.reserve(next, eligible))
    }

    @Test fun allPolicyVetoesFailClosedWithoutSpendingBudget() {
        val gate = EngineChangeAdmission()
        assertTrue(gate.bind(identity))
        val vetoes = listOf(
            eligible.copy(engine = PlayerEngineId.MPV),
            eligible.copy(verifiedVideoDecoderFailure = false),
            eligible.copy(authorizedRemoteSource = false),
            eligible.copy(compatibleOutputPolicy = false),
            eligible.copy(stateTransferSupported = false),
            eligible.copy(drmFree = false),
            eligible.copy(active = false),
            eligible.copy(localDocumentOnly = true),
        )
        for (veto in vetoes) assertNull(gate.reserve(identity, veto))
        assertNotNull(gate.reserve(identity, eligible))
    }

    @Test fun staleCallbacksAndForgedTokensCannotConsumeAttempt() {
        val gate = EngineChangeAdmission()
        assertTrue(gate.bind(identity))
        for (stale in listOf(identity.copy(itemId = "other".toItemId()), identity.copy(sourceId = "other".toMediaSourceId()),
            identity.copy(generation = 0), identity.copy(generation = 2))) {
            assertNull(gate.reserve(stale, eligible))
        }
        val token = assertNotNull(gate.reserve(identity, eligible))
        assertFalse(gate.consume(EngineChangeAdmission.Attempt(identity), identity))
        assertFalse(gate.consume(token, identity.copy(sourceId = "other".toMediaSourceId())))
        assertTrue(gate.consume(token, identity))
    }

    @Test fun reloadAndInvalidationNeverReactivateOldGeneration() {
        val gate = EngineChangeAdmission()
        assertTrue(gate.bind(identity))
        val token = assertNotNull(gate.reserve(identity, eligible))
        gate.invalidate()
        assertFalse(gate.bind(identity))
        assertFalse(gate.consume(token, identity))
        val reload = identity.copy(generation = 2)
        assertTrue(gate.bind(reload))
        assertFalse(gate.consume(token, reload))
        assertNull(gate.reserve(reload, eligible))
    }

    @Test fun cancellationAndClosureDoNotRestoreBudget() {
        val gate = EngineChangeAdmission()
        assertTrue(gate.bind(identity))
        val token = assertNotNull(gate.reserve(identity, eligible))
        gate.cancel(token)
        assertFalse(gate.consume(token, identity))
        assertNull(gate.reserve(identity, eligible))
        gate.close()
        assertFalse(gate.bind(identity.copy(generation = 2)))
        assertNull(gate.reserve(identity, eligible))
    }

    @Test fun invalidBindingsAndUnboundSessionCannotReserve() {
        val gate = EngineChangeAdmission()
        assertNull(gate.reserve(identity, eligible))
        assertFalse(gate.bind(identity.copy(itemId = "".toItemId())))
        assertFalse(gate.bind(identity.copy(sourceId = "".toMediaSourceId())))
        assertFalse(gate.bind(identity.copy(generation = -1)))
        assertTrue(gate.bind(identity))
        assertFalse(gate.bind(identity.copy(generation = 0)))
        assertNotNull(gate.reserve(identity, eligible))
    }
}
