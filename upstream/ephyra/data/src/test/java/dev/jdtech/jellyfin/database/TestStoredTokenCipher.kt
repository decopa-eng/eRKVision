package dev.jdtech.jellyfin.database

import javax.crypto.spec.SecretKeySpec

/** Synthetic fixture key, only in JVM test sources. */
internal fun testStoredTokenCipher(): StoredTokenCipher =
    StoredTokenCipher { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }

internal fun testStoredCredentialKeyAccess(): StoredCredentialKeyAccess {
    val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    return StoredCredentialKeyAccess({ key }, { key })
}
