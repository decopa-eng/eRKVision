package dev.jdtech.jellyfin.settings.presentation.ratings

import android.content.SharedPreferences
import dev.jdtech.jellyfin.application.ratings.port.ExternalRatings
import dev.jdtech.jellyfin.application.ratings.port.RatingsKeyStatus
import dev.jdtech.jellyfin.application.ratings.port.RatingsCredentialStore
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** CE (#331): the external ratings settings page stores what it's given and tests only when on. */
@OptIn(ExperimentalCoroutinesApi::class)
class ExternalRatingsSettingsViewModelTest {
    private val stored = mutableMapOf<String, Any?>()
    private val checked = mutableListOf<String>()
    private var answer = RatingsKeyStatus.VALID
    private var key: String? = null
    private var unavailable = false
    private val credentials = object : RatingsCredentialStore {
        override fun read(): String? { check(!unavailable); return key }
        override fun replace(value: String?) { check(!unavailable); key = value }
    }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() =
        ExternalRatingsSettingsViewModel(
            AppPreferences(sharedPreferences()),
            object : ExternalRatings by ExternalRatings.None {
                override suspend fun checkKey(apiKey: String): RatingsKeyStatus {
                    checked += apiKey
                    return answer
                }
            },
            credentials,
        )

    @Test
    fun `off by default, without a key`() {
        val state = viewModel().state.value
        assertEquals(false, state.enabled)
        assertEquals("", state.apiKey)
    }

    @Test
    fun `the switch and the key are stored, the key without spaces`() {
        val viewModel = viewModel()
        viewModel.onAction(ExternalRatingsSettingsAction.SetEnabled(true))
        viewModel.onAction(ExternalRatingsSettingsAction.SetApiKey(" abc 123\n"))
        assertEquals(true, stored["pref_external_ratings"])
        assertEquals("abc123", key)
        assertTrue(!stored.containsKey("pref_mdblist_api_key"))
        viewModel.onAction(ExternalRatingsSettingsAction.SetApiKey(""))
        assertNull(key)
    }

    @Test
    fun `Test asks nothing while switched off`() {
        key = "abc"
        val viewModel = viewModel()
        viewModel.onAction(ExternalRatingsSettingsAction.Test)
        assertTrue(checked.isEmpty())
        assertNull(viewModel.state.value.test)
    }

    @Test
    fun `Test shows the answer, and a new key clears it`() {
        stored["pref_external_ratings"] = true
        key = "abc"
        answer = RatingsKeyStatus.INVALID
        val viewModel = viewModel()
        viewModel.onAction(ExternalRatingsSettingsAction.Test)
        assertEquals(listOf("abc"), checked)
        assertEquals(ExternalRatingsTest.Done(RatingsKeyStatus.INVALID), viewModel.state.value.test)
        viewModel.onAction(ExternalRatingsSettingsAction.SetApiKey("abcd"))
        assertNull(viewModel.state.value.test)
    }

    @Test
    fun `unavailable credential storage disables test and preserves existing key`() {
        stored["pref_external_ratings"] = true
        key = "previous"
        unavailable = true
        val viewModel = viewModel()
        assertTrue(viewModel.state.value.storageError)
        viewModel.onAction(ExternalRatingsSettingsAction.SetApiKey("replacement"))
        assertTrue(viewModel.state.value.storageError)
        viewModel.onAction(ExternalRatingsSettingsAction.Test)
        assertTrue(checked.isEmpty())
        assertEquals("previous", key)
    }

    private fun sharedPreferences(): SharedPreferences {
        lateinit var editor: SharedPreferences.Editor
        editor =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "putBoolean",
                    "putString" -> {
                        stored[args!![0] as String] = args[1]
                        editor
                    }
                    "apply" -> Unit
                    else -> error("not used: ${method.name}")
                }
            } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBoolean",
                "getString" -> if (args!![0] in stored) stored[args[0]] else args[1]
                "edit" -> editor
                else -> error("not used: ${method.name}")
            }
        } as SharedPreferences
    }
}
