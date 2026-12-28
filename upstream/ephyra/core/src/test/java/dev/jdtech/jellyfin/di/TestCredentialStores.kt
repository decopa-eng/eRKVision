package dev.jdtech.jellyfin.di

import dev.jdtech.jellyfin.data.di.DatabaseModule
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.database.StoredCredentialKeyAccess
import javax.crypto.spec.SecretKeySpec

// Synthetic key only; exercise the public composition path rather than bypassing encryption.
private val fixtureKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
private val fixtureKeys = StoredCredentialKeyAccess({ fixtureKey }, { fixtureKey })

internal fun testServerStore(dao: ServerDatabaseDao) =
    DatabaseModule.provideRoomServerStore(dao, fixtureKeys)

internal fun testPendingUserDataStore(dao: ServerDatabaseDao) =
    DatabaseModule.providePendingUserDataStore(dao, fixtureKeys)
