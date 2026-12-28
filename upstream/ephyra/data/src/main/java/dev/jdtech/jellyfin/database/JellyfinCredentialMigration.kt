package dev.jdtech.jellyfin.database

import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.common.model.asString
import kotlinx.coroutines.CancellationException

/**
 * Room runs this migration inside its schema transaction. Version 27 values are
 * always legacy plaintext, even if they happen to resemble an envelope.
 * No schema fields other than the database version change.
 */
internal fun jellyfinCredentialMigration(
    cipher: StoredTokenCipher,
    provision: () -> Unit,
): Migration = object : Migration(startVersion = 27, endVersion = 28) {
    override suspend fun migrate(connection: SQLiteConnection) {
        try {
            provision()
            // Close the SELECT before updating the same table. Keep only encrypted
            // results, never a list of legacy plaintext values.
            val encrypted = connection.prepare(
                "SELECT id, serverId, accessToken FROM users WHERE accessToken IS NOT NULL ORDER BY id",
            ).use { query ->
                buildList {
                    while (query.step()) {
                        val id = query.getText(0).toUserId()
                        val serverId = query.getText(1).toServerId()
                        add(EncryptedRow(id, serverId, checkNotNull(cipher.encrypt(serverId, id, query.getText(2)))))
                    }
                }
            }
            for (row in encrypted) {
                connection.prepare(
                    "UPDATE users SET accessToken = ? WHERE id = ? AND serverId = ?",
                ).use { update ->
                    update.bindText(1, row.envelope)
                    update.bindText(2, row.id.asString())
                    update.bindText(3, row.serverId.asString())
                    check(!update.step())
                }
                connection.prepare("SELECT changes()").use { count ->
                    check(count.step() && count.getLong(0) == 1L)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Avoid leaking old values or provider/SQL diagnostics to startup logs.
            throw CredentialStorageException()
        }
    }
}

private data class EncryptedRow(val id: UserId, val serverId: ServerId, val envelope: String)

/**
 * Provision only for newly created or the pre-existing explicitly supported
 * destructive version-1 fallback. Normal opens never recreate a missing key.
 * A legacy migration provisions in its own version-specific callback.
 */
internal fun jellyfinCredentialAdmission(
    provision: () -> Unit,
    requireExisting: () -> Unit,
): RoomDatabase.Callback = object : RoomDatabase.Callback() {
    override suspend fun onCreate(connection: SQLiteConnection) {
        provision()
    }

    override suspend fun onDestructiveMigration(connection: SQLiteConnection) {
        provision()
    }

    override suspend fun onOpen(connection: SQLiteConnection) {
        requireExisting()
    }
}
