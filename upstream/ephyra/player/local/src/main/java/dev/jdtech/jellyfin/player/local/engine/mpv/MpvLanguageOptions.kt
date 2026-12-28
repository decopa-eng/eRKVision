package dev.jdtech.jellyfin.player.local.engine.mpv

import dev.jdtech.jellyfin.domain.playback.rule.normalizeLanguage

/**
 * Translate Media3 language preferences to mpv's language list options.
 * A region is not a language. Preserve the configured order and omit unknown
 * or duplicate language identities, including ISO 639 aliases.
 */
internal fun mpvLanguageOptions(audio: List<String>, subtitles: List<String>): Map<String, String> =
    buildMap {
        fun option(name: String, languages: List<String>) {
            val codes = languages.mapNotNull(::normalizeLanguage).distinct()
            if (codes.isNotEmpty()) put(name, codes.joinToString(","))
        }
        option("alang", audio)
        option("slang", subtitles)
    }
