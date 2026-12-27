package dev.jdtech.jellyfin.domain.profiles.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class HouseholdPresentationTest {
    @Test
    fun `legacy profile without presentation reads safe defaults`() {
        val legacy = """{"id":"one","name":"One"}"""
        assertEquals(HouseholdPresentation(), Json.decodeFromString(HouseholdProfile.serializer(), legacy).presentation)
    }

    @Test
    fun `older presentation defaults to champagne and alternate theme round trips`() {
        val old = """{"aspect":"ZOOM","subtitleSize":"LARGE"}"""
        val legacy = Json.decodeFromString(HouseholdPresentation.serializer(), old)
        assertEquals(HouseholdTheme.CHAMPAGNE, legacy.theme)
        val chosen = legacy.copy(theme = HouseholdTheme.PLATINUM)
        val encoded = Json.encodeToString(HouseholdPresentation.serializer(), chosen)
        assertEquals(chosen, Json.decodeFromString(HouseholdPresentation.serializer(), encoded))
        assertFails { Json.decodeFromString(HouseholdPresentation.serializer(), encoded.replace("PLATINUM", "INVALID")) }
        val household = HouseholdProfiles(profiles = listOf(HouseholdProfile("one", "One", presentation = chosen)), activeId = "one")
        assertEquals(household, HouseholdBackup.decode(HouseholdBackup.encode(household)))
    }

    @Test
    fun `launch screen defaults and explicit choices round trip without changing theme`() {
        val legacy = Json.decodeFromString(HouseholdPresentation.serializer(), """{"theme":"PLATINUM"}""")
        assertEquals(HouseholdLaunchScreen.HUB, legacy.launchScreen)
        for (screen in HouseholdLaunchScreen.entries) {
            val chosen = legacy.copy(launchScreen = screen)
            val household = HouseholdProfiles(profiles = listOf(HouseholdProfile("one", "One", presentation = chosen)), activeId = "one")
            assertEquals(household, HouseholdBackup.decode(HouseholdBackup.encode(household)))
        }
        assertFails { Json.decodeFromString(HouseholdPresentation.serializer(), """{"launchScreen":"INVALID"}""") }
    }

    @Test
    fun `explicit choices round trip and invalid enum is rejected`() {
        val value = HouseholdProfile("one", "One", presentation = HouseholdPresentation(HouseholdAspect.STRETCH, HouseholdSubtitleSize.SMALL))
        val encoded = Json.encodeToString(HouseholdProfile.serializer(), value)
        assertEquals(value, Json.decodeFromString(HouseholdProfile.serializer(), encoded))
        assertFails { Json.decodeFromString(HouseholdProfile.serializer(), encoded.replace("STRETCH", "INVALID")) }
    }
}
