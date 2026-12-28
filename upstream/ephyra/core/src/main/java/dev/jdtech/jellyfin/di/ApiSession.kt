package dev.jdtech.jellyfin.di

import dev.jdtech.jellyfin.application.server.port.StoredServers
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.server.model.ServerType
import dev.jdtech.jellyfin.domain.server.model.ServerWithAddressAndUser
import dev.jdtech.jellyfin.domain.server.port.ActiveServer
import dev.jdtech.jellyfin.domain.server.port.ActiveServerHolder
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import timber.log.Timber

/**
 * What the API client needs to act for the current server and user: the server's current address,
 * and the current user's token and id. All null when the database has no address for the server.
 *
 * CE (#770): and the server's stored type, which picks the adapter ([ActiveServer.type]). Null when
 * the database has no such server.
 */
internal data class ApiSession(
    val serverId: ServerId,
    val baseUrl: String?,
    val accessToken: String?,
    val userId: UserId?,
    val serverType: String? = ServerType.JELLYFIN.value,
)

/** The session the database describes for [serverId], the way the client was always set up. */
internal fun ServerWithAddressAndUser?.toApiSession(serverId: ServerId): ApiSession {
    val type = this?.server?.type
    val address = this?.address ?: return ApiSession(serverId, null, null, null, type)
    return ApiSession(serverId, address.address, user?.accessToken, user?.id, type)
}

/**
 * #899: [this] as the value the app talks to: the server's type, address and id with the user's
 * token and id, put on together.
 */
internal fun ApiSession.toActiveServer(): ActiveServer =
    ActiveServer(
        type = serverType,
        serverId = serverId,
        baseUrl = baseUrl,
        accessToken = accessToken,
        userId = userId,
    )

/**
 * Restore credentials only from the authoritative encrypted Room store.
 * Preferences hold metadata for UI observers, never an authentication token.
 * A missing key or unavailable database must not revive a cached credential.
 */
internal class SavedSessionRestorer(
    private val appPreferences: AppPreferences,
    private val storedServers: StoredServers,
) {
    fun restore(active: ActiveServerHolder) {
        val initial = try {
            // The old cache is not a second credential authority. Remove it even when
            // no server is selected, and refuse authentication if removal fails.
            if (!appPreferences.removeLegacySessionAccessToken()) {
                Timber.w("Could not remove obsolete session credential")
                return
            }
            val serverId = appPreferences.currentServerId()
            serverId?.let {
                runBlocking(Dispatchers.IO) {
                    storedServers.serverWithAddressAndUser(it).toApiSession(it)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Database startup/recovery owns the error UI. Do not log credential or
            // provider diagnostics, and do not restore from stale preferences.
            Timber.w("Could not restore authenticated session from storage")
            return
        }
        initial?.let { active.switchTo(it.toActiveServer()) }
        appPreferences.saveApiSession(initial)
        mirrorApiSession(active, appPreferences, storedServers, initial)
    }
}

/** Non-credential metadata used by UI observers; not an authentication source. */
internal fun AppPreferences.savedApiSession(): ApiSession? {
    val serverId = getValue(sessionServerId)?.toServerId() ?: return null
    val userId = getValue(sessionUserId)?.toUserId()
    return ApiSession(
        serverId,
        getValue(sessionBaseUrl),
        null,
        userId,
        getValue(sessionServerType) ?: ServerType.JELLYFIN.value,
    )
}

internal fun AppPreferences.saveApiSession(session: ApiSession?) {
    if (savedApiSession() == session?.copy(accessToken = null)) return
    sharedPreferences
        .edit()
        .putString(sessionServerId.backendName, session?.serverId?.asString())
        .putString(sessionBaseUrl.backendName, session?.baseUrl)
        .putString(sessionUserId.backendName, session?.userId?.asString())
        .putString(sessionServerType.backendName, session?.serverType)
        .apply()
}

/**
 * Keeps non-credential metadata in preferences equal to what the database says, whatever
 * changes it: a login, a server, user or address switch, a deleted user or server. Every one of
 * those writes Room, so watching Room covers them all from one place.
 *
 * The client itself is only corrected once, at the first observation: Room may change between
 * the initial authoritative read and the first observation. Later changes are applied to the client by the code that
 * makes them (SetupRepositoryImpl), as before. The correction is skipped when that code has already
 * changed the client since [initial] was applied.
 *
 * #899: the correction replaces the whole value, type included, and only while the value of
 * [initial] is still on ([ActiveServerHolder.switchTo] with the expected value): no check and then
 * a write that a switch could come in between.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun mirrorApiSession(
    active: ActiveServerHolder,
    appPreferences: AppPreferences,
    storedServers: StoredServers,
    initial: ApiSession?,
) {
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        var first = true
        appPreferences
            .observeCurrentServerId()
            .flatMapLatest { serverId ->
                if (serverId == null) {
                    flowOf(null)
                } else {
                    storedServers.observeServerWithAddressAndUser(serverId).map {
                        it.toApiSession(serverId)
                    }
                }
            }
            .distinctUntilChanged()
            .catch { e ->
                if (e is CancellationException) throw e
                Timber.w("Failed to watch the current session")
            }
            .collect { session ->
                if (first) {
                    first = false
                    if (initial != null && session != null && session != initial) {
                        active.switchTo(session.toActiveServer(), initial.toActiveServer())
                    }
                }
                appPreferences.saveApiSession(session)
            }
    }
}
