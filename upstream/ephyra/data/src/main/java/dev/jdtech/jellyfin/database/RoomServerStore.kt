package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.application.playback.port.StoredTrackPreferences
import dev.jdtech.jellyfin.application.profiles.port.UserLocks
import dev.jdtech.jellyfin.application.server.port.ServerAddresses
import dev.jdtech.jellyfin.application.server.port.StoredServers
import dev.jdtech.jellyfin.application.server.port.StoredUsers
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.ServerAddressId
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.playback.model.SeriesTrackPreference
import dev.jdtech.jellyfin.domain.server.model.Server
import dev.jdtech.jellyfin.domain.server.model.ServerAddress
import dev.jdtech.jellyfin.domain.server.model.ServerWithAddressAndUser
import dev.jdtech.jellyfin.domain.server.model.ServerWithAddresses
import dev.jdtech.jellyfin.domain.server.model.User
import dev.jdtech.jellyfin.models.toSeriesTrackPreference
import dev.jdtech.jellyfin.models.toSeriesTrackPreferenceDto
import dev.jdtech.jellyfin.models.toServer
import dev.jdtech.jellyfin.models.toServerAddress
import dev.jdtech.jellyfin.models.toServerAddressEntity
import dev.jdtech.jellyfin.models.toServerEntity
import dev.jdtech.jellyfin.models.toServerWithAddressAndUser
import dev.jdtech.jellyfin.models.toServerWithAddresses
import dev.jdtech.jellyfin.models.toUser
import dev.jdtech.jellyfin.models.toUserEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * #899: the server store over the Room tables; each method is the DAO call its callers made. #967:
 * its roles are [StoredServers], [ServerAddresses], [StoredUsers] and [UserLocks]; #966: and
 * [StoredTrackPreferences], the tracks each user picked by hand in a series.
 */
class RoomServerStore internal constructor(
    private val database: ServerDatabaseDao,
    private val cipher: JellyfinTokenCipher,
) :
    StoredServers, ServerAddresses, StoredUsers, UserLocks, StoredTrackPreferences {
    override suspend fun server(id: ServerId): Server? = database.getServer(id)?.toServer()

    override fun observeServer(id: ServerId): Flow<Server?> =
        database.observeServer(id).map { it?.toServer() }

    override suspend fun serversWithAddresses(): List<ServerWithAddresses> =
        database.getServersWithAddresses().map { it.toServerWithAddresses(cipher) }

    override suspend fun serverWithAddresses(id: ServerId): ServerWithAddresses =
        database.getServerWithAddresses(id).toServerWithAddresses(cipher)

    override suspend fun serverWithAddressAndUser(id: ServerId): ServerWithAddressAndUser? =
        database.getServerWithAddressAndUser(id)?.toServerWithAddressAndUser(cipher)

    override fun observeServerWithAddressAndUser(id: ServerId): Flow<ServerWithAddressAndUser?> =
        database.observeServerWithAddressAndUser(id).map { it?.toServerWithAddressAndUser(cipher) }

    override fun observeServersCount(): Flow<Int> = database.observeServersCount()

    override suspend fun insertServer(server: Server) =
        database.insertServer(server.toServerEntity())

    override suspend fun renameServer(id: ServerId, name: String) =
        database.updateServerName(id, name)

    override suspend fun setCurrentAddress(serverId: ServerId, addressId: ServerAddressId) =
        database.updateServerCurrentAddress(serverId, addressId)

    override suspend fun setAutoSwitchAddress(id: ServerId, on: Boolean) =
        database.updateServerAutoSwitchAddress(id, on)

    override suspend fun deleteServer(id: ServerId) = database.deleteServer(id)

    override suspend fun hasStoredMoviesOrShows(serverId: ServerId): Boolean =
        database.countMoviesByServerId(serverId) > 0 || database.countShowsByServerId(serverId) > 0

    override suspend fun insertAddress(address: ServerAddress) =
        database.insertServerAddressInOrder(address.toServerAddressEntity())

    override suspend fun setAddressOrder(serverId: ServerId, ids: List<ServerAddressId>) =
        database.updateAddressOrder(serverId, ids)

    override suspend fun address(id: ServerAddressId): ServerAddress =
        database.getAddress(id = id).toServerAddress()

    override suspend fun currentAddress(serverId: ServerId): ServerAddress? =
        database.getServerCurrentAddress(serverId)?.toServerAddress()

    override suspend fun deleteAddress(id: ServerAddressId) = database.deleteServerAddress(id)

    override suspend fun user(id: UserId): User? = database.getUser(id)?.toUser(cipher)

    override suspend fun users(serverId: ServerId): List<User> =
        database.getUsers(serverId).map { it.toUser(cipher) }

    override fun observeUsersCount(serverId: ServerId): Flow<Int> =
        database.observeUsersCount(serverId)

    override suspend fun currentUser(serverId: ServerId): User? =
        database.getServerCurrentUser(serverId)?.toUser(cipher)

    override fun observeCurrentUser(serverId: ServerId): Flow<User?> =
        database.observeServerCurrentUser(serverId).map { it?.toUser(cipher) }

    override fun observeCurrentUserId(serverId: ServerId): Flow<UserId?> =
        database.observeServerCurrentUserId(serverId)

    override suspend fun setCurrentUser(serverId: ServerId, userId: UserId) =
        database.updateServerCurrentUser(serverId, userId)

    override suspend fun clearCurrentUser(serverId: ServerId) =
        database.clearServerCurrentUser(serverId)

    override suspend fun insertUser(user: User) {
        // Opening Room must finish fresh/legacy key admission before encryption,
        // even if this is the first store call in a new process.
        database.getServersCount()
        database.insertUser(user.toUserEntity(cipher))
    }

    override suspend fun deleteUser(id: UserId) = database.deleteUser(id)

    override suspend fun setUserImageTag(id: UserId, tag: String?) =
        database.updateUserPrimaryImageTag(id, tag)

    override suspend fun setUserPin(id: UserId, hash: String?, salt: String?) =
        database.updateUserPin(id, hash, salt)

    override suspend fun setUserPattern(id: UserId, hash: String, salt: String) =
        database.updateUserPattern(id, hash, salt)

    override suspend fun setUserPinOnStart(id: UserId, pinOnStart: Boolean) =
        database.updateUserPinOnStart(id, pinOnStart)

    override suspend fun trackPreferences(
        userId: UserId,
        seriesId: ItemId,
    ): List<SeriesTrackPreference> =
        database.getSeriesTrackPreferences(userId, seriesId).map { it.toSeriesTrackPreference() }

    override suspend fun saveTrackPreference(preference: SeriesTrackPreference) =
        database.insertSeriesTrackPreference(preference.toSeriesTrackPreferenceDto())
}
