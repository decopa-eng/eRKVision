package dev.jdtech.jellyfin.ce.watchnext

import android.content.Context
import android.content.Intent
import dev.jdtech.jellyfin.MainActivity
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.server.model.AccountKey

/**
 * What a Watch Next program opens: the item, resumed in the player. Both server and user
 * must match the current account. Old user-only intents cannot establish ownership.
 */
data class WatchNextLink(val itemId: String, val itemType: WatchNextItemType, val account: AccountKey) {
    fun matchesAccount(current: AccountKey?): Boolean = account == current
    fun toIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_PLAY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(EXTRA_ITEM_ID, itemId)
            .putExtra(EXTRA_ITEM_TYPE, itemType.name)
            .putExtra(EXTRA_USER_ID, account.userId.asString())
            .putExtra(EXTRA_SERVER_ID, account.serverId.asString())

    companion object {
        const val ACTION_PLAY = "nl.midasvo.findroid.ce.action.WATCH_NEXT_PLAY"
        private const val EXTRA_ITEM_ID = "watch_next_item_id"
        private const val EXTRA_ITEM_TYPE = "watch_next_item_type"
        private const val EXTRA_USER_ID = "watch_next_user_id"
        private const val EXTRA_SERVER_ID = "watch_next_server_id"

        fun fromIntent(intent: Intent?): WatchNextLink? {
            if (intent?.action != ACTION_PLAY) return null
            val server = intent.getStringExtra(EXTRA_SERVER_ID)?.takeIf { it.isNotBlank() } ?: return null
            val user = intent.getStringExtra(EXTRA_USER_ID)?.takeIf { it.isNotBlank() } ?: return null
            return WatchNextLink(
                itemId = intent.getStringExtra(EXTRA_ITEM_ID)?.takeIf { it.isNotBlank() } ?: return null,
                itemType =
                    WatchNextItemType.entries.firstOrNull {
                        it.name == intent.getStringExtra(EXTRA_ITEM_TYPE)
                    } ?: return null,
                account = AccountKey(server.toServerId(), user.toUserId()),
            )
        }
    }
}
