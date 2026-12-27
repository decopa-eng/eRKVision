package dev.jdtech.jellyfin.application.profiles.service

import dev.jdtech.jellyfin.application.profiles.port.HouseholdProfileStore
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdAvatar
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdAspect
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdPresentation
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdSubtitleSize
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdMediaKey
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdProfiles
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HouseholdProfileServiceTest {
    private class Store : HouseholdProfileStore {
        var state = HouseholdProfiles()
        override suspend fun read() = state
        override suspend fun update(transform: (HouseholdProfiles) -> HouseholdProfiles): HouseholdProfiles {
            state = transform(state)
            return state
        }
    }

    @Test
    fun `four independent profiles preserve captured playback identity and source editions`() = runBlocking {
        var id = 0
        val service = HouseholdProfileService(Store()) { (++id).toString() }
        repeat(4) { service.create("Profile " + it) }
        val a = HouseholdMediaKey("jellyfin:home", "item", "cut1")
        val b = a.copy(edition = "cut2")
        val c = a.copy(provider = "another:library")
        service.setFavorite("1", a, true)
        service.select("2")
        service.recordPlayback("1", a, 120, false)
        service.recordPlayback("2", a, 240, true)
        service.recordPlayback("1", b, 99, false)
        service.recordPlayback("1", c, 42, false)
        val state = service.snapshot()
        assertEquals(4, state.profiles.size)
        assertEquals("2", state.activeId)
        assertEquals(4, state.viewing.size)
        assertEquals(120L, state.viewing.single { it.profileId == "1" && it.media == a }.positionMs)
        assertTrue(state.viewing.single { it.profileId == "1" && it.media == a }.favorite)
        assertTrue(state.viewing.single { it.profileId == "2" }.watched)
    }

    @Test
    fun `deletion only removes target profile and its own history`() = runBlocking {
        var id = 0
        val service = HouseholdProfileService(Store()) { (++id).toString() }
        service.create("One")
        service.create("Two")
        val media = HouseholdMediaKey("local", "item")
        service.recordPlayback("1", media, 20, false)
        service.recordPlayback("2", media, 30, false)
        service.delete("1")
        assertEquals("2", service.snapshot().activeId)
        assertEquals("2", service.snapshot().viewing.single().profileId)
        assertFailsWith<IllegalArgumentException> { service.recordPlayback("1", media, 5, false) }
        service.delete("2")
        assertEquals(HouseholdProfiles(), service.snapshot())
    }

    @Test
    fun `local favorites and checkpoints remain independent across profiles`() = runBlocking {
        var id = 0
        val service = HouseholdProfileService(Store()) { (++id).toString() }
        service.create("One")
        service.create("Two")
        val media = HouseholdMediaKey("local-document", "hash")
        service.recordPlayback("1", media, 1234, false)
        service.setFavorite("1", media, true)
        service.select("2")
        service.recordPlayback("2", media, 5678, false)
        service.recordPlayback("1", media, 2222, false)
        val records = service.snapshot().viewing.associateBy { it.profileId }
        assertTrue(records.getValue("1").favorite)
        assertEquals(2222L, records.getValue("1").positionMs)
        assertEquals(false, records.getValue("2").favorite)
        assertEquals(5678L, records.getValue("2").positionMs)
        service.setFavorite("1", media, false)
        assertEquals(2222L, service.snapshot().viewing.single { it.profileId == "1" }.positionMs)
        assertEquals(false, service.snapshot().viewing.single { it.profileId == "1" }.favorite)
    }

    @Test
    fun `document display names remain profile scoped and survive checkpoints without a title`() = runBlocking {
        var id = 0
        val service = HouseholdProfileService(Store()) { (++id).toString() }
        service.create("One")
        service.create("Two")
        val media = HouseholdMediaKey("local-document", "hash")
        service.recordPlayback("1", media, 1000, false, "  Movie.mp4  ")
        service.setFavorite("1", media, true)
        service.recordPlayback("1", media, 2000, false, "content://private/path")
        service.recordPlayback("2", media, 3000, false, "Other.mp4")
        val records = service.snapshot().viewing.associateBy { it.profileId }
        assertEquals("Movie.mp4", records.getValue("1").displayTitle)
        assertEquals("Other.mp4", records.getValue("2").displayTitle)
        assertTrue(records.getValue("1").favorite)
        assertEquals(2000L, records.getValue("1").positionMs)
    }

    @Test
    fun `document display title is bounded and excludes raw paths`() = runBlocking {
        val service = HouseholdProfileService(Store()) { "one" }
        service.create("One")
        val media = HouseholdMediaKey("local-document", "hash")
        service.recordPlayback("one", media, 100, false, "/private/movie.mp4")
        assertEquals(null, service.snapshot().viewing.single().displayTitle)
        service.setFavorite("one", media, true, "a".repeat(250) + "\n")
        assertEquals(180, service.snapshot().viewing.single().displayTitle?.length)
    }

    @Test
    fun `reopen opt in is profile scoped and preserves checkpoint and favorite`() = runBlocking {
        var id = 0
        val service = HouseholdProfileService(Store()) { (++id).toString() }
        service.create("One")
        service.create("Two")
        val media = HouseholdMediaKey("local-document", "hash")
        service.recordPlayback("1", media, 1234, false)
        service.recordPlayback("2", media, 2222, false)
        service.setFavorite("1", media, true)
        service.setReopenAllowed("1", media, true)
        service.recordPlayback("1", media, 1500, false)
        val records = service.snapshot().viewing.associateBy { it.profileId }
        assertTrue(records.getValue("1").reopenAllowed)
        assertEquals(false, records.getValue("2").reopenAllowed)
        service.setReopenAllowed("1", media, false)
        val record = service.snapshot().viewing.single { it.profileId == "1" }
        assertEquals(false, record.reopenAllowed)
        assertEquals(1500L, record.positionMs)
        assertTrue(record.favorite)
    }

    @Test
    fun `reopen opt in cannot create a record or grant remote source access`() = runBlocking {
        val service = HouseholdProfileService(Store()) { "one" }
        service.create("One")
        assertFailsWith<IllegalArgumentException> {
            service.setReopenAllowed("one", HouseholdMediaKey("local-document", "missing"), true)
        }
        val remote = HouseholdMediaKey("jellyfin", "item")
        service.recordPlayback("one", remote, 123, false)
        assertFailsWith<IllegalArgumentException> { service.setReopenAllowed("one", remote, true) }
        assertEquals(false, service.snapshot().viewing.single().reopenAllowed)
    }

    @Test
    fun `backup restore only writes empty household and preserves original history`() = runBlocking {
        val source = HouseholdProfileService(Store()) { "one" }
        source.create("One")
        val media = HouseholdMediaKey("local-document", "b".repeat(64))
        source.recordPlayback("one", media, 42, false)
        source.setReopenAllowed("one", media, true)
        val target = HouseholdProfileService(Store()) { "two" }
        val restored = target.restoreEmptyHousehold(source.exportBackup())
        assertEquals(42L, restored.viewing.single().positionMs)
        assertEquals(false, restored.viewing.single().reopenAllowed)
        assertFailsWith<IllegalArgumentException> { target.restoreEmptyHousehold(source.exportBackup()) }
        assertEquals(restored, target.snapshot())
    }

    @Test
    fun `deep invalid backup is rejected before household store access`() = runBlocking {
        val invalid = ("{\"profiles\":" + "[".repeat(100_000) + "0" + "]".repeat(100_000) + "}").encodeToByteArray()
        val store = object : HouseholdProfileStore {
            override suspend fun read(): HouseholdProfiles = error("Invalid import must not read the store")
            override suspend fun update(transform: (HouseholdProfiles) -> HouseholdProfiles): HouseholdProfiles =
                error("Invalid import must not update the store")
        }
        val failure = assertFailsWith<IllegalArgumentException> {
            HouseholdProfileService(store).restoreEmptyHousehold(invalid)
        }
        assertEquals("Household backup JSON nesting exceeds inspection limit", failure.message)

        val target = HouseholdProfileService(Store()) { "existing" }
        val before = target.create("Existing")
        assertFailsWith<IllegalArgumentException> { target.restoreEmptyHousehold(invalid) }
        assertEquals(before, target.snapshot())
    }

    @Test
    fun `ambiguous backup is rejected before any household store access`() = runBlocking {
        val invalid = """{"schemaVersion":2,"schema\u0056ersion":1}""".encodeToByteArray()
        val store = object : HouseholdProfileStore {
            override suspend fun read(): HouseholdProfiles = error("Invalid import must not read the store")
            override suspend fun update(transform: (HouseholdProfiles) -> HouseholdProfiles): HouseholdProfiles =
                error("Invalid import must not update the store")
        }
        val failure = assertFailsWith<IllegalArgumentException> {
            HouseholdProfileService(store).restoreEmptyHousehold(invalid)
        }
        assertEquals("Duplicate household backup JSON member", failure.message)
        val target = HouseholdProfileService(Store()) { "existing" }
        val before = target.create("Existing")
        assertFailsWith<IllegalArgumentException> { target.restoreEmptyHousehold(invalid) }
        assertEquals(before, target.snapshot())
    }

    @Test
    fun `avatar selection preserves other profiles and viewing state and survives backup`() = runBlocking {
        var id = 0
        val service = HouseholdProfileService(Store()) { (++id).toString() }
        service.create("One")
        service.create("Two")
        val media = HouseholdMediaKey("local-document", "a".repeat(64))
        service.recordPlayback("1", media, 42, false)
        val before = service.snapshot()
        val updated = service.setAvatar("1", HouseholdAvatar.GOLD)
        assertEquals("gold", updated.profiles.first().avatar)
        assertEquals(before.profiles.last(), updated.profiles.last())
        assertEquals(before.viewing, updated.viewing)
        assertEquals(before.activeId, updated.activeId)
        val restored = HouseholdProfileService(Store()).restoreEmptyHousehold(service.exportBackup())
        assertEquals(updated, restored)
        assertFailsWith<IllegalArgumentException> { service.setAvatar("missing", HouseholdAvatar.RUBY) }
        assertEquals(updated, service.snapshot())
        assertEquals(HouseholdAvatar.DEFAULT, HouseholdAvatar.fromKey("legacy-unknown"))
    }

    @Test
    fun `theme changes preserve current playback defaults and other profiles and survive restart and backup`() = runBlocking {
        val store = Store()
        var id = 0
        val service = HouseholdProfileService(store) { (++id).toString() }
        service.create("One")
        service.create("Two")
        service.setPresentation("1", HouseholdPresentation(HouseholdAspect.ZOOM, HouseholdSubtitleSize.LARGE))
        service.recordPlayback("1", HouseholdMediaKey("local-document", "a".repeat(64)), 42, false)
        val before = service.snapshot()
        val chosen = service.setTheme("1", dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme.PLATINUM)
        assertEquals(before.profiles.first().presentation.copy(theme = dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme.PLATINUM), chosen.profiles.first().presentation)
        assertEquals(before.copy(profiles = listOf(chosen.profiles.first(), before.profiles.last())), chosen)
        // A playback settings save may carry an older theme snapshot.
        val playback = service.setPresentation("1", before.profiles.first().presentation.copy(aspect = HouseholdAspect.FIT))
        assertEquals(chosen.profiles.first().presentation.copy(aspect = HouseholdAspect.FIT), playback.profiles.first().presentation)
        assertEquals(chosen.copy(profiles = listOf(playback.profiles.first(), chosen.profiles.last())), playback)
        assertEquals(playback, HouseholdProfileService(store).snapshot())
        assertEquals(playback, HouseholdProfileService(Store()).restoreEmptyHousehold(service.exportBackup()))
        service.changePin("1", null, "123456")
        service.select("2")
        val locked = service.snapshot()
        assertFailsWith<IllegalArgumentException> {
            service.setTheme("1", dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme.CHAMPAGNE)
        }
        assertEquals(locked, service.snapshot())
    }

    @Test
    fun `launch screen is active profile scoped and survives stale playback theme save and restart`() = runBlocking {
        val store = Store()
        var id = 0
        val service = HouseholdProfileService(store) { (++id).toString() }
        service.create("One")
        service.create("Two")
        service.setTheme("1", dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme.PLATINUM)
        service.recordPlayback("1", HouseholdMediaKey("local-document", "a".repeat(64)), 42, false)
        val before = service.snapshot()
        val favorites = dev.jdtech.jellyfin.domain.profiles.model.HouseholdLaunchScreen.FAVORITES
        val hub = dev.jdtech.jellyfin.domain.profiles.model.HouseholdLaunchScreen.HUB
        val chosen = service.setLaunchScreen("1", favorites)
        assertEquals(before.copy(profiles = listOf(before.profiles.first().copy(
            presentation = before.profiles.first().presentation.copy(launchScreen = favorites)
        ), before.profiles.last())), chosen)
        val saved = service.setPresentation("1", before.profiles.first().presentation.copy(aspect = HouseholdAspect.ZOOM))
        assertEquals(chosen.profiles.first().presentation.copy(aspect = HouseholdAspect.ZOOM), saved.profiles.first().presentation)
        val themed = service.setTheme("1", dev.jdtech.jellyfin.domain.profiles.model.HouseholdTheme.CHAMPAGNE)
        assertEquals(favorites, themed.profiles.first().presentation.launchScreen)
        assertEquals(saved.viewing, themed.viewing)
        assertEquals(themed, HouseholdProfileService(store).snapshot())
        assertEquals(themed, HouseholdProfileService(Store()).restoreEmptyHousehold(service.exportBackup()))
        assertFailsWith<IllegalArgumentException> { service.setLaunchScreen("2", favorites) }
        assertFailsWith<IllegalArgumentException> { service.setLaunchScreen("missing", favorites) }
        assertEquals(themed, service.snapshot())
        service.changePin("1", null, "123456")
        service.lockActive()
        val locked = service.snapshot()
        assertFailsWith<IllegalArgumentException> { service.setLaunchScreen("1", hub) }
        assertEquals(locked, service.snapshot())
        service.unlockAndSelect("1", "123456")
        assertEquals(hub, service.setLaunchScreen("1", hub).profiles.first().presentation.launchScreen)
    }

    @Test
    fun `presentation defaults are profile scoped and portable without changing viewing records`() = runBlocking {
        var id = 0
        val service = HouseholdProfileService(Store()) { (++id).toString() }
        service.create("One")
        service.create("Two")
        service.select("2")
        service.recordPlayback("1", HouseholdMediaKey("local-document", "a".repeat(64)), 42, false)
        val before = service.snapshot()
        val preference = HouseholdPresentation(HouseholdAspect.ZOOM, HouseholdSubtitleSize.LARGE)
        val updated = service.setPresentation("1", preference)
        assertEquals(preference, updated.profiles.first().presentation)
        assertEquals(before.profiles.last(), updated.profiles.last())
        assertEquals(before.viewing, updated.viewing)
        assertEquals("2", updated.activeId)
        assertFailsWith<IllegalArgumentException> { service.setPresentation("missing", preference) }
        assertEquals(updated, service.snapshot())
        assertEquals(updated, HouseholdProfileService(Store()).restoreEmptyHousehold(service.exportBackup()))
    }

    @Test
    fun `protected profile locks on switch and process restart and blocks mutation and plaintext backup`() = runBlocking {
        val store = Store()
        var id = 0
        val service = HouseholdProfileService(store) { (++id).toString() }
        service.create("One")
        service.create("Two")
        val media = HouseholdMediaKey("local-document", "a".repeat(64))
        service.recordPlayback("1", media, 1234, false)
        service.changePin("1", null, "123456")
        assertTrue(service.canAccess("1"))
        assertTrue(service.snapshot().profiles.first().pin != null)
        assertFailsWith<IllegalArgumentException> { service.exportBackup() }
        service.select("2")
        assertEquals(false, service.canAccess("1"))
        assertFailsWith<IllegalArgumentException> { service.select("1") }
        assertFailsWith<IllegalArgumentException> { service.recordPlayback("1", media, 20, true) }
        assertFailsWith<IllegalArgumentException> { service.setFavorite("1", media, true) }
        assertFailsWith<IllegalArgumentException> { service.delete("1") }
        assertFailsWith<IllegalArgumentException> { service.unlockAndSelect("1", "000000") }
        service.unlockAndSelect("1", "123456")
        val restarted = HouseholdProfileService(store)
        assertEquals(false, restarted.canAccess("1"))
        assertEquals("1", restarted.snapshot().activeId)
        assertFailsWith<IllegalArgumentException> { restarted.rename("1", "Changed") }
        restarted.unlockAndSelect("1", "123456")
        assertFailsWith<IllegalArgumentException> { restarted.changePin("1", "000000", null) }
        restarted.changePin("1", "123456", null)
        assertTrue(restarted.canAccess("1"))
        assertEquals(1234L, restarted.snapshot().viewing.single().positionMs)
        assertTrue(restarted.exportBackup().isNotEmpty())
    }

    @Test
    fun `five wrong PINs limit subsequent attempts for exactly thirty seconds without erasing records`() = runTest {
        var now = 1_000_000_000L
        val service = HouseholdProfileService(
            Store(),
            pinDispatcher = StandardTestDispatcher(testScheduler),
            monotonicNanos = { now },
        ) { "one" }
        service.create("One")
        val media = HouseholdMediaKey("local-document", "a".repeat(64))
        service.recordPlayback("one", media, 1234, false)
        service.changePin("one", null, "1234")
        service.lockActive()
        repeat(5) {
            assertEquals(HouseholdPinRejection.INCORRECT,
                assertFailsWith<HouseholdPinVerificationException> {
                    service.unlockAndSelect("one", "0000")
                }.reason)
        }
        assertEquals(HouseholdPinRejection.TEMPORARILY_LIMITED,
            assertFailsWith<HouseholdPinVerificationException> {
                service.unlockAndSelect("one", "1234")
            }.reason)
        now += 29_999_999_999L
        assertEquals(HouseholdPinRejection.TEMPORARILY_LIMITED,
            assertFailsWith<HouseholdPinVerificationException> {
                service.unlockAndSelect("one", "1234")
            }.reason)
        assertEquals(false, service.canAccess("one"))
        assertEquals("one", service.snapshot().activeId)
        now += 1L
        service.unlockAndSelect("one", "1234")
        assertTrue(service.canAccess("one"))
        assertEquals(1234L, service.snapshot().viewing.single().positionMs)
        service.lockActive()
        assertFailsWith<IllegalArgumentException> { service.unlockAndSelect("one", "0000") }
        service.unlockAndSelect("one", "1234")
        assertTrue(service.canAccess("one"))
    }

    @Test
    fun `PIN throttling is isolated per profile and also applies to credential removal`() = runTest {
        var now = 1_000_000_000L
        var id = 0
        val service = HouseholdProfileService(
            Store(),
            pinDispatcher = StandardTestDispatcher(testScheduler),
            monotonicNanos = { now },
        ) { (++id).toString() }
        val media = HouseholdMediaKey("local-document", "a".repeat(64))
        service.create("One")
        service.create("Two")
        service.recordPlayback("1", media, 1234, false)
        service.recordPlayback("2", media, 5678, false)
        service.changePin("1", null, "1234")
        service.select("2")
        service.changePin("2", null, "5678")
        val before = service.snapshot()
        repeat(5) {
            assertFailsWith<IllegalArgumentException> { service.unlockAndSelect("1", "0000") }
        }
        assertFailsWith<IllegalArgumentException> { service.unlockAndSelect("1", "1234") }
        assertEquals(before, service.snapshot())
        assertEquals(false, service.canAccess("1"))
        assertTrue(service.canAccess("2"))

        // The other profile remains usable, and its own wrong PIN budget is
        // shared by unlock and removal; a valid PIN is not a throttle bypass.
        repeat(5) {
            assertEquals(HouseholdPinRejection.INCORRECT,
                assertFailsWith<HouseholdPinVerificationException> { service.changePin("2", "0000", null) }.reason)
        }
        assertEquals(HouseholdPinRejection.TEMPORARILY_LIMITED,
            assertFailsWith<HouseholdPinVerificationException> { service.changePin("2", "5678", null) }.reason)
        service.lockActive()
        assertFailsWith<IllegalArgumentException> { service.unlockAndSelect("2", "5678") }
        assertEquals(before, service.snapshot())

        now += 30_000_000_000L
        service.unlockAndSelect("2", "5678")
        val removed = service.changePin("2", "5678", null)
        assertEquals(before.viewing, removed.viewing)
        assertEquals(before.profiles.first(), removed.profiles.first())
        assertEquals(before.profiles.last().copy(pin = null), removed.profiles.last())
        assertTrue(service.canAccess("2"))
        assertEquals(false, service.canAccess("1"))
        service.unlockAndSelect("1", "1234")
        assertTrue(service.canAccess("1"))
        assertEquals(before.viewing, service.snapshot().viewing)
    }

    @Test
    fun `invalid state changes are rejected without modifying the store`() = runBlocking {
        val service = HouseholdProfileService(Store()) { "1" }
        service.create("One")
        val original = service.snapshot()
        assertFailsWith<IllegalArgumentException> { service.create("Duplicate id") }
        assertFailsWith<IllegalArgumentException> { service.rename("1", " ") }
        assertFailsWith<IllegalArgumentException> { service.select("missing") }
        assertFailsWith<IllegalArgumentException> {
            service.recordPlayback("1", HouseholdMediaKey("local", "item"), -1, false)
        }
        assertEquals(original, service.snapshot())
    }
}
