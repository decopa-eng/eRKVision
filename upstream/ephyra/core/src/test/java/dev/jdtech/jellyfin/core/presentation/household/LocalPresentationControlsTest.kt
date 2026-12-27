package dev.jdtech.jellyfin.core.presentation.household

import dev.jdtech.jellyfin.domain.profiles.model.HouseholdCaptionHeight
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdCaptionPreset
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdLaunchScreen
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdLibraryFilter
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPresentationControlsTest {
    @Test
    fun defaultsPreserveAspectAndNormalSubtitleSize() {
        val defaults = LocalPresentationSettings()
        assertEquals(LocalAspect.FIT, defaults.aspect)
        assertEquals(LocalSubtitleSize.NORMAL, defaults.subtitleSize)
        assertTrue(LocalSubtitleSize.SMALL.fraction < LocalSubtitleSize.NORMAL.fraction)
        assertTrue(LocalSubtitleSize.NORMAL.fraction < LocalSubtitleSize.LARGE.fraction)
        assertEquals(LocalSubtitleSize.NORMAL, defaults.copy(aspect = LocalAspect.ZOOM).subtitleSize)
    }

    @Test
    fun themeOnlyDifferenceDoesNotEnablePlaybackSave() {
        val defaults = LocalPresentationSettings()
        val changed = defaults.copy(theme = HouseholdTheme.PLATINUM)
        assertFalse(defaults.hasUnsavedPlaybackSettings(null))
        assertFalse(defaults.hasUnsavedPlaybackSettings(defaults))
        assertFalse(defaults.hasUnsavedPlaybackSettings(changed))
        assertFalse(changed.hasUnsavedPlaybackSettings(defaults))
        assertTrue(changed.copy(aspect = LocalAspect.ZOOM).hasUnsavedPlaybackSettings(defaults))
        assertTrue(changed.copy(subtitleSize = LocalSubtitleSize.LARGE).hasUnsavedPlaybackSettings(defaults))
        assertTrue(changed.copy(captionPreset = HouseholdCaptionPreset.YELLOW_OUTLINE).hasUnsavedPlaybackSettings(defaults))
        assertTrue(changed.copy(captionHeight = HouseholdCaptionHeight.HIGH).hasUnsavedPlaybackSettings(defaults))
    }

    @Test
    fun launchScreenOnlyDifferenceDoesNotEnablePlaybackSave() {
        val defaults = LocalPresentationSettings()
        val changed = defaults.copy(launchScreen = HouseholdLaunchScreen.FAVORITES, theme = HouseholdTheme.PLATINUM)
        assertFalse(defaults.hasUnsavedPlaybackSettings(changed))
        assertFalse(changed.hasUnsavedPlaybackSettings(defaults))
        assertTrue(changed.copy(aspect = LocalAspect.ZOOM).hasUnsavedPlaybackSettings(defaults))
    }

    @Test
    fun launchFilterRequiresAccessibleProfileAndMapsOnlyLocalViews() {
        for (screen in HouseholdLaunchScreen.entries) assertNull(launchFilterFor(screen, false))
        assertNull(launchFilterFor(HouseholdLaunchScreen.HUB, true))
        assertEquals(HouseholdLibraryFilter.FAVORITES, launchFilterFor(HouseholdLaunchScreen.FAVORITES, true))
        assertEquals(HouseholdLibraryFilter.IN_PROGRESS, launchFilterFor(HouseholdLaunchScreen.CONTINUE_WATCHING, true))
    }

    @Test
    fun speedChoicesUseTurkishDecimalSeparatorAndIncludeNormalSpeed() {
        assertEquals(listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f), localPlaybackSpeeds)
        assertEquals("0,75×", speedLabel(0.75f))
        assertEquals("1×", speedLabel(1f))
        assertEquals("2×", speedLabel(2f))
    }
}
