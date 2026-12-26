package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.application.profiles.port.HouseholdProfileStore
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdProfiles
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Single-process local snapshot adapter. Use one app-scoped instance in the composition root.
 * No tokens, PIN secrets or server credentials belong in this file.
 * Corrupt, unsupported or unreadable snapshots fail closed, not reset.
 */
class FileHouseholdProfileStore(
    private val file: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : HouseholdProfileStore {
    private val lock = Any()

    override suspend fun read(): HouseholdProfiles = withContext(io) {
        synchronized(lock) { load() }
    }

    override suspend fun update(transform: (HouseholdProfiles) -> HouseholdProfiles): HouseholdProfiles =
        withContext(io) {
            synchronized(lock) {
                val before = loadExisting()
                val next = transform(before ?: HouseholdProfiles())
                // Keep first-write semantics, but avoid serialization, fsync and atomic replacement
                // for a validated existing snapshot whose persisted value did not change.
                if (before == null || next != before) persist(next)
                next
            }
        }

    private fun load(): HouseholdProfiles = loadExisting() ?: HouseholdProfiles()

    private fun loadExisting(): HouseholdProfiles? {
        val path = file.toPath()
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        check(attrs.isRegularFile) { "Invalid household snapshot file type" }
        check(attrs.size() <= MAX_BYTES) { "Household snapshot exceeds inspection limit" }
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                check(count > 0 && count <= MAX_BYTES - out.size()) { "Household snapshot exceeds inspection limit" }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        // Reject pathological nesting before the serializer sees it. Quotes
        // and escaped quotes are not structural characters.
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in text) {
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{', '[' -> { depth++; check(depth <= 32) { "Household JSON nesting exceeds inspection limit" } }
                '}', ']' -> { depth--; check(depth >= 0) { "Invalid household JSON nesting" } }
            }
        }
        check(depth == 0 && !quoted) { "Incomplete household snapshot" }
        return Json.decodeFromString<HouseholdProfiles>(text)
    }

    private fun persist(state: HouseholdProfiles) {
        val bytes = Json.encodeToString(HouseholdProfiles.serializer(), state).encodeToByteArray(throwOnInvalidSequence = true)
        check(bytes.size <= MAX_BYTES) { "Household snapshot exceeds storage limit" }
        val target = file.absoluteFile.toPath()
        val parent = requireNotNull(target.parent)
        Files.createDirectories(parent)
        val pending = Files.createTempFile(parent, ".household-", ".pending")
        try {
            FileOutputStream(pending.toFile()).use {
                it.write(bytes)
                it.fd.sync()
            }
            // Never replace the previous snapshot with a partially written one.
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    internal companion object {
        // Existing v1 format is unchanged. Larger existing archives are
        // preserved and require explicit recovery, never silently reset.
        const val MAX_BYTES = 16 * 1024 * 1024
    }
}
