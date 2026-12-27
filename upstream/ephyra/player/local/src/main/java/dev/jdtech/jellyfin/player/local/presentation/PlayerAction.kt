package dev.jdtech.jellyfin.player.local.presentation

import dev.jdtech.jellyfin.domain.common.model.ItemId

/**
 * User intents for the [PlayerViewModel]. Following the rest of the app's MVI pattern, screens
 * (phone and TV) call [PlayerViewModel.onAction] instead of poking at the player directly.
 */
sealed interface PlayerAction {
    /**
     * Seek to a displayed chapter only while its item and start position still match playback.
     * No-op for stale, missing or out-of-bounds selections.
     */
    data class JumpToChapter(val index: Int, val itemId: ItemId?, val startPosition: Long) : PlayerAction
}
