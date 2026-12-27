package dev.jdtech.jellyfin.application.profiles.service

import dev.jdtech.jellyfin.application.profiles.port.HouseholdProfileStore
import dev.jdtech.jellyfin.application.profiles.port.ProfilePinAttemptStore
import dev.jdtech.jellyfin.application.metadata.port.LocalMetadataBindings
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdAvatar
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdBackup
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdMediaKey
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdProfile
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdPin
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdPresentation
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdLaunchScreen
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdProfiles
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdViewingState
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Non-sensitive verification outcomes for the local household UI. */
enum class HouseholdPinRejection { INCORRECT, TEMPORARILY_LIMITED }

class HouseholdPinVerificationException(val reason: HouseholdPinRejection) : IllegalArgumentException(
    when (reason) {
        HouseholdPinRejection.INCORRECT -> "Incorrect PIN"
        HouseholdPinRejection.TEMPORARILY_LIMITED -> "PIN attempts temporarily limited"
    }
)

class HouseholdProfileService(
    private val store: HouseholdProfileStore,
    private val pinDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val metadataBindings: LocalMetadataBindings? = null,
    private val pinAttempts: ProfilePinAttemptStore = InMemoryPinAttemptStore(),
    private val newId: () -> String = { Uuid.random().toString() },
) {
    private val mutex = Mutex()
    private var metadataSession = Any()
    @Volatile private var unlocked: Pair<String, HouseholdPin>? = null
    private val _unlockedProfileId = MutableStateFlow<String?>(null)
    val unlockedProfileId = _unlockedProfileId.asStateFlow()

    // Only the elapsed cooldown clock is process-local. The attempt budget
    // is durable on Android, with an injected in-memory adapter for host tests.
    private val blockedSince = mutableMapOf<String, Long>()

    private suspend fun clearAttempts(profileId: String) {
        pinAttempts.write(profileId, 0)
        blockedSince.remove(profileId)
    }

    private fun session(profile: HouseholdProfile?) {
        metadataSession = Any()
        unlocked = profile?.pin?.let { profile.id to it }
        _unlockedProfileId.value = unlocked?.first
    }

    fun isAccessible(profile: HouseholdProfile): Boolean =
        profile.pin == null || unlocked == (profile.id to profile.pin)

    suspend fun canAccess(profileId: String): Boolean = mutex.withLock {
        store.read().profiles.firstOrNull { it.id == profileId }?.let(::isAccessible) == true
    }

    private fun requireAccessible(state: HouseholdProfiles, profileId: String): HouseholdProfile {
        val profile = state.profiles.firstOrNull { it.id == profileId }
            ?: throw IllegalArgumentException("Unknown profile")
        require(isAccessible(profile)) { "Profile is locked" }
        return profile
    }

    private suspend fun mutate(transform: (HouseholdProfiles) -> HouseholdProfiles): HouseholdProfiles =
        mutex.withLock { store.update(transform) }

    private suspend fun verify(profile: HouseholdProfile, pin: String) {
        val credential = requireNotNull(profile.pin)
        val now = monotonicNanos()
        val stored = pinAttempts.read(profile.id)
        check(stored in 0..5) { "Invalid PIN attempt budget" }
        val count = if (stored == 5) {
            // After process restart or reboot, re-arm the bounded wait on
            // the first verification request. Never depend on wall clock.
            val since = blockedSince.getOrPut(profile.id) { now }
            if (now - since < 30_000_000_000L) {
                throw HouseholdPinVerificationException(HouseholdPinRejection.TEMPORARILY_LIMITED)
            }
            0
        } else stored
        val next = count + 1
        // Reserve durably before expensive verification; interruption or
        // process death cannot refund an attempt. Storage failure denies auth.
        pinAttempts.write(profile.id, next)
        if (next == 5) blockedSince[profile.id] = monotonicNanos()
        else blockedSince.remove(profile.id)
        if (!withContext(pinDispatcher) { ProfilePinHasher.verify(pin, credential.salt, credential.hash) }) {
            if (next == 5) blockedSince[profile.id] = monotonicNanos()
            throw HouseholdPinVerificationException(HouseholdPinRejection.INCORRECT)
        }
        clearAttempts(profile.id)
    }

    suspend fun unlockAndSelect(profileId: String, pin: String): HouseholdProfiles = mutex.withLock {
        val profile = store.read().profiles.single { it.id == profileId }
        verify(profile, pin)
        val next = store.update { state ->
            require(state.profiles.single { it.id == profileId }.pin == profile.pin)
            state.copy(activeId = profileId)
        }
        session(next.profiles.single { it.id == profileId })
        next
    }

    suspend fun lockActive(): HouseholdProfiles = mutex.withLock {
        session(null)
        store.read()
    }

    /** Existing PIN is required even if the current session is already unlocked. */
    suspend fun changePin(profileId: String, currentPin: String?, newPin: String?): HouseholdProfiles = mutex.withLock {
        val before = store.read()
        require(before.activeId == profileId)
        val profile = requireAccessible(before, profileId)
        if (profile.pin != null) verify(profile, currentPin.orEmpty())
        if (newPin != null) require(ProfilePinHasher.isValid(newPin)) { "PIN must be 4 to 6 digits" }
        val nextPin = newPin?.let {
            withContext(pinDispatcher) {
                val salt = ProfilePinHasher.newSalt()
                HouseholdPin(salt, ProfilePinHasher.hash(it, salt))
            }
        }
        // Clear any stale budget before publishing a first credential.
        if (profile.pin == null && nextPin != null) clearAttempts(profileId)
        val next = store.update { state ->
            require(state.activeId == profileId && state.profiles.single { it.id == profileId }.pin == profile.pin)
            state.copy(profiles = state.profiles.map { if (it.id == profileId) it.copy(pin = nextPin) else it })
        }
        session(next.profiles.single { it.id == profileId })
        next
    }

    /** Local metadata operations share the existing profile authority. The
     * callback must be a short local association operation, never network I/O.
     * A profile switch, lock or PIN change invalidates previously issued sessions.
     */
    internal suspend fun <T> withActiveLocalMetadataRecord(
        profileId: String,
        media: HouseholdMediaKey,
        expectedSession: Any? = null,
        action: suspend (Any) -> T,
    ): T = mutex.withLock {
        val current = store.read()
        require(current.activeId == profileId) { "Metadata profile is not active" }
        requireAccessible(current, profileId)
        require(media.provider == "local-document" &&
            current.viewing.any { it.profileId == profileId && it.media == media }) {
            "Unknown local media record"
        }
        check(expectedSession == null || expectedSession === metadataSession) { "Stale metadata profile session" }
        action(metadataSession)
    }

    /** Device maintenance is permitted only with the expected accessible
     * active profile, or an actually empty household. No PIN bypass. */
    internal suspend fun <T> withMetadataMaintenance(expectedProfileId: String?, action: suspend () -> T): T =
        mutex.withLock {
            val current = store.read()
            require(current.activeId == expectedProfileId) { "Metadata maintenance profile changed" }
            if (expectedProfileId == null) require(current.profiles.isEmpty())
            else requireAccessible(current, expectedProfileId)
            action()
        }

    suspend fun snapshot(): HouseholdProfiles = store.read()

    suspend fun exportBackup(): ByteArray = mutex.withLock { HouseholdBackup.encode(store.read()) }

    // Bindings are device-local and not portable. Purge before publishing
    // deletion or reuse of identity; if cleanup fails, do not claim deletion.
    // Separate stores cannot provide a cross-file transaction: a later
    // household write failure may leave the association cleared, never rebound.
    private suspend fun purgeMetadata(ids: Set<String>) {
        val representable = ids.filterTo(mutableSetOf()) {
            it.length in 1..128 && it.none { c -> c.isISOControl() }
        }
        if (representable.isNotEmpty()) metadataBindings?.removeProfiles(representable)
    }

    /** Never overwrite an existing household or trust permissions in an imported backup. */
    suspend fun restoreEmptyHousehold(bytes: ByteArray): HouseholdProfiles {
        val imported = HouseholdBackup.decode(bytes)
        return mutex.withLock {
            val before = store.read()
            require(before.profiles.isEmpty() && before.viewing.isEmpty()) { "Household is not empty" }
            session(null)
            purgeMetadata(imported.profiles.map { it.id }.toSet())
            store.update { current ->
                require(current.profiles.isEmpty() && current.viewing.isEmpty()) { "Household is not empty" }
                imported
            }
        }
    }

    suspend fun create(name: String, avatar: String = ""): HouseholdProfiles = mutex.withLock {
        val profile = HouseholdProfile(newId(), name.trim(), avatar)
        require(store.read().profiles.none { it.id == profile.id })
        purgeMetadata(setOf(profile.id))
        store.update { state ->
            require(state.profiles.none { it.id == profile.id })
            state.copy(profiles = state.profiles + profile, activeId = state.activeId ?: profile.id)
        }
    }

    suspend fun select(profileId: String): HouseholdProfiles = mutex.withLock {
        val next = store.update { state ->
            requireAccessible(state, profileId)
            state.copy(activeId = profileId)
        }
        session(next.profiles.single { it.id == profileId })
        next
    }

    suspend fun rename(profileId: String, name: String): HouseholdProfiles =
        mutate { state ->
            requireAccessible(state, profileId)
            state.copy(profiles = state.profiles.map { if (it.id == profileId) it.copy(name = name.trim()) else it })
        }

    suspend fun setAvatar(profileId: String, avatar: HouseholdAvatar): HouseholdProfiles =
        mutate { state ->
            requireAccessible(state, profileId)
            state.copy(profiles = state.profiles.map {
                if (it.id == profileId) it.copy(avatar = avatar.key) else it
            })
        }

    /** Change only the local hub theme; retain current playback presentation fields. */
    suspend fun setTheme(profileId: String, theme: HouseholdTheme): HouseholdProfiles =
        mutate { state ->
            requireAccessible(state, profileId)
            state.copy(profiles = state.profiles.map {
                if (it.id == profileId) it.copy(presentation = it.presentation.copy(theme = theme)) else it
            })
        }

    /** Explicit profile-local landing preference; never opens a server or starts playback. */
    suspend fun setLaunchScreen(profileId: String, screen: HouseholdLaunchScreen): HouseholdProfiles =
        mutate { state ->
            require(state.activeId == profileId) { "Launch screen profile is not active" }
            requireAccessible(state, profileId)
            state.copy(profiles = state.profiles.map {
                if (it.id == profileId) it.copy(presentation = it.presentation.copy(launchScreen = screen)) else it
            })
        }

    suspend fun setPresentation(profileId: String, presentation: HouseholdPresentation): HouseholdProfiles =
        mutate { state ->
            requireAccessible(state, profileId)
            state.copy(profiles = state.profiles.map {
                if (it.id == profileId) it.copy(presentation = presentation.copy(theme = it.presentation.theme, launchScreen = it.presentation.launchScreen)) else it
            })
        }

    /** Call only after explicit profile deletion confirmation in the eventual UI. */
    suspend fun delete(profileId: String): HouseholdProfiles = mutex.withLock {
        requireAccessible(store.read(), profileId)
        metadataSession = Any()
        purgeMetadata(setOf(profileId))
        // Do not report a deletion failure after publishing it. An accessible
        // profile may be deleted; clear its local budget before the commit.
        clearAttempts(profileId)
        val next = store.update { state ->
            requireAccessible(state, profileId)
            val remaining = state.profiles.filterNot { it.id == profileId }
            state.copy(
                profiles = remaining,
                activeId = if (state.activeId == profileId) remaining.firstOrNull()?.id else state.activeId,
                viewing = state.viewing.filterNot { it.profileId == profileId },
            )
        }
        metadataSession = Any()
        if (unlocked?.first == profileId) session(null)
        next
    }

    /** Capture profileId at playback start, never infer it from the currently selected profile. */
    suspend fun recordPlayback(
        profileId: String,
        media: HouseholdMediaKey,
        positionMs: Long,
        watched: Boolean,
        displayTitle: String? = null,
    ) = changeViewing(profileId, media) {
        it.copy(positionMs = positionMs, watched = watched, displayTitle = cleanDisplayTitle(displayTitle) ?: it.displayTitle)
    }

    suspend fun setFavorite(
        profileId: String,
        media: HouseholdMediaKey,
        favorite: Boolean,
        displayTitle: String? = null,
    ) = changeViewing(profileId, media) {
        it.copy(favorite = favorite, displayTitle = cleanDisplayTitle(displayTitle) ?: it.displayTitle)
    }

    suspend fun setReopenAllowed(profileId: String, media: HouseholdMediaKey, allowed: Boolean): HouseholdProfiles =
        mutate { state ->
            requireAccessible(state, profileId)
            require(media.provider == "local-document")
            require(state.viewing.any { it.profileId == profileId && it.media == media })
            state.copy(viewing = state.viewing.map {
                if (it.profileId == profileId && it.media == media) it.copy(reopenAllowed = allowed) else it
            })
        }

    private fun cleanDisplayTitle(value: String?): String? {
        val title = value?.filterNot { it.isISOControl() }?.trim()?.take(180)?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        // The title is a display name, never a source URL or filesystem path.
        return title.takeUnless { it.contains("://") || it.contains('/') || it.contains('\\') }
    }

    private suspend fun changeViewing(
        profileId: String,
        media: HouseholdMediaKey,
        transform: (HouseholdViewingState) -> HouseholdViewingState,
    ): HouseholdProfiles = mutate { state ->
        requireAccessible(state, profileId)
        val previous = state.viewing.firstOrNull { it.profileId == profileId && it.media == media }
            ?: HouseholdViewingState(profileId, media)
        val next = transform(previous)
        state.copy(viewing = state.viewing.filterNot { it.profileId == profileId && it.media == media } + next)
    }
}


/** Default for callers without an Android composition root (host tests). */
private class InMemoryPinAttemptStore : ProfilePinAttemptStore {
    private val counts = mutableMapOf<String, Int>()
    override suspend fun read(profileId: String): Int = counts[profileId] ?: 0
    override suspend fun write(profileId: String, count: Int) {
        require(count in 0..5)
        if (count == 0) counts.remove(profileId) else counts[profileId] = count
    }
}
