package dev.jdtech.jellyfin.domain.downloads.rule

import dev.jdtech.jellyfin.domain.catalog.model.ItemTrickplayInfo

/**
 * CE (#849): how many trickplay sheets [info] has: [ItemTrickplayInfo.thumbnailCount] thumbnails,
 * [ItemTrickplayInfo.tileWidth] x [ItemTrickplayInfo.tileHeight] to a sheet, the last one partly
 * filled. The same count as the player's `TrickplayTiles.sheetCount`.
 */
fun trickplaySheetCount(info: ItemTrickplayInfo): Int {
    if (info.thumbnailCount <= 0 || info.interval <= 0 ||
        info.width <= 0 || info.height <= 0 || info.tileWidth <= 0 || info.tileHeight <= 0
    ) return 0
    // Match the player's representable cell count and bitmap rectangle bounds.
    // Reject malformed metadata rather than falling back to one HTTP request per thumbnail.
    val tilesPerSheet = info.tileWidth.toLong() * info.tileHeight
    if (tilesPerSheet > Int.MAX_VALUE ||
        info.width.toLong() * info.tileWidth > Int.MAX_VALUE ||
        info.height.toLong() * info.tileHeight > Int.MAX_VALUE
    ) return 0
    return ((info.thumbnailCount.toLong() - 1) / tilesPerSheet + 1).toInt()
}
