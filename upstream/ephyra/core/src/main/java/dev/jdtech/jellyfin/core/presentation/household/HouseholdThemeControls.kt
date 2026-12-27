package dev.jdtech.jellyfin.core.presentation.household

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdLaunchScreen

private fun themeLabel(theme: HouseholdTheme): Int = when (theme) {
    HouseholdTheme.CHAMPAGNE -> R.string.erk_theme_champagne
    HouseholdTheme.PLATINUM -> R.string.erk_theme_platinum
}

@Composable
internal fun HouseholdThemeControls(
    current: HouseholdTheme,
    busy: Boolean,
    onChange: (HouseholdTheme) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    TextButton(enabled = !busy, onClick = { open = true }) {
        Text(stringResource(R.string.erk_household_theme) + ": " + stringResource(themeLabel(current)))
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.erk_household_theme)) },
        text = {
            Column {
                HouseholdTheme.entries.forEach { theme ->
                    val name = stringResource(themeLabel(theme))
                    TextButton(enabled = !busy, onClick = { open = false; if (theme != current) onChange(theme) }) {
                        Text(if (theme == current) stringResource(R.string.erk_household_selected, name) else name)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(R.string.erk_household_cancel)) }
        },
    )
}

internal fun launchScreenLabel(screen: HouseholdLaunchScreen): Int = when (screen) {
    HouseholdLaunchScreen.HUB -> R.string.erk_launch_hub
    HouseholdLaunchScreen.FAVORITES -> R.string.erk_launch_favorites
    HouseholdLaunchScreen.CONTINUE_WATCHING -> R.string.erk_launch_continue
}

@Composable
internal fun HouseholdLaunchScreenControls(
    current: HouseholdLaunchScreen,
    busy: Boolean,
    onChange: (HouseholdLaunchScreen) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    TextButton(enabled = !busy, onClick = { open = true }) {
        Text(stringResource(R.string.erk_launch_screen) + ": " + stringResource(launchScreenLabel(current)))
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.erk_launch_screen)) },
        text = {
            Column {
                Text(stringResource(R.string.erk_launch_notice))
                HouseholdLaunchScreen.entries.forEach { screen ->
                    val name = stringResource(launchScreenLabel(screen))
                    TextButton(enabled = !busy, onClick = { open = false; if (screen != current) onChange(screen) }) {
                        Text(if (screen == current) stringResource(R.string.erk_household_selected, name) else name)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(R.string.erk_household_cancel)) }
        },
    )
}
