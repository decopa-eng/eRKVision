package dev.jdtech.jellyfin.domain.profiles.model

import kotlinx.serialization.Serializable

@Serializable
enum class HouseholdAspect { FIT, ZOOM, STRETCH }

@Serializable
enum class HouseholdSubtitleSize { SMALL, NORMAL, LARGE }

@Serializable
enum class HouseholdCaptionPreset { SYSTEM, WHITE_OUTLINE, YELLOW_OUTLINE, WHITE_BACKGROUND }

@Serializable
enum class HouseholdCaptionHeight { NORMAL, RAISED, HIGH }

@Serializable
enum class HouseholdTheme { CHAMPAGNE, PLATINUM }

@Serializable
enum class HouseholdLaunchScreen { HUB, FAVORITES, CONTINUE_WATCHING }

/** Portable user preferences, not hardware capabilities or audio-output policy. */
@Serializable
data class HouseholdPresentation(
    val aspect: HouseholdAspect = HouseholdAspect.FIT,
    val subtitleSize: HouseholdSubtitleSize = HouseholdSubtitleSize.NORMAL,
    val captionPreset: HouseholdCaptionPreset = HouseholdCaptionPreset.SYSTEM,
    val captionHeight: HouseholdCaptionHeight = HouseholdCaptionHeight.NORMAL,
    val theme: HouseholdTheme = HouseholdTheme.CHAMPAGNE,
    val launchScreen: HouseholdLaunchScreen = HouseholdLaunchScreen.HUB,
)
