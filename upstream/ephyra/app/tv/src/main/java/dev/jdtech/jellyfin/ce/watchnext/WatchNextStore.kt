package dev.jdtech.jellyfin.ce.watchnext

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.server.model.AccountKey
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What Watch Next keeps between syncs: whose items the programs are, which program shows which
 * item, and which items the user removed from the row.
 */
@Singleton
class WatchNextStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("watch_next", Context.MODE_PRIVATE)

    /** The account whose items the programs show. Legacy user-only ownership is unknown. */
    var ownerAccount: AccountKey?
        get() {
            val server = prefs.getString(KEY_OWNER_SERVER, null)?.takeIf { it.isNotBlank() } ?: return null
            val user = prefs.getString(KEY_OWNER, null)?.takeIf { it.isNotBlank() } ?: return null
            return AccountKey(server.toServerId(), user.toUserId())
        }
        set(value) = prefs.edit {
            putString(KEY_OWNER_SERVER, value?.serverId?.asString())
            putString(KEY_OWNER, value?.userId?.asString())
        }

    /** True only when rows are known empty or were published under hidden-spoiler policy. */
    val spoilerSafe: Boolean
        get() = prefs.getBoolean(KEY_SPOILER_SAFE, false)

    /** Persist the unsafe marker before publishing revealing data, even across process death. */
    fun markSpoilerUnsafe(): Boolean =
        prefs.edit().putBoolean(KEY_SPOILER_SAFE, false).commit()

    /** Program id per item id. */
    var programs: Map<String, Long>
        get() = readMap(KEY_PROGRAMS)
        set(value) = writeMap(KEY_PROGRAMS, value)

    /** Position (ms) per item id at the moment the user removed it from the row. */
    var dismissed: Map<String, Long>
        get() = readMap(KEY_DISMISSED)
        set(value) = writeMap(KEY_DISMISSED, value)

    /** Only accept a provider-observed hidden row that still belongs to this account and mapping. */
    @Synchronized
    internal fun dismissObserved(owner: AccountKey, program: PublishedProgram) {
        if (ownerAccount != owner || program.browsable) return
        val itemId = program.itemId ?: return
        if (programs[itemId] != program.programId) return
        val position = program.entry?.takeIf { it.itemId == itemId }?.positionMs ?: UNKNOWN_POSITION
        dismissed = dismissed + (itemId to position)
    }

    /**
     * Stores the dismissals a sync worked out from [before], keeping any the user made while the
     * sync ran.
     */
    @Synchronized
    fun updateDismissed(before: Map<String, Long>, after: Map<String, Long>) {
        val current = dismissed
        val merged = after.toMutableMap()
        // A launcher callback can add a dismissal or replace its position after the
        // planner took its snapshot. Its observed change takes precedence over that plan.
        for ((itemId, position) in current) {
            if (before[itemId] != position) merged[itemId] = position
        }
        for (itemId in before.keys) {
            if (itemId !in current) merged.remove(itemId)
        }
        dismissed = merged
    }

    @Synchronized
    fun rememberHiddenPrograms(published: List<PublishedProgram>) {
        val merged = dismissed.toMutableMap()
        for (program in published) {
            val itemId = program.itemId ?: continue
            if (!program.browsable) merged.putIfAbsent(itemId, program.entry?.positionMs ?: UNKNOWN_POSITION)
        }
        dismissed = merged
    }

    /** Called only after verified empty provider; preserve account and dismissal map. */
    @Synchronized
    fun markPrivacyCleared() {
        prefs.edit {
            remove(KEY_PROGRAMS)
            putBoolean(KEY_SPOILER_SAFE, true)
        }
    }

    @Synchronized
    fun clear() {
        prefs.edit { clear() }
    }

    private fun readMap(key: String): Map<String, Long> =
        prefs
            .getStringSet(key, emptySet())
            .orEmpty()
            .mapNotNull { line ->
                val itemId = line.substringBefore(SEPARATOR)
                val value =
                    line.substringAfter(SEPARATOR, "").toLongOrNull() ?: return@mapNotNull null
                itemId to value
            }
            .toMap()

    private fun writeMap(key: String, map: Map<String, Long>) {
        prefs.edit {
            putStringSet(key, map.map { (itemId, value) -> "$itemId$SEPARATOR$value" }.toSet())
        }
    }

    private companion object {
        const val KEY_OWNER = "owner_user_id"
        const val KEY_OWNER_SERVER = "owner_server_id"
        const val KEY_SPOILER_SAFE = "spoiler_safe"
        const val KEY_PROGRAMS = "programs"
        const val KEY_DISMISSED = "dismissed"
        const val SEPARATOR = "="
    }
}
