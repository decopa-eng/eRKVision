package dev.jdtech.jellyfin.domain.profiles.model

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test

class HouseholdPeerStateTest {
    private val local = "00000000-0000-0000-0000-000000000001"
    private val peer = "00000000-0000-0000-0000-000000000002"
    private val profile = "00000000-0000-0000-0000-000000000003"
    private val media = "00000000-0000-0000-0000-000000000004"
    private val pairing = "00000000-0000-0000-0000-000000000005"
    private val key = HouseholdSyncKey(profile,media)
    private val initial = HouseholdPeerState(pairing,local,peer,setOf(key),setOf(profile))
    private fun update(sequence: Long, counter: Long, favorite: Boolean, device: String = peer): HouseholdPeerUpdate {
        val rev = HouseholdRevision(counter,device)
        return HouseholdPeerUpdate(pairing,sequence,rev,
            viewing = HouseholdViewingPatch(key,favorite = HouseholdVersioned(rev,favorite)))
    }

    @Test
    fun orderedReceiveUpdatesStateWithoutMutatingOriginal() {
        val first = initial.receive(peer,update(1,1,true))
        val second = first.receive(peer,update(2,2,false))
        assertEquals(0L,initial.sequence)
        assertEquals(true,first.viewing.single().favorite?.value)
        assertEquals(false,second.viewing.single().favorite?.value)
        assertEquals(2L,second.peerCounter)
    }

    @Test
    fun gapReplayAndReusedRevisionReject() {
        assertFailsWith<IllegalArgumentException> { initial.receive(peer,update(2,2,true)) }
        val first = initial.receive(peer,update(1,3,true))
        assertFailsWith<IllegalArgumentException> { first.receive(peer,update(1,3,true)) }
        assertFailsWith<IllegalArgumentException> { first.receive(peer,update(2,3,false)) }
        assertEquals(true,first.viewing.single().favorite?.value)
    }

    @Test
    fun wrongPeerPairingAndLocalRevisionReject() {
        val good = update(1,1,true)
        assertFailsWith<IllegalArgumentException> { initial.receive(local,good) }
        assertFailsWith<IllegalArgumentException> { initial.receive(peer,good.copy(pairingId=media)) }
        assertFailsWith<IllegalArgumentException> { initial.receive(peer,update(1,1,true,local)) }
    }

    @Test
    fun revokedPairingRejectsAllUpdates() {
        assertFailsWith<IllegalArgumentException> { initial.copy(revoked=true).receive(peer,update(1,1,true)) }
    }

    @Test
    fun mappingAndSeparateLocalProgressArePreserved() {
        val localProgress = HouseholdVersioned(HouseholdRevision(9,local),HouseholdProgress(12345,false))
        val state = initial.copy(observedCounter=9,viewing=listOf(HouseholdViewingPatch(key,progress=localProgress)))
        val next = state.receive(peer,update(1,2,true))
        assertEquals(localProgress,next.viewing.single().progress)
        assertEquals(9L,next.observedCounter)
        val bad = update(2,3,false)
        assertFailsWith<IllegalArgumentException> {
            next.receive(peer,bad.copy(viewing=bad.viewing!!.copy(key=HouseholdSyncKey(profile,pairing))))
        }
    }

    @Test
    fun presentationAndRevisionAreScoped() {
        val rev = HouseholdRevision(1,peer)
        val patch = HouseholdPresentationPatch(profile,HouseholdVersioned(rev,HouseholdPresentation(aspect=HouseholdAspect.ZOOM)))
        val message = HouseholdPeerUpdate(pairing,1,rev,presentation=patch)
        assertEquals(patch,initial.receive(peer,message).presentations.single())
        assertFailsWith<IllegalArgumentException> { initial.receive(peer,message.copy(presentation=patch.copy(profileId=media))) }
        assertFailsWith<IllegalArgumentException> { message.copy(revision=HouseholdRevision(2,peer)) }
    }

    @Test
    fun launchPreferenceWireAndJournalRoundTripRetainsStrictLegacyDefault() {
        val rev = HouseholdRevision(1, peer)
        val value = HouseholdPresentation(aspect = HouseholdAspect.ZOOM, theme = HouseholdTheme.PLATINUM)
        fun message(presentation: HouseholdPresentation) = HouseholdPeerUpdate(
            pairing, 1, rev, presentation = HouseholdPresentationPatch(profile, HouseholdVersioned(rev, presentation)))
        val legacy = HouseholdPeerUpdateCodec.encode(message(value))
        assertFalse(legacy.decodeToString().contains("launchScreen"))
        assertEquals(HouseholdLaunchScreen.HUB, HouseholdPeerUpdateCodec.decode(legacy).presentation!!.presentation.value.launchScreen)
        for (screen in HouseholdLaunchScreen.entries) {
            val expected = message(value.copy(launchScreen = screen))
            val encoded = HouseholdPeerUpdateCodec.encode(expected)
            assertEquals(expected, HouseholdPeerUpdateCodec.decode(encoded))
            val state = initial.receive(peer, HouseholdPeerUpdateCodec.decode(encoded))
            assertEquals(expected.presentation, state.presentations.single())
            assertEquals(state, HouseholdPeerStateCodec.decode(HouseholdPeerStateCodec.encode(state)))
            if (screen != HouseholdLaunchScreen.HUB) {
                assertTrue(encoded.decodeToString().contains(screen.name))
                assertFails { HouseholdPeerUpdateCodec.decode(encoded.decodeToString().replace(screen.name, "UNKNOWN_LAUNCH").encodeToByteArray()) }
            }
        }
    }
}
