package dev.jdtech.jellyfin.domain.profiles.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
    fun `portable export explicitly identifies v1 while legacy version omission remains readable`() {
        val original = state.copy(profiles = listOf(profile.copy(presentation = HouseholdPresentation(
            launchScreen = HouseholdLaunchScreen.FAVORITES, theme = HouseholdTheme.PLATINUM))))
        val portable = HouseholdBackup.portable(original)
        val encoded = HouseholdBackup.encode(original)
        val exported = Json.parseToJsonElement(encoded.decodeToString()).jsonObject
        assertEquals(JsonPrimitive(1), exported["schemaVersion"])
        assertEquals(portable, HouseholdBackup.decode(encoded))
        val legacy = Json.encodeToString(HouseholdProfiles.serializer(), portable).encodeToByteArray()
        assertEquals(false, Json.parseToJsonElement(legacy.decodeToString()).jsonObject.containsKey("schemaVersion"))
        assertEquals(portable, HouseholdBackup.decode(legacy))
        assertEquals(Json.parseToJsonElement(legacy.decodeToString()).jsonObject, JsonObject(exported - "schemaVersion"))
    }

    @Test
    fun `unsupported explicit backup schema versions are rejected`() {
        val exported = Json.parseToJsonElement(HouseholdBackup.encode(state).decodeToString()).jsonObject
        for (version in listOf(0, 2, Int.MAX_VALUE, -1)) {
            val invalid = JsonObject(exported + ("schemaVersion" to JsonPrimitive(version)))
            assertFails { HouseholdBackup.decode(invalid.toString().encodeToByteArray()) }
        }
    }

    @Test
    fun `ambiguous duplicate backup versions including escaped keys are rejected`() {
        val valid = HouseholdBackup.encode(state).decodeToString()
        for (prefix in listOf(
            """{"schemaVersion":2,""",
            """{"schemaVersion":1,""",
            """{"schema\u0056ersion":2,""",
            """{"schema\u0056ersion":1,""",
        )) {
            val invalid = prefix + valid.drop(1)
            val failure = assertFailsWith<IllegalArgumentException> {
                HouseholdBackup.decode(invalid.encodeToByteArray())
            }
            assertEquals("Duplicate household backup JSON member", failure.message)
        }
    }

    @Test
    fun `duplicate nested identity and access fields are rejected before restore`() {
        val valid = HouseholdBackup.encode(state).decodeToString()
        val invalid = listOf(
            valid.replace("\"id\":\"one\"", "\"id\":\"foreign\",\"id\":\"one\""),
            valid.replace("\"provider\":\"local-document\"", "\"provider\":\"jellyfin\",\"provider\":\"local-document\""),
            valid.replace("\"favorite\":true", "\"favorite\":false,\"favorite\":true"),
            valid.replace("\"favorite\":true", "\"favorite\":true,\"reopenAllowed\":true,\"reopenAllowed\":false"),
            valid.replace("\"favorite\":true", "\"favorite\":true,\"reopenAllowed\":true,\"reopen\\u0041llowed\":false"),
        )
        for (text in invalid) {
            require(text != valid)
            val failure = assertFailsWith<IllegalArgumentException> {
                HouseholdBackup.decode(text.encodeToByteArray())
            }
            assertEquals("Duplicate household backup JSON member", failure.message)
        }
    }

    @Test
    fun `oversized object member sets rejected before deserialization`() {
        val invalid = (1..65).joinToString(",", "{", "}") { "\"unknown$it\":0" }
        val failure = assertFailsWith<IllegalArgumentException> {
            HouseholdBackup.decode(invalid.encodeToByteArray())
        }
        assertEquals("Household backup JSON object exceeds member limit", failure.message)
    }

    @Test
    fun `separate object scopes and escaped key spelling remain compatible`() {
        val other = HouseholdProfile("two", "Ev: \"id\"")
        val original = state.copy(profiles = listOf(profile, other),
            viewing = listOf(local, local.copy(profileId = "two")))
        val valid = HouseholdBackup.encode(original).decodeToString()
        val escaped = valid.replace("\"schemaVersion\"", "\"schema\\u0056ersion\"")
        assertEquals(HouseholdBackup.portable(original), HouseholdBackup.decode(escaped.encodeToByteArray()))
        assertEquals(HouseholdBackup.portable(original), HouseholdBackup.decode(valid.encodeToByteArray()))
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
