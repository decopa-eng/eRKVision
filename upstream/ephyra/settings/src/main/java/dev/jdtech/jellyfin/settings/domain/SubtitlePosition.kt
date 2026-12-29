package dev.jdtech.jellyfin.settings.domain

/** Relative lift levels, retaining each renderer's native default baseline. */
enum class SubtitlePosition(val key: String, val bottomPaddingFraction: Float, val mpvPositionPercent: Int) {
    NORMAL("normal", 0.08f, 100),
    RAISED("raised", 0.16f, 92),
    HIGH("high", 0.24f, 84);

    companion object {
        fun fromPreference(value: String?): SubtitlePosition =
            when (value) {
                RAISED.key -> RAISED
                HIGH.key -> HIGH
                else -> NORMAL
            }
    }
}
