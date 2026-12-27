package dev.jdtech.jellyfin.domain.profiles.model

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Portable local metadata only. Never transfers OS document grants or server accounts. */
object HouseholdBackup {
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_JSON_DEPTH = 32
    // V1 objects have at most eight declared fields and no dynamic maps.
    // Bound retained key sets even for invalid inputs with many unknown keys.
    private const val MAX_JSON_OBJECT_MEMBERS = 64
    private val localKey = Regex("[0-9a-f]{64}")

    fun portable(state: HouseholdProfiles): HouseholdProfiles {
        val result = state.copy(viewing = state.viewing.filter { it.media.provider == "local-document" }
            .map { it.copy(reopenAllowed = false) })
        validate(result)
        return result
    }

    fun encode(state: HouseholdProfiles): ByteArray {
        val portable = portable(state)
        // Explicit version for standalone exports, while retaining the compact
        // v1 payload and the legacy decoder's default for older exports.
        // Do not change the shared persisted/wire serializer's default policy.
        val payload = Json.encodeToJsonElement(HouseholdProfiles.serializer(), portable).jsonObject
        val versioned = JsonObject(mapOf("schemaVersion" to JsonPrimitive(portable.schemaVersion)) + payload)
        return Json.encodeToString(JsonObject.serializer(), versioned)
            .encodeToByteArray().also { require(it.size <= MAX_BYTES) }
    }

    fun decode(bytes: ByteArray): HouseholdProfiles {
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES)
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        requireBoundedJsonStructure(text)
        val state = Json.decodeFromString(HouseholdProfiles.serializer(), text)
        validate(state)
        return state
    }

    /** Reject excessive nesting and ambiguous object members before deserialization.
     * Compare decoded key names, so an escaped spelling cannot hide a duplicate.
     * Only live object scopes retain key sets; quoted values are not keys.
     * This is a bounded structural preflight, not a replacement for the JSON parser.
     */
    private fun requireBoundedJsonStructure(text: String) {
        val closing = CharArray(MAX_JSON_DEPTH)
        val members = arrayOfNulls<MutableSet<String>>(MAX_JSON_DEPTH)
        var depth = 0
        var quoted = false
        var escaped = false
        var stringStart = 0
        for (i in text.indices) {
            val c = text[i]
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') {
                    quoted = false
                    if (depth > 0 && closing[depth - 1] == '}') {
                        var next = i + 1
                        while (next < text.length && text[next] in " \t\r\n") next++
                        if (next < text.length && text[next] == ':') {
                            val raw = text.substring(stringStart, i + 1)
                            val key = if ('\\' in raw) Json.decodeFromString(String.serializer(), raw)
                                else raw.substring(1, raw.length - 1)
                            val keys = requireNotNull(members[depth - 1])
                            require(key !in keys) { "Duplicate household backup JSON member" }
                            require(keys.size < MAX_JSON_OBJECT_MEMBERS) {
                                "Household backup JSON object exceeds member limit"
                            }
                            keys.add(key)
                        }
                    }
                }
            } else when (c) {
                '"' -> {
                    quoted = true
                    stringStart = i
                }
                '{', '[' -> {
                    require(depth < MAX_JSON_DEPTH) { "Household backup JSON nesting exceeds inspection limit" }
                    closing[depth] = if (c == '{') '}' else ']'
                    members[depth] = if (c == '{') mutableSetOf() else null
                    depth++
                }
                '}', ']' -> {
                    require(depth > 0 && closing[depth - 1] == c) { "Invalid household backup JSON structure" }
                    depth--
                    members[depth] = null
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
