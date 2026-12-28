package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.UserId
import dev.jdtech.jellyfin.domain.common.model.asString
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** An authenticated, account-bound storage envelope. It never accepts plaintext on read. */
internal class StoredTokenCipher(private val existingKey: () -> SecretKey) {
    fun encrypt(serverId: ServerId, userId: UserId, token: String?): String? {
        if (token == null) return null
        return protectedOperation {
            val plain = token.encodeToByteArray(throwOnInvalidSequence = true)
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                // The provider generates a fresh IV; do not supply one for encryption.
                cipher.init(Cipher.ENCRYPT_MODE, existingKey())
                val iv = cipher.iv
                check(iv.size == IV_BYTES)
                cipher.updateAAD(aad(serverId, userId))
                val encrypted = cipher.doFinal(plain)
                check(encrypted.size.toLong() == plain.size.toLong() + TAG_BYTES)
                PREFIX + encoder.encodeToString(iv + encrypted)
            } finally {
                plain.fill(0)
            }
        }
    }

    fun decrypt(serverId: ServerId, userId: UserId, envelope: String?): String? {
        if (envelope == null) return null
        return protectedOperation {
            check(envelope.startsWith(PREFIX))
            val encoded = envelope.substring(PREFIX.length)
            val bytes = decoder.decode(encoded)
            check(bytes.size >= IV_BYTES + TAG_BYTES)
            check(encoder.encodeToString(bytes) == encoded)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                existingKey(),
                GCMParameterSpec(TAG_BYTES * 8, bytes.copyOfRange(0, IV_BYTES)),
            )
            cipher.updateAAD(aad(serverId, userId))
            val plain = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
            try {
                plain.decodeToString(throwOnInvalidSequence = true)
            } finally {
                plain.fill(0)
            }
        }
    }

    private fun aad(serverId: ServerId, userId: UserId): ByteArray =
        ByteArrayOutputStream().let { output ->
            DataOutputStream(output).use { data ->
                data.write(AAD_DOMAIN)
                for (id in listOf(serverId.asString(), userId.asString())) {
                    val bytes = id.encodeToByteArray(throwOnInvalidSequence = true)
                    data.writeInt(bytes.size)
                    data.write(bytes)
                }
            }
            output.toByteArray()
        }

    // Do not propagate provider exception messages, malformed payloads or token text.
    private inline fun <T> protectedOperation(block: () -> T): T =
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            throw CredentialStorageException()
        }

    private companion object {
        const val PREFIX = "erkv-jellyfin-v1:"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        val AAD_DOMAIN = "eRKVISION/Jellyfin/access-token/v1".encodeToByteArray()
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val decoder = Base64.getUrlDecoder()
    }
}

internal class CredentialStorageException :
    IllegalStateException("Jellyfin credential storage unavailable or invalid")
