package dev.jdtech.jellyfin.device

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.jdtech.jellyfin.application.ratings.port.RatingsCredentialStore
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * One ordinary-process singleton owns this preference. The encrypted envelope and removal of
 * the old plaintext key are committed in the same preference transaction. A failed commit
 * poisons this instance because Android may already have changed its in-memory preference map.
 * A restart re-admits durable state. No legacy fallback if an encrypted record exists.
 */
internal class AndroidRatingsCredentialStore(
    private val preferences: SharedPreferences,
) : RatingsCredentialStore {
    private var admitted = false
    private var cached: String? = null
    private var persistenceFailed = false

    @Synchronized
    override fun read(): String? = guarded {
        check(!persistenceFailed)
        if (!admitted) {
            val encrypted = preferences.getString(ENVELOPE, null)
            if (preferences.contains(ENVELOPE)) {
                val value = decrypt(checkNotNull(encrypted))
                if (preferences.contains(LEGACY)) persist(encrypted)
                cached = value
            } else {
                val legacy = preferences.getString(LEGACY, null)
                if (legacy != null) {
                    val envelope = encrypt(legacy, provision())
                    persist(envelope)
                    cached = legacy
                } else if (preferences.contains(LEGACY)) {
                    persist(null)
                }
            }
            admitted = true
        }
        cached
    }

    @Synchronized
    override fun replace(value: String?): Unit = guarded {
        check(!persistenceFailed)
        if (value == null) {
            // Explicit removal is allowed even after an unreadable encrypted record.
            if (preferences.contains(ENVELOPE) || preferences.contains(LEGACY)) persist(null)
        } else {
            val previous = read()
            if (value == previous) return@guarded
            persist(encrypt(value, provision()))
        }
        cached = value
        admitted = true
    }

    private fun persist(envelope: String?) {
        try {
            check(preferences.edit().remove(LEGACY).putString(ENVELOPE, envelope).commit())
        } catch (_: Exception) {
            persistenceFailed = true
            cached = null
            throw IllegalStateException("Ratings credential persistence unavailable")
        }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun existing(): SecretKey =
        keyStore().getKey(ALIAS, null) as? SecretKey ?: error("Ratings credential key unavailable")

    private fun provision(): SecretKey {
        val keys = keyStore()
        if (keys.containsAlias(ALIAS)) return existing()
        // The caller may provision only without an admitted encrypted record.
        check(!preferences.contains(ENVELOPE))
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    private fun encrypt(value: String, key: SecretKey): String {
        val plain = value.encodeToByteArray(throwOnInvalidSequence = true)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            check(cipher.iv.size == 12)
            cipher.updateAAD(AAD)
            return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(cipher.iv + cipher.doFinal(plain))
        } finally { plain.fill(0) }
    }

    private fun decrypt(envelope: String): String {
        check(envelope.startsWith("v1:"))
        val payload = Base64.getUrlDecoder().decode(envelope.substring(3))
        check(payload.size >= 28)
        check(Base64.getUrlEncoder().withoutPadding().encodeToString(payload) == envelope.substring(3))
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, existing(), GCMParameterSpec(128, payload.copyOfRange(0, 12)))
        cipher.updateAAD(AAD)
        val plain = cipher.doFinal(payload, 12, payload.size - 12)
        try { return plain.decodeToString(throwOnInvalidSequence = true) }
        finally { plain.fill(0) }
    }

    private inline fun <T> guarded(block: () -> T): T =
        try { block() } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            throw IllegalStateException("Ratings credential storage unavailable or invalid")
        }

    private companion object {
        const val LEGACY = "pref_mdblist_api_key"
        const val ENVELOPE = "pref_mdblist_api_key_encrypted_v1"
        const val ALIAS = "erkvision.ratings.api-key.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val AAD = "eRKVISION/ratings/api-key/v1".encodeToByteArray()
    }
}
