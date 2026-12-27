package dev.jdtech.jellyfin.domain.profiles.model

import kotlinx.serialization.json.Json

/** Portable local metadata only. Never transfers OS document grants or server accounts. */
object HouseholdBackup {
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_JSON_DEPTH = 32
    private val localKey = Regex("[0-9a-f]{64}")

    fun portable(state: HouseholdProfiles): HouseholdProfiles {
        val result = state.copy(viewing = state.viewing.filter { it.media.provider == "local-document" }
            .map { it.copy(reopenAllowed = false) })
        validate(result)
        return result
    }

    fun encode(state: HouseholdProfiles): ByteArray =
        Json.encodeToString(HouseholdProfiles.serializer(), portable(state))
            .encodeToByteArray().also { require(it.size <= MAX_BYTES) }

    fun decode(bytes: ByteArray): HouseholdProfiles {
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES)
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        requireBoundedJsonStructure(text)
        val state = Json.decodeFromString(HouseholdProfiles.serializer(), text)
        validate(state)
        return state
    }

    /** Reject excessive nesting before deserialization, including unknown fields.
     * The v1 schema is shallow; quoted and escaped brackets are ordinary text.
     * This is a bounded structural preflight, not a replacement for the JSON parser.
     */
    private fun requireBoundedJsonStructure(text: String) {
        val closing = CharArray(MAX_JSON_DEPTH)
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
                '{', '[' -> {
                    require(depth < MAX_JSON_DEPTH) { "Household backup JSON nesting exceeds inspection limit" }
                    closing[depth++] = if (c == '{') '}' else ']'
                }
                '}', ']' -> {
                    require(depth > 0 && closing[depth - 1] == c) { "Invalid household backup JSON structure" }
                    depth--
                }
            }
        }
        require(depth == 0 && !quoted) { "Incomplete household backup JSON" }
    }

    private fun validate(state: HouseholdProfiles) {
        require(state.profiles.none { it.pin != null }) { "Plaintext backups cannot contain protected profiles" }
        require(state.profiles.size <= 256 && state.viewing.size <= 20_000)
        require(state.profiles.all { it.id.length <= 128 && it.id.none { c -> c.isISOControl() || c == '/' || c == '\\' || c == ':' } })
        require(state.viewing.all {
            it.media.provider == "local-document" && localKey.matches(it.media.item) &&
                it.media.edition.isEmpty() && !it.reopenAllowed &&
                it.displayTitle?.let { title -> !title.contains('/') && !title.contains('\\') && !title.contains("://") } != false
        })
    }
}
