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
