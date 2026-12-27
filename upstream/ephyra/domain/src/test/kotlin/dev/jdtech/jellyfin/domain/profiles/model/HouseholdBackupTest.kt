package dev.jdtech.jellyfin.domain.profiles.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith

class HouseholdBackupTest {
    private val profile = HouseholdProfile("one", "Ev")
    private val local = HouseholdViewingState("one", HouseholdMediaKey("local-document", "a".repeat(64)),
        positionMs = 5000, favorite = true, displayTitle = "Film.mp4", reopenAllowed = true)
    private val state = HouseholdProfiles(profiles = listOf(profile), activeId = "one", viewing = listOf(local))

    @Test
    fun `round trip removes grants and server records without changing source state`() {
        val original = state.copy(viewing = state.viewing + local.copy(media = HouseholdMediaKey("jellyfin", "item")))
        val restored = HouseholdBackup.decode(HouseholdBackup.encode(original))
        assertEquals(state.copy(viewing = listOf(local.copy(reopenAllowed = false))), restored)
        assertEquals(true, original.viewing.first().reopenAllowed)
    }

    @Test
    fun `caption defaults remain compatible and new style survives portable backup`() {
        val restoredDefault = HouseholdBackup.decode(HouseholdBackup.encode(state))
        assertEquals(HouseholdPresentation(), restoredDefault.profiles.single().presentation)
        val chosen = HouseholdPresentation(captionPreset = HouseholdCaptionPreset.YELLOW_OUTLINE,
            captionHeight = HouseholdCaptionHeight.RAISED)
        val styled = state.copy(profiles = listOf(profile.copy(presentation = chosen)))
        assertEquals(chosen, HouseholdBackup.decode(HouseholdBackup.encode(styled)).profiles.single().presentation)
        assertEquals(HouseholdPresentation(), state.profiles.single().presentation)
    }

    @Test
    fun `deep backup nesting rejected before deserialization`() {
        for (depth in listOf(32, 100_000)) {
            val nested = "[".repeat(depth) + "0" + "]".repeat(depth)
            val input = """{"profiles":$nested}""".encodeToByteArray()
            val failure = assertFailsWith<IllegalArgumentException> { HouseholdBackup.decode(input) }
            assertEquals("Household backup JSON nesting exceeds inspection limit", failure.message)
        }
        val unknown = """{"future":[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[0]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]}""".encodeToByteArray()
        val failure = assertFailsWith<IllegalArgumentException> { HouseholdBackup.decode(unknown) }
        assertEquals("Household backup JSON nesting exceeds inspection limit", failure.message)
    }

    @Test
    fun `quoted brackets and escaped quotes preserve valid portable backup`() {
        val named = state.copy(profiles = listOf(profile.copy(name = "[".repeat(40) + "\"\\{}")))
        assertEquals(HouseholdBackup.portable(named), HouseholdBackup.decode(HouseholdBackup.encode(named)))
    }

    @Test
    fun `mismatched and unfinished backup structures rejected`() {
        for (bad in listOf("{]", "[}", """{"profiles": [}""", """{"profiles": [""", "{\"name\":\"unfinished")) {
            assertFailsWith<IllegalArgumentException> { HouseholdBackup.decode(bad.encodeToByteArray()) }
        }
    }

    @Test
    fun `malformed oversized and unauthorized input rejected`() {
        assertFails { HouseholdBackup.decode("{bad".encodeToByteArray()) }
        assertFails { HouseholdBackup.decode(ByteArray(HouseholdBackup.MAX_BYTES + 1)) }
        val valid = HouseholdBackup.encode(state).decodeToString()
        assertFails { HouseholdBackup.decode(valid.replace("\"local-document\"", "\"jellyfin\"").encodeToByteArray()) }
        assertFails { HouseholdBackup.decode(valid.replace("\"Film.mp4\"", "\"/private/Film.mp4\"").encodeToByteArray()) }
        assertFails { HouseholdBackup.decode(valid.replace("\"favorite\":true", "\"favorite\":true,\"reopenAllowed\":true").encodeToByteArray()) }
    }
}
