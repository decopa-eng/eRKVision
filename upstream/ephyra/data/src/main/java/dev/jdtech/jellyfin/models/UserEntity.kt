package dev.jdtech.jellyfin.models

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import dev.jdtech.jellyfin.database.JellyfinTokenCipher
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.server.model.ProfileLockType
import dev.jdtech.jellyfin.domain.server.model.User

/** The Room row of a [User] (#899). */
@Entity(
    tableName = "users",
    foreignKeys =
        [
            ForeignKey(
                entity = ServerEntity::class,
                parentColumns = arrayOf("id"),
                childColumns = arrayOf("serverId"),
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class UserEntity(
    @PrimaryKey val id: UserId,
    val name: String,
    @ColumnInfo(index = true) val serverId: ServerId,
    /** At schema 28 and later, an authenticated envelope, not a usable server token. */
    val accessToken: String? = null,
    /** Tag of the user's Jellyfin profile picture; null when they have none. */
    val primaryImageTag: String? = null,
    /** CE (#299): the profile PIN's PBKDF2 hash with [pinSalt]; null when it has none. */
    val pinHash: String? = null,
    val pinSalt: String? = null,
    @ColumnInfo(defaultValue = "1") val pinOnStart: Boolean = true,
    /** CE (#330): [ProfileLockType.value] of the lock. */
    @ColumnInfo(defaultValue = "pin") val lockType: String = ProfileLockType.PIN.value,
)

internal fun UserEntity.toUser(cipher: JellyfinTokenCipher): User =
    User(
        id = id,
        name = name,
        serverId = serverId,
        accessToken = cipher.decrypt(serverId.asString(), id.asString(), accessToken),
        primaryImageTag = primaryImageTag,
        pinHash = pinHash,
        pinSalt = pinSalt,
        pinOnStart = pinOnStart,
        lockType = lockType,
    )

internal fun User.toUserEntity(cipher: JellyfinTokenCipher): UserEntity =
    UserEntity(
        id = id,
        name = name,
        serverId = serverId,
        accessToken = cipher.encrypt(serverId.asString(), id.asString(), accessToken),
        primaryImageTag = primaryImageTag,
        pinHash = pinHash,
        pinSalt = pinSalt,
        pinOnStart = pinOnStart,
        lockType = lockType,
    )
