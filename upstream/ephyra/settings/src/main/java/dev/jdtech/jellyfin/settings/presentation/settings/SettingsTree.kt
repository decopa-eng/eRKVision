package dev.jdtech.jellyfin.settings.presentation.settings

import android.os.Build
import dev.jdtech.jellyfin.domain.server.model.ServerCapabilities
import dev.jdtech.jellyfin.domain.server.port.CurrentServerCapabilities
import dev.jdtech.jellyfin.settings.R
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.SubtitlePosition
import dev.jdtech.jellyfin.settings.domain.Constants
import dev.jdtech.jellyfin.settings.domain.bounded
import dev.jdtech.jellyfin.settings.presentation.enums.AppVariant
import dev.jdtech.jellyfin.settings.presentation.models.Preference
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceDynamicSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceGroup
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceIntInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceIntSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceLongInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceMultiSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceRemoteButton
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSwitch
import dev.jdtech.jellyfin.settings.presentation.models.isShownFor
import javax.inject.Inject

/**
 * What every settings page shares (#969): the preferences, the app variant and the server's
 * capabilities, and the code that turns a page's rows into what the screen shows ([present]) and
 * saves a change ([save]). Each page lists its own rows in its own [SettingsPageViewModel].
 */
class SettingsTree
@Inject
constructor(
    val appPreferences: AppPreferences,
    val appVariant: AppVariant = AppVariant.PHONE,
    /** #769: read on every load, as the server may have changed since the last one. */
    private val serverCapabilities: CurrentServerCapabilities = CurrentServerCapabilities {
        ServerCapabilities.ALL
    },
) {
    /**
     * The rows of [groups] this app variant, the server and the Android version show, with their
     * current values. A boolean dependency that is off disables a row; it does not hide it. Empty
     * groups are left out. [dynamicOptions] fill a [PreferenceDynamicSelect].
     */
    fun present(
        groups: List<PreferenceGroup>,
        dynamicOptions: List<Pair<String?, String>> = emptyList(),
    ): List<PreferenceGroup> {
        val capabilities = serverCapabilities.get()
        return groups
            .filter { it.serverFeature.isShownFor(capabilities) }
            .map { group ->
                group.copy(
                    preferences =
                        group.preferences
                            .filter { it.supportedDeviceTypes.contains(appVariant) }
                            .filter { it.serverFeature.isShownFor(capabilities) }
                            .filter { preference ->
                                preference.minSdk?.let { sdk -> Build.VERSION.SDK_INT >= sdk }
                                    ?: true
                            }
                            .map { preference ->
                                withValue(preference, capabilities, dynamicOptions)
                            },
                )
            }
            .filter { it.preferences.isNotEmpty() }
    }

    private fun Preference.dependenciesMet() = dependencies.all { appPreferences.getValue(it) }

    private fun withValue(
        preference: Preference,
        capabilities: ServerCapabilities,
        dynamicOptions: List<Pair<String?, String>>,
    ): Preference =
        when (preference) {
            is PreferenceSwitch ->
                preference.copy(
                    enabled = preference.enabled && preference.dependenciesMet(),
                    value = appPreferences.getValue(preference.backendPreference),
                )
            is PreferenceSelect ->
                preference
                    .copy(
                        enabled = preference.enabled && preference.dependenciesMet(),
                        value = appPreferences.getValue(preference.backendPreference).let { value ->
                            if (preference.backendPreference == appPreferences.subtitlePosition)
                                SubtitlePosition.fromPreference(value).key
                            else value
                        },
                    )
                    .let {
                        if (
                            it.backendPreference == appPreferences.playerAutoPlayNext &&
                                !capabilities.autoPlayNextSetting
                        ) {
                            it.withoutServerChoice()
                        } else {
                            it
                        }
                    }
            is PreferenceMultiSelect ->
                preference.copy(
                    enabled = preference.enabled && preference.dependenciesMet(),
                    value = appPreferences.getValue(preference.backendPreference),
                )
            is PreferenceIntInput ->
                preference.copy(
                    enabled = preference.enabled && preference.dependenciesMet(),
                    // CE (#559): shown as the app uses it.
                    value =
                        appPreferences.bounded(
                            preference.backendPreference,
                            appPreferences.getValue(preference.backendPreference),
                        ),
                )
            is PreferenceLongInput ->
                preference.copy(
                    enabled = preference.enabled && preference.dependenciesMet(),
                    value = appPreferences.getValue(preference.backendPreference),
                )
            is PreferenceIntSelect ->
                preference.copy(
                    enabled = preference.enabled && preference.dependenciesMet(),
                    value = appPreferences.getValue(preference.backendPreference),
                )
            is PreferenceDynamicSelect ->
                preference.copy(
                    enabled = preference.enabled && preference.dependenciesMet(),
                    dynamicOptions = dynamicOptions,
                    value = appPreferences.getValue(preference.backendPreference),
                )
            is PreferenceRemoteButton ->
                preference.copy(value = appPreferences.getValue(preference.backendPreference))
            else -> preference
        }

    /** Saves the value [preference] carries; a bounded number is clamped first (#559). */
    fun save(preference: Preference) {
        when (preference) {
            is PreferenceSwitch ->
                appPreferences.setValue(preference.backendPreference, preference.value)
            is PreferenceSelect ->
                appPreferences.setValue(
                    preference.backendPreference,
                    if (preference.backendPreference == appPreferences.subtitlePosition)
                        SubtitlePosition.fromPreference(preference.value).key
                    else preference.value,
                )
            is PreferenceMultiSelect ->
                appPreferences.setValue(preference.backendPreference, preference.value)
            is PreferenceIntInput ->
                appPreferences.setValue(
                    preference.backendPreference,
                    appPreferences.bounded(preference.backendPreference, preference.value),
                )
            is PreferenceLongInput ->
                appPreferences.setValue(preference.backendPreference, preference.value)
            is PreferenceIntSelect ->
                appPreferences.setValue(preference.backendPreference, preference.value)
            is PreferenceDynamicSelect ->
                appPreferences.setValue(preference.backendPreference, preference.value)
            is PreferenceRemoteButton -> saveRemoteButton(preference)
        }
    }

    /**
     * CE (#1216): a button does one action, so the actions that had it before lose it. The player
     * would otherwise pick one of them by order, which the settings wouldn't show.
     */
    private fun saveRemoteButton(preference: PreferenceRemoteButton) {
        if (preference.value != 0) {
            appPreferences.playerTvButtons
                .filter { it.backendName != preference.backendPreference.backendName }
                .filter { appPreferences.getValue(it) == preference.value }
                .forEach { appPreferences.setValue(it, 0) }
        }
        appPreferences.setValue(preference.backendPreference, preference.value)
    }

    /**
     * #769: the "Play next episode automatically" select for a server without the setting: Always
     * and Never only, without the summary that explains "Use server setting". A stored "server"
     * shows as Always, which is what the player does when the server has no setting to follow
     * (`resolveAutoPlayNext`). Nothing is written until the user picks one.
     */
    private fun PreferenceSelect.withoutServerChoice() =
        copy(
            descriptionStringRes = null,
            options = R.array.ce_player_autoplay_next_local,
            optionValues = R.array.ce_player_autoplay_next_local_values,
            value =
                if (value == Constants.PlayerAutoPlayNext.OFF) Constants.PlayerAutoPlayNext.OFF
                else Constants.PlayerAutoPlayNext.ON,
        )
}
