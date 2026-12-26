package dev.jdtech.jellyfin.application.downloads.service

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class MediaStreamRetrySchedulerTest {
    @Test fun cooldownAndOwnershipAreIndependent() {
        val admission = MediaStreamRetryAdmission()
        assertTrue(admission.reserve(1, 0))
        assertFalse(admission.reserve(1, 90_000))
        assertTrue(admission.reserve(2, 90_000))
        admission.complete(1)
        assertTrue(admission.reserve(1, 90_000))
        admission.complete(1)
        assertFalse(admission.reserve(1, 119_999))
        assertTrue(admission.reserve(1, 120_000))
    }

    @Test fun pruningDoesNotReleaseAnExecutingRequest() {
        val admission = MediaStreamRetryAdmission()
        assertTrue(admission.reserve(1, 0))
        admission.retainActive(emptySet())
        assertFalse(admission.reserve(1, 90_000))
        admission.complete(1)
        assertTrue(admission.reserve(1, 90_000))
    }

    @Test fun inactiveCompletedTransferDoesNotKeepCooldown() {
        val admission = MediaStreamRetryAdmission()
        assertTrue(admission.reserve(1, 0))
        assertTrue(admission.reserve(2, 0))
        admission.complete(1)
        admission.complete(2)
        admission.retainActive(setOf(2))
        assertTrue(admission.reserve(1, 1))
        assertFalse(admission.reserve(2, 1))
    }
}
