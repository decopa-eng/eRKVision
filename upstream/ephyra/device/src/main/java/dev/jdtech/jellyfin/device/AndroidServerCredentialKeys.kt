package dev.jdtech.jellyfin.device

import dev.jdtech.jellyfin.application.server.port.ServerCredentialKeys
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Dedicated, non-exportable AndroidKeyStore key. Reads never generate a replacement.
 * Provisioning must only be called by a verified empty/legacy database admission path.
 * This class does not itself decide whether the database is eligible.
 */
internal class AndroidServerCredentialKeys : ServerCredentialKeys {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun requireExisting(): SecretKey = synchronized(lock) {
        protectedOperation {
            store().getKey(ALIAS, null) as? SecretKey ?: throw IllegalStateException("Server credential key unavailable")
        }
    }

    override fun provisionForEmptyOrLegacyDatabase(): SecretKey = synchronized(lock) {
        protectedOperation {
            val ks = store()
            if (ks.containsAlias(ALIAS)) {
                ks.getKey(ALIAS, null) as? SecretKey ?: throw IllegalStateException("Server credential key unavailable")
            } else {
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                    init(
                        KeyGenParameterSpec.Builder(
                            ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                            .setKeySize(256)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setRandomizedEncryptionRequired(true)
                            .build(),
                    )
                }.generateKey()
            }
        }
    }

    private inline fun <T> protectedOperation(block: () -> T): T =
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            throw IllegalStateException("Server credential key unavailable")
        }

    private companion object {
        val lock = Any()
        const val ALIAS = "erkvision.jellyfin.access-token.v1"
    }
}
