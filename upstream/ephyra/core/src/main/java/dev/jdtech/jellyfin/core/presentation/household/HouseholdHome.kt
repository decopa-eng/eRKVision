package dev.jdtech.jellyfin.core.presentation.household

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.application.device.port.RuntimePermissions
import dev.jdtech.jellyfin.application.profiles.service.HouseholdProfileService
import dev.jdtech.jellyfin.application.profiles.service.HouseholdPinVerificationException
import dev.jdtech.jellyfin.application.profiles.service.HouseholdPinRejection
import dev.jdtech.jellyfin.application.profiles.port.HouseholdPeerDiscovery
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdProfiles
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdLaunchScreen
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdLibraryFilter
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdViewingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

internal fun launchFilterFor(screen: HouseholdLaunchScreen, accessible: Boolean): HouseholdLibraryFilter? =
    if (!accessible) null else when (screen) {
        HouseholdLaunchScreen.HUB -> null
        HouseholdLaunchScreen.FAVORITES -> HouseholdLibraryFilter.FAVORITES
        HouseholdLaunchScreen.CONTINUE_WATCHING -> HouseholdLibraryFilter.IN_PROGRESS
    }

@Composable
internal fun HouseholdHome(
    service: HouseholdProfileService,
    onOpenServer: () -> Unit,
    pairingControls: dev.jdtech.jellyfin.application.profiles.port.HouseholdPairingControls? = null,
    qrScanner: (@Composable (Boolean, (String)->Unit)->Unit)? = null,
    peerDiscovery: HouseholdPeerDiscovery? = null,
    discoveryMutex: Mutex? = null,
    onManualPairingOpen: (Boolean) -> Unit = {},
    syncRefreshGeneration: Long = 0L,
    pickerError: Boolean,
    onOpenLocalFile: (String) -> Unit,
    onOpenLocalWithSubtitle: (String, Boolean) -> Unit,
    onOpenLocalWithZip: ((String) -> Unit)? = null,
    onOpenLocalWithAudio: ((String, LocalAudioChoice) -> Unit)? = null,
    documentAccess: LocalDocumentAccess,
    voiceSearchPermissions: RuntimePermissions? = null,
    onReopenLocalFile: (HouseholdViewingState) -> Unit,
    metadataUi: TmdbUiAccess? = null,
) {
    var refreshedGeneration by remember(service) { mutableStateOf(syncRefreshGeneration) }
    var state by remember(service) { mutableStateOf<HouseholdProfiles?>(null) }
    var busy by remember(service) { mutableStateOf(true) }
    var failed by remember(service) { mutableStateOf(false) }
    var pinRejection by remember(service) { mutableStateOf<HouseholdPinRejection?>(null) }
    var grantCleanupFailed by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var renameId by remember { mutableStateOf<String?>(null) }
    var deleteId by remember { mutableStateOf<String?>(null) }
    var pinRequest by remember { mutableStateOf<HouseholdPinRequest?>(null) }
    val unlockedId by service.unlockedProfileId.collectAsState()
    val scope = rememberCoroutineScope()
    val saveFocus = remember { FocusRequester() }
    val nameFocus = remember { FocusRequester() }
    val activeProfileFocus = remember(service) { FocusRequester() }
    var restoreTvProfileFocus by remember(service) { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val isTv = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION

    fun execute(action: suspend () -> HouseholdProfiles) {
        if (busy) return
        busy = true
        failed = false
        pinRejection = null
        scope.launch {
            try {
                state = action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: HouseholdPinVerificationException) {
                pinRejection = e.reason
                failed = true
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }

    fun saveName() {
        if (busy || name.isBlank()) return
        val requested = name
        val editing = renameId
        execute {
            val result = if (editing == null) service.create(requested) else service.rename(editing, requested)
            name = ""
            renameId = null
            // Native TV editor loses its enabled save target after a successful
            // submission. Explicitly return remote focus to the active profile.
            if (isTv) restoreTvProfileFocus = true
            result
        }
    }

    LaunchedEffect(service) {
        try {
            state = service.snapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            busy = false
        }
    }

    LaunchedEffect(syncRefreshGeneration, busy) {
        if (!busy && refreshedGeneration != syncRefreshGeneration) {
            refreshedGeneration = syncRefreshGeneration
            execute { service.snapshot() }
        }
    }
    val activeMediaProfile = state?.let { snapshot -> snapshot.profiles.firstOrNull { it.id == snapshot.activeId } }
    val mediaActionsVisible = activeMediaProfile != null &&
        (activeMediaProfile.pin == null || (unlockedId == activeMediaProfile.id && service.isAccessible(activeMediaProfile)))
    // Locked profiles do not reveal their private presentation preference.
    val theme = activeMediaProfile?.presentation?.theme?.takeIf { mediaActionsVisible } ?: HouseholdTheme.CHAMPAGNE
    // Capture the chosen landing when entering this accessible profile, not while
    // editing the preference. Returning to the hub must not reopen the landing.
    val launchScreen = remember(activeMediaProfile?.id, mediaActionsVisible) {
        activeMediaProfile?.presentation?.launchScreen?.takeIf { mediaActionsVisible } ?: HouseholdLaunchScreen.HUB
    }
    var landingDismissed by remember(activeMediaProfile?.id, mediaActionsVisible) { mutableStateOf(false) }
    val landingFilter = launchFilterFor(launchScreen, mediaActionsVisible)
    val showLanding = !landingDismissed && landingFilter != null
    var activeProfileFocused by remember(activeMediaProfile?.id) { mutableStateOf(false) }
    // A previous hub scroll offset must not hide the initial landing or vice versa.
    val pageScroll = androidx.compose.runtime.key(showLanding) { rememberScrollState() }
    fun returnToHub() {
        landingDismissed = true
        if (isTv) restoreTvProfileFocus = true
    }
    BackHandler(enabled = showLanding) { returnToHub() }
    LaunchedEffect(restoreTvProfileFocus, busy, showLanding, activeMediaProfile?.id) {
        if (!restoreTvProfileFocus || busy) return@LaunchedEffect
        if (!showLanding && activeMediaProfile != null) {
            // The native editor may have panned the scroll container past the
            // profile list. Reset that viewport before requesting Compose focus.
            // This never selects a profile or changes the persisted launch choice.
            // Wait for the native AndroidView update and disabled-descendant
            // handoff to take effect. A single request raced with EditText
            // regaining focus in the observed third TV run.
            pageScroll.scrollTo(0)
            repeat(6) {
                withFrameNanos { }
                if (!activeProfileFocused) activeProfileFocus.requestFocus()
                withFrameNanos { }
                if (activeProfileFocused) {
                    restoreTvProfileFocus = false
                    return@LaunchedEffect
                }
            }
        }
        restoreTvProfileFocus = false
    }
    fun forgetRecord(record: HouseholdViewingState) {
        execute {
            val next = service.setReopenAllowed(record.profileId, record.media, false)
            if (runCatching { documentAccess.releaseIfUnused(record.media, next) }.isFailure) {
                grantCleanupFailed = true
            }
            next
        }
    }
    ErkHouseholdTheme(theme) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(pageScroll).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ErkHouseholdBrandHeader()
                Text(stringResource(R.string.erk_household_title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.erk_household_notice))
                if (busy) CircularProgressIndicator()
                if (grantCleanupFailed) Text(stringResource(R.string.erk_records_grant_cleanup_error), color = MaterialTheme.colorScheme.error)
                if (pickerError && !mediaActionsVisible) HouseholdPickerError()
                if (failed) {
                    Text(stringResource(R.string.erk_household_error), color = MaterialTheme.colorScheme.error)
                    pinRejection?.let { reason ->
                        val message = when (reason) {
                            HouseholdPinRejection.INCORRECT -> R.string.erk_pin_incorrect
                            HouseholdPinRejection.TEMPORARILY_LIMITED -> R.string.erk_pin_temporarily_limited
                        }
                        Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                    }
                    Button(enabled = !busy, onClick = { execute { service.snapshot() } }) {
                        Text(stringResource(R.string.erk_household_retry))
                    }
                }
                if (showLanding) {
                    val profile = requireNotNull(activeMediaProfile)
                    val snapshot = requireNotNull(state)
                    Button(onClick = ::returnToHub, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.erk_launch_return))
                    }
                    Text(stringResource(launchScreenLabel(launchScreen)), style = MaterialTheme.typography.titleLarge)
                    if (pickerError) HouseholdPickerError(reveal = true)
                    HouseholdViewingList(
                        profileId = profile.id,
                        viewing = snapshot.viewing.filter { it.profileId == profile.id },
                        busy = busy,
                        voiceSearchPermissions = voiceSearchPermissions,
                        canReopen = { record ->
                            record.reopenAllowed && runCatching { documentAccess.find(record.media) != null }.getOrDefault(false)
                        },
                        onReopen = onReopenLocalFile,
                        onForget = ::forgetRecord,
                        initialFilter = requireNotNull(landingFilter),
                    )
                } else {
                    state?.let { snapshot ->
                        HouseholdBackupControls(service, snapshot, busy, ::execute)
                        if (snapshot.profiles.isEmpty() && metadataUi != null) {
                            androidx.compose.runtime.key("empty-metadata-recovery") {
                                TmdbRecoveryPanel(metadataUi, null, enabled = !busy)
                            }
                        }
                        if(pairingControls!=null) HouseholdPairingPanel(pairingControls,snapshot,busy,qrScanner,peerDiscovery,discoveryMutex,onManualPairingOpen){execute{service.snapshot()}}
                        for (profile in snapshot.profiles) {
                            val active = snapshot.activeId == profile.id
                            Button(
                                enabled = !busy,
                                onClick = {
                                    if (service.isAccessible(profile)) execute {
                                        val result = service.select(profile.id)
                                        // Profile selection temporarily disables the profile buttons.
                                        // Restore focus when the selected profile stays in the hub;
                                        // the existing handoff skips a separate launch landing.
                                        if (isTv) restoreTvProfileFocus = true
                                        result
                                    }
                                    else pinRequest = HouseholdPinRequest(profile, HouseholdPinAction.UNLOCK)
                                },
                                modifier = Modifier.fillMaxWidth().then(
                                    if (isTv && active) Modifier.focusRequester(activeProfileFocus)
                                        .onFocusChanged { activeProfileFocused = it.isFocused } else Modifier,
                                ),
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    HouseholdAvatarBadge(profile)
                                    Text(if (active) stringResource(R.string.erk_household_selected, profile.name) else profile.name)
                                    if (profile.pin != null) Text(stringResource(R.string.erk_pin_protected))
                                }
                            }
                        }
                        if (isTv) {
                            TvHouseholdNameEditor(
                                name = name,
                                busy = busy,
                                editing = renameId != null,
                                handoffFocus = restoreTvProfileFocus,
                                onNameChange = { name = it },
                                onSave = ::saveName,
                                onCancel = { renameId = null; name = "" },
                            )
                        } else {
                            OutlinedTextField(
                                value = name,
                                onValueChange = { if (it.length <= 80) name = it },
                                label = { Text(stringResource(R.string.erk_household_name)) },
                                singleLine = true,
                                enabled = !busy,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = {
                                    keyboard?.hide()
                                    if (!busy && name.isNotBlank()) saveFocus.requestFocus()
                                }),
                                modifier = Modifier.fillMaxWidth()
                                    .focusRequester(nameFocus)
                                    .focusProperties {
                                        if (!busy && name.isNotBlank()) {
                                            down = saveFocus
                                            next = saveFocus
                                        }
                                    }
                                    .onPreviewKeyEvent { event ->
                                        // Single-line name editing can consume DPAD_DOWN before ordinary
                                        // Compose focus search. Route it to the enabled explicit save action.
                                        if (event.key == Key.DirectionDown && !busy && name.isNotBlank()) {
                                            if (event.type == KeyEventType.KeyDown) saveFocus.requestFocus()
                                            true
                                        } else false
                                    },
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !busy && name.isNotBlank(),
                                    modifier = Modifier.focusRequester(saveFocus).focusProperties { up = nameFocus },
                                    onClick = ::saveName,
                                ) {
                                    Text(stringResource(if (renameId == null) R.string.erk_household_add else R.string.erk_household_save))
                                }
                                TextButton(
                                    enabled = !busy && renameId != null,
                                    onClick = { renameId = null; name = "" },
                                ) { Text(stringResource(R.string.erk_household_cancel)) }
                            }
                        }
                        val active = snapshot.profiles.firstOrNull { it.id == snapshot.activeId }
                        if (active != null && active.pin != null &&
                            (unlockedId != active.id || !service.isAccessible(active))) {
                            Text(stringResource(R.string.erk_pin_locked))
                            Button(enabled = !busy, onClick = {
                                pinRequest = HouseholdPinRequest(active, HouseholdPinAction.UNLOCK)
                            }) { Text(stringResource(R.string.erk_pin_unlock)) }
                        } else if (active != null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(enabled = !busy, onClick = {
                                    pinRequest = HouseholdPinRequest(active, HouseholdPinAction.CHANGE)
                                }) { Text(stringResource(R.string.erk_pin_change)) }
                                if (active.pin != null) {
                                    TextButton(enabled = !busy, onClick = {
                                        pinRequest = HouseholdPinRequest(active, HouseholdPinAction.REMOVE)
                                    }) { Text(stringResource(R.string.erk_pin_remove)) }
                                    TextButton(enabled = !busy, onClick = { execute { service.lockActive() } }) {
                                        Text(stringResource(R.string.erk_pin_lock))
                                    }
                                }
                            }
                            Button(
                                enabled = !busy,
                                onClick = { onOpenLocalFile(active.id) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.erk_local_open)) }
                            Button(enabled = !busy, onClick = { onOpenLocalWithSubtitle(active.id, false) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.erk_sidecar_open))
                            }
                            TextButton(enabled = !busy, onClick = { onOpenLocalWithSubtitle(active.id, true) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.erk_sidecar_legacy_tr))
                            }
                            if (onOpenLocalWithZip != null) {
                                Button(enabled = !busy, onClick = { onOpenLocalWithZip(active.id) }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.erk_zip_open))
                                }
                            }
                            if (onOpenLocalWithAudio != null) {
                                Text(stringResource(R.string.erk_audio_preview_limit), Modifier.padding(vertical = 4.dp))
                                TextButton(enabled = !busy, onClick = { onOpenLocalWithAudio(active.id, LocalAudioChoice.NIGHT) }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.erk_audio_preview_night))
                                }
                                TextButton(enabled = !busy, onClick = { onOpenLocalWithAudio(active.id, LocalAudioChoice.CENTRE) }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.erk_audio_preview_centre))
                                }
                            }
                            if (pickerError) HouseholdPickerError(reveal = true)
                            HouseholdAvatarControls(active, busy) { avatar ->
                                execute { service.setAvatar(active.id, avatar) }
                            }
                            androidx.compose.runtime.key(active.id) {
                                HouseholdThemeControls(active.presentation.theme, busy) { chosen ->
                                    execute { service.setTheme(active.id, chosen) }
                                }
                                HouseholdLaunchScreenControls(active.presentation.launchScreen, busy) { chosen ->
                                    execute {
                                        val result = service.setLaunchScreen(active.id, chosen)
                                        // Closing the dialog disables the old settings button
                                        // while saving. Return to the active profile after the
                                        // successful save instead of leaving focus in the
                                        // lower media controls.
                                        if (isTv) restoreTvProfileFocus = true
                                        result
                                    }
                                }
                            }
                            val viewing = snapshot.viewing.filter { it.profileId == active.id }
                            var metadataRecord by remember(active.id, unlockedId, syncRefreshGeneration) { mutableStateOf<HouseholdViewingState?>(null) }
                            val metadataEnabled = metadataUi?.session?.state?.collectAsState()?.value == dev.jdtech.jellyfin.application.metadata.service.TmdbSessionController.State.ENABLED
                            Text(stringResource(R.string.erk_household_counts, viewing.count { it.favorite }, viewing.count { it.positionMs > 0 || it.watched }))
                            HouseholdViewingList(
                                profileId = active.id,
                                viewing = viewing,
                                busy = busy,
                                voiceSearchPermissions = voiceSearchPermissions,
                                canReopen = { record ->
                                    record.reopenAllowed && runCatching { documentAccess.find(record.media) != null }.getOrDefault(false)
                                },
                                onReopen = onReopenLocalFile,
                                onMetadata = if (metadataEnabled) ({ record -> metadataRecord = record }) else null,
                                onForget = ::forgetRecord,
                            )
                            if (metadataUi != null) {
                                androidx.compose.runtime.key(active.id) {
                                    TmdbSettingsPanel(metadataUi, enabled = !busy, profileId = active.id)
                                }
                                if (metadataEnabled) {
                                    metadataRecord?.takeIf { record -> viewing.any { it.media == record.media } }?.let { record ->
                                        androidx.compose.runtime.key(record.profileId, record.media) {
                                            TmdbSelectionDialog(metadataUi, dev.jdtech.jellyfin.application.metadata.port.LocalMetadataScope(record.profileId, record.media)) {
                                                metadataRecord = null
                                            }
                                        }
                                    }
                                } else {
                                    LaunchedEffect(metadataEnabled) { metadataRecord = null }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = { renameId = active.id; name = active.name },
                                ) { Text(stringResource(R.string.erk_household_rename)) }
                                TextButton(
                                    enabled = !busy,
                                    onClick = { deleteId = active.id },
                                ) { Text(stringResource(R.string.erk_household_delete)) }
                            }
                        }
                    }
                    Button(enabled = !busy, onClick = onOpenServer, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.erk_household_open_server))
                    }
                }
            }
        }

        pinRequest?.let { request ->
            HouseholdPinDialog(request, onDismiss = { pinRequest = null }) { current, replacement ->
                pinRequest = null
                execute {
                    when (request.action) {
                        HouseholdPinAction.UNLOCK -> service.unlockAndSelect(request.profile.id, requireNotNull(current))
                        HouseholdPinAction.CHANGE, HouseholdPinAction.REMOVE ->
                            service.changePin(request.profile.id, current, replacement)
                    }
                }
            }
        }
        val target = state?.profiles?.firstOrNull { it.id == deleteId }?.takeIf(service::isAccessible)
        if (target != null) {
            AlertDialog(
                onDismissRequest = { deleteId = null },
                title = { Text(stringResource(R.string.erk_household_delete)) },
                text = { Text(stringResource(R.string.erk_household_delete_confirm, target.name)) },
                confirmButton = {
                    TextButton(onClick = {
                        deleteId = null
                        execute {
                            val removed = state?.viewing.orEmpty().filter { it.profileId == target.id && it.reopenAllowed }
                            val result = service.delete(target.id)
                            for (record in removed) {
                                if (runCatching { documentAccess.releaseIfUnused(record.media, result) }.isFailure) {
                                    grantCleanupFailed = true
                                }
                            }
                            if (renameId == target.id) { renameId = null; name = "" }
                            result
                        }
                    }) { Text(stringResource(R.string.erk_household_delete)) }
                },
                dismissButton = {
                    TextButton(onClick = { deleteId = null }) { Text(stringResource(R.string.erk_household_cancel)) }
                },
            )
        }
    }
}
