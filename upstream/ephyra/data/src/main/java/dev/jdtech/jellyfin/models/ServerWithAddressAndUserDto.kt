package dev.jdtech.jellyfin.models

import androidx.room3.Embedded
import androidx.room3.Relation
import dev.jdtech.jellyfin.database.JellyfinTokenCipher
import dev.jdtech.jellyfin.domain.server.model.ServerWithAddressAndUser

data class ServerWithAddressAndUserDto(
    @Embedded val server: ServerEntity,
    @Relation(parentColumns = ["currentServerAddressId"], entityColumns = ["id"])
    val address: ServerAddressEntity?,
    @Relation(parentColumns = ["currentUserId"], entityColumns = ["id"]) val user: UserEntity?,
)

internal fun ServerWithAddressAndUserDto.toServerWithAddressAndUser(cipher: JellyfinTokenCipher): ServerWithAddressAndUser =
    ServerWithAddressAndUser(server.toServer(), address?.toServerAddress(), user?.toUser(cipher))
