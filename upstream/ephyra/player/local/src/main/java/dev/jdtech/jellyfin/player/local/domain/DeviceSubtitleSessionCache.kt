package dev.jdtech.jellyfin.player.local.domain

import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * A private cache namespace per player. A close marks retirement without blocking the UI;
 * deletion and copies share the same monitor, so a completed late import cannot recreate
 * a retired directory. Call copy/cleanRetired on the IO dispatcher.
 *
 * Abandoned directories after process death remain evictable Android cache. Never sweep
 * the shared parent while another player or process may be using it.
 */
@OptIn(ExperimentalUuidApi::class)
internal class DeviceSubtitleSessionCache(parent: File) {
    private val importer = DeviceSubtitleImport(File(parent, Uuid.random().toString()))
    private val retired = AtomicBoolean(false)

    @Synchronized
    fun copy(name: String, preferTurkishLegacy: Boolean = false, open: () -> InputStream): DeviceSubtitleCopy {
        if (retired.get()) return unavailable()
        val result = importer.import(name, preferTurkishLegacy, open)
        return if (retired.get()) unavailable() else result
    }

    fun retire() {
        retired.set(true)
    }

    @Synchronized
    fun cleanRetired() {
        if (retired.get()) importer.deleteAll()
    }

    private fun unavailable() = DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE)
}
