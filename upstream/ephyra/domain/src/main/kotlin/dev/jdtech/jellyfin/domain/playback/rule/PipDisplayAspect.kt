package dev.jdtech.jellyfin.domain.playback.rule

/** Android's standard PiP aspect range is 1:2.39 through 2.39:1.
 * VideoSize dimensions alone are not display geometry for non-square pixels.
 * Keep exact square-pixel ratios; otherwise approximate the display aspect
 * with a bounded rational, without changing source dimensions or rendering.
 */
fun pipDisplayAspect(width: Int, height: Int, pixelRatio: Float = 1f): Pair<Int, Int>? {
    if (width <= 0 || height <= 0 || !pixelRatio.isFinite() || pixelRatio <= 0f) return null
    val ratio = width.toDouble() * pixelRatio.toDouble() / height.toDouble()
    return when {
        ratio >= 2.39 -> 239 to 100
        ratio <= 100.0 / 239.0 -> 100 to 239
        pixelRatio == 1f -> width to height
        else -> Math.round(ratio * 100_000).toInt().coerceIn(41_842, 239_000) to 100_000
    }
}
