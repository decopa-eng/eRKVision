package dev.jdtech.jellyfin.core.presentation.household

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme

/** UI tokens derived from the owner-approved black/platinum/champagne artwork. */
internal object ErkHouseholdPalette {
    val Obsidian = Color(0xFF0B0B0D)
    val Surface = Color(0xFF16171A)
    val Platinum = Color(0xFFE6E4E0)
    val MutedPlatinum = Color(0xFFB6B5B3)
    val Champagne = Color(0xFFD8BB83)
    val Outline = Color(0xFF8C8983)

    val scheme = darkColorScheme(
        primary = Champagne,
        onPrimary = Obsidian,
        primaryContainer = Color(0xFF403524),
        onPrimaryContainer = Color(0xFFF5DEAD),
        secondary = Platinum,
        onSecondary = Obsidian,
        secondaryContainer = Color(0xFF333437),
        onSecondaryContainer = Platinum,
        tertiary = Color(0xFFC7C4C1),
        onTertiary = Obsidian,
        tertiaryContainer = Color(0xFF3B3936),
        onTertiaryContainer = Platinum,
        background = Obsidian,
        onBackground = Platinum,
        surface = Surface,
        onSurface = Platinum,
        surfaceVariant = Color(0xFF292A2D),
        onSurfaceVariant = MutedPlatinum,
        outline = Outline,
        outlineVariant = Color(0xFF414145),
        surfaceDim = Obsidian,
        surfaceBright = Color(0xFF343539),
        surfaceContainerLowest = Color(0xFF080809),
        surfaceContainerLow = Color(0xFF111214),
        surfaceContainer = Surface,
        surfaceContainerHigh = Color(0xFF212225),
        surfaceContainerHighest = Color(0xFF2C2D30),
        inverseSurface = Platinum,
        inverseOnSurface = Obsidian,
        inversePrimary = Color(0xFF725620),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF76251F),
        onErrorContainer = Color(0xFFFFDAD6),
        scrim = Color.Black,
    )
}

@Composable
internal fun ErkHouseholdTheme(
    theme: HouseholdTheme = HouseholdTheme.CHAMPAGNE,
    content: @Composable () -> Unit,
) {
    // Keep the approved dark brand and logo; choose only its primary accent.
    // Local hub preference does not change upstream server or playback theme.
    val base = ErkHouseholdPalette.scheme
    val scheme = when (theme) {
        HouseholdTheme.CHAMPAGNE -> base
        HouseholdTheme.PLATINUM -> base.copy(
            primary = ErkHouseholdPalette.Platinum,
            onPrimary = ErkHouseholdPalette.Obsidian,
            primaryContainer = Color(0xFF333437),
            onPrimaryContainer = ErkHouseholdPalette.Platinum,
            inversePrimary = Color(0xFF515358),
            surfaceTint = ErkHouseholdPalette.Platinum,
        )
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
internal fun ErkHouseholdBrandHeader() {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = painterResource(R.drawable.erkvision_adaptive_foreground),
            contentDescription = null,
            modifier = Modifier.size(64.dp),
        )
        Column {
            Text("eRKVISION", style = MaterialTheme.typography.headlineMedium,
                color = ErkHouseholdPalette.Platinum)
            Text("BEYOND THE SCREEN", style = MaterialTheme.typography.labelMedium,
                color = ErkHouseholdPalette.Champagne)
        }
    }
}
