package dev.jdtech.jellyfin.ce.presentation.settings

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.jdtech.jellyfin.settings.R as SettingsR
import dev.jdtech.jellyfin.settings.domain.AppCaches
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.SubtitlePosition
import dev.jdtech.jellyfin.settings.presentation.subtitle.SubtitleStyleAction
import dev.jdtech.jellyfin.settings.presentation.subtitle.SubtitleStyleViewModel
import dev.jdtech.jellyfin.settings.presentation.enums.AppVariant
import dev.jdtech.jellyfin.settings.presentation.models.Preference
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceAction
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceCategory
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceDynamicSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceIntInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSwitch
import dev.jdtech.jellyfin.settings.presentation.settings.CacheSettingsViewModel
import dev.jdtech.jellyfin.settings.presentation.settings.DownloadSettingsViewModel
import dev.jdtech.jellyfin.settings.presentation.settings.InterfaceSettingsViewModel
import dev.jdtech.jellyfin.settings.presentation.settings.PlayerSettingsViewModel
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsAction
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsEvent
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsPage
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsPageViewModel
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsTree
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsViewModel
import dev.jdtech.jellyfin.settings.presentation.settings.SubtitleStyleSettingsViewModel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

/**
 * #969: each settings page has its own view model. What moved there from the one view model: the
 * rows of the page, the bounds on load and save, the dependencies, the storage options, Smart
 * Downloads' start date, Clear cache, and the rows that open other pages and screens.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class SettingsPagesTest {
    private lateinit var context: Context
    private lateinit var appPreferences: AppPreferences

    @BeforeEach
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        appPreferences =
            AppPreferences(context.getSharedPreferences("settings_pages", Context.MODE_PRIVATE))
    }

    private fun tree(variant: AppVariant = AppVariant.PHONE) = SettingsTree(appPreferences, variant)

    private fun SettingsPageViewModel.rows(): List<Preference> {
        loadPreferences()
        // The load runs on the main looper; the Downloads page reads the storage on the
        // dispatcher it was given, which in these tests runs at once.
        shadowOf(Looper.getMainLooper()).idle()
        return state.value.preferenceGroups.flatMap { it.preferences }
    }

    private inline fun <reified T : Preference> SettingsPageViewModel.row(name: Int): T =
        rows().filterIsInstance<T>().first { it.nameStringResource == name }

    private fun SettingsPageViewModel.nextEvent(action: () -> Unit): SettingsEvent = runBlocking {
        action()
        withTimeout(1_000) { events.first() }
    }

    @Test
    fun subtitlePositionInvalidPreferenceFallsBackConsistently() {
        val tv = SubtitleStyleSettingsViewModel(tree(AppVariant.TV))
        for (invalid in listOf(null, "", "unknown", "HIGH")) {
            appPreferences.setValue(appPreferences.subtitlePosition, invalid)
            val tvRow = tv.row<PreferenceSelect>(SettingsR.string.subtitle_position)
            assertEquals("normal", tvRow.value)
            val phone = SubtitleStyleViewModel(appPreferences)
            assertEquals(SubtitlePosition.NORMAL, phone.state.value.position)
            val phoneRow = phone.state.value.preferenceGroups.flatMap { it.preferences }
                .filterIsInstance<PreferenceSelect>().single { it.nameStringResource == SettingsR.string.subtitle_position }
            assertEquals("normal", phoneRow.value)
            tv.onAction(SettingsAction.OnUpdate(tvRow.copy(value = invalid)))
            assertEquals("normal", appPreferences.getValue(appPreferences.subtitlePosition))
            appPreferences.setValue(appPreferences.subtitlePosition, "raised")
            phone.onAction(SubtitleStyleAction.OnUpdate(phoneRow.copy(value = invalid)))
            assertEquals("normal", appPreferences.getValue(appPreferences.subtitlePosition))
            assertEquals(SubtitlePosition.NORMAL, phone.state.value.position)
        }
    }

    @Test
    fun subtitlePositionPersistsAcrossSettingsPages() {
        val tv = SubtitleStyleSettingsViewModel(tree(AppVariant.TV))
        val row = tv.row<PreferenceSelect>(SettingsR.string.subtitle_position)
        assertEquals("normal", row.value)
        assertEquals(listOf("normal", "raised", "high"), context.resources.getStringArray(row.optionValues).toList())
        tv.onAction(SettingsAction.OnUpdate(row.copy(value = "raised")))
        assertEquals("raised", appPreferences.getValue(appPreferences.subtitlePosition))
        val phone = SubtitleStyleViewModel(appPreferences)
        assertEquals(SubtitlePosition.RAISED, phone.state.value.position)
        val phoneRow = phone.state.value.preferenceGroups.flatMap { it.preferences }
            .filterIsInstance<PreferenceSelect>().single { it.nameStringResource == SettingsR.string.subtitle_position }
        phone.onAction(SubtitleStyleAction.OnUpdate(phoneRow.copy(value = "high")))
        assertEquals(SubtitlePosition.HIGH, phone.state.value.position)
        assertEquals("high", tv.row<PreferenceSelect>(SettingsR.string.subtitle_position).value)
        tv.onAction(SettingsAction.OnUpdate(row.copy(value = "normal")))
        assertEquals(SubtitlePosition.NORMAL, SubtitleStyleViewModel(appPreferences).state.value.position)
    }

    @Test
    fun `each page shows only its own rows`() {
        for (variant in AppVariant.entries) {
            for (page in SettingsPage.entries) {
                val rows =
                    settingsPageViewModel(context, tree(variant), page.path).rows().map {
                        it.nameStringResource
                    }
                val others =
                    SettingsPage.entries
                        .filter { it != page }
                        .flatMap { settingsPageViewModel(context, tree(variant), it.path).rows() }
                        // The same switch can be on two pages only as a row that opens another.
                        .filterNot { it is PreferenceCategory }
                        .map { it.nameStringResource }
                assertTrue(
                    rows.filterNot { it in pageNames }.none { it in others },
                    "$variant $page shares rows with another page",
                )
            }
        }
    }

    private val pageNames = SettingsPage.entries.map { it.nameStringResource }

    @Test
    fun `a number out of range is shown and saved within its bounds`() {
        appPreferences.setValue(appPreferences.subtitleFontScale, 500)
        appPreferences.setValue(appPreferences.stillWatchingPromptTimeoutSeconds, 1)
        appPreferences.setValue(appPreferences.smartDownloadsKeepReady, 0)

        val subtitles = SubtitleStyleSettingsViewModel(tree(AppVariant.TV))
        val scale = subtitles.row<PreferenceIntInput>(SettingsR.string.subtitle_font_scale)
        assertEquals(200, scale.value)
        subtitles.onAction(SettingsAction.OnUpdate(scale.copy(value = 10)))
        assertEquals(50, appPreferences.getValue(appPreferences.subtitleFontScale))

        val player = PlayerSettingsViewModel(context, tree())
        val timeout =
            player.row<PreferenceIntInput>(
                SettingsR.string.pref_player_still_watching_prompt_timeout,
            )
        assertEquals(5, timeout.value)
        player.onAction(SettingsAction.OnUpdate(timeout.copy(value = 0)))
        assertEquals(5, appPreferences.getValue(appPreferences.stillWatchingPromptTimeoutSeconds))

        val downloads = DownloadSettingsViewModel(context, tree(), Dispatchers.Unconfined)
        val keep = downloads.row<PreferenceIntInput>(SettingsR.string.pref_download_smart_keep)
        assertEquals(1, keep.value)
        downloads.onAction(SettingsAction.OnUpdate(keep.copy(value = -3)))
        assertEquals(1, appPreferences.getValue(appPreferences.smartDownloadsKeepReady))
    }

    @Test
    fun `a row whose switch is off is shown disabled`() {
        appPreferences.setValue(appPreferences.playerGestures, false)
        val player = PlayerSettingsViewModel(context, tree())

        assertTrue(player.row<PreferenceSwitch>(SettingsR.string.player_gestures).enabled)
        assertFalse(player.row<PreferenceSwitch>(SettingsR.string.player_gestures_seek).enabled)
    }

    @Test
    fun `turning Smart Downloads on starts it from now, turning it off does not`() {
        val downloads = DownloadSettingsViewModel(context, tree(), Dispatchers.Unconfined)
        val smart = downloads.row<PreferenceSwitch>(SettingsR.string.pref_download_smart)

        downloads.onAction(SettingsAction.OnUpdate(smart.copy(value = false)))
        assertEquals(0L, appPreferences.getValue(appPreferences.smartDownloadsSince))

        downloads.onAction(SettingsAction.OnUpdate(smart.copy(value = true)))
        assertTrue(appPreferences.getValue(appPreferences.smartDownloadsSince) > 0L)
        assertTrue(appPreferences.getValue(appPreferences.smartDownloads))
    }

    @Test
    fun `the storage select lists the device's storage`() {
        val storage =
            DownloadSettingsViewModel(context, tree(), Dispatchers.Unconfined)
                .row<PreferenceDynamicSelect>(SettingsR.string.pref_download_storage_location)

        assertEquals("0", storage.dynamicOptions.first().first)
    }

    @Test
    fun `Clear cache clears the caches and says so`() {
        var cleared = false
        val cache =
            CacheSettingsViewModel(
                tree(),
                object : AppCaches {
                    override suspend fun clear() {
                        cleared = true
                    }
                },
            )
        val clear = cache.row<PreferenceAction>(SettingsR.string.settings_clear_cache_title)

        val event = cache.nextEvent { clear.onClick(clear) }

        assertEquals(SettingsEvent.CacheCleared, event)
        assertTrue(cleared)
    }

    @Test
    fun `the top page opens each page below it by its path`() {
        val settings = SettingsViewModel(tree())
        val categories = settings.rows().filterIsInstance<PreferenceCategory>()
        val below = SettingsPage.entries.filter { it.parent == SettingsPage.ROOT }

        for (page in below.filter { it != SettingsPage.PERMISSIONS }) {
            val row = categories.first { it.nameStringResource == page.nameStringResource }
            assertEquals(
                SettingsEvent.NavigateToSettings(page.path),
                settings.nextEvent { row.onClick(row) },
            )
        }
        val users = categories.first { it.nameStringResource == SettingsR.string.users }
        assertEquals(SettingsEvent.NavigateToUsers, settings.nextEvent { users.onClick(users) })
    }

    @Test
    fun `the profile row is a PIN on TV and a lock on phone`() {
        val tv = SettingsViewModel(tree(AppVariant.TV)).rows().map { it.nameStringResource }
        val phone = SettingsViewModel(tree(AppVariant.PHONE)).rows().map { it.nameStringResource }

        assertTrue(SettingsR.string.ce_settings_profile_pin in tv)
        assertTrue(SettingsR.string.ce_settings_profile_lock in phone)
    }

    @Test
    fun `Player opens mpv options as a page and subtitle style as a screen`() {
        val player = PlayerSettingsViewModel(context, tree())
        val categories = player.rows().filterIsInstance<PreferenceCategory>()
        val mpv = categories.first { it.nameStringResource == SettingsR.string.mpv_options }
        val subtitles = categories.first {
            it.nameStringResource == SettingsR.string.subtitle_style
        }

        assertEquals(
            SettingsEvent.NavigateToSettings(SettingsPage.MPV.path),
            player.nextEvent { mpv.onClick(mpv) },
        )
        assertEquals(
            SettingsEvent.NavigateToSubtitleStyle,
            player.nextEvent { subtitles.onClick(subtitles) },
        )
    }

    @Test
    fun `branded appearance has no legacy theme selector and poster size persists`() {
        for (variant in AppVariant.entries) {
            appPreferences.setValue(appPreferences.posterSize, "medium")
            val page = InterfaceSettingsViewModel(context, tree(variant))
            // The current branded interface intentionally has no legacy light/system selector.
            assertTrue(page.rows().none { it.nameStringResource == SettingsR.string.theme })
            val size = page.row<PreferenceSelect>(SettingsR.string.ce_pref_poster_size)
            assertEquals("medium", size.value)
            assertEquals(SettingsR.array.ce_poster_size_values, size.optionValues)
            page.onAction(SettingsAction.OnUpdate(size.copy(value = "small")))
            assertEquals("small", appPreferences.getValue(appPreferences.posterSize))
            val reopened = InterfaceSettingsViewModel(context, tree(variant))
            assertEquals("small", reopened.row<PreferenceSelect>(SettingsR.string.ce_pref_poster_size).value)
        }
    }
}
