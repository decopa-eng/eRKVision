package dev.jdtech.jellyfin.database

import javax.crypto.spec.SecretKeySpec

/** Synthetic fixture key, only in JVM test sources. */
internal fun testJellyfinTokenCipher(): JellyfinTokenCipher =
    JellyfinTokenCipher { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
