package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class StoredTokenCipherTest {
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val cipher = StoredTokenCipher { key }

    @Test
    fun `nullable tokens are preserved without touching key storage`() {
        val unavailable = StoredTokenCipher { error("must not request a key") }
        assertNull(unavailable.encrypt("server".toServerId(), "user".toUserId(), null))
        assertNull(unavailable.decrypt("server".toServerId(), "user".toUserId(), null))
    }

    @Test
    fun `round trip preserves empty legacy unicode and envelope shaped plaintext`() {
        for (token in listOf("", "synthetic-token", "İstanbul şğü", "erkv-jellyfin-v1:legacy")) {
            val encrypted = assertNotNull(cipher.encrypt("server".toServerId(), "user".toUserId(), token))
            assertTrue(encrypted.startsWith("erkv-jellyfin-v1:"))
            assertNotEquals(token, encrypted)
            assertEquals(token, StoredTokenCipher { key }.decrypt("server".toServerId(), "user".toUserId(), encrypted))
        }
    }

    @Test
    fun `repeated encryption generates different IVs and both envelopes decrypt`() {
        val first = assertNotNull(cipher.encrypt("server".toServerId(), "user".toUserId(), "synthetic-token"))
        val second = assertNotNull(cipher.encrypt("server".toServerId(), "user".toUserId(), "synthetic-token"))
        val decode = Base64.getUrlDecoder()
        val iv1 = decode.decode(first.substringAfter(':')).copyOfRange(0, 12)
        val iv2 = decode.decode(second.substringAfter(':')).copyOfRange(0, 12)
        assertFalse(iv1.contentEquals(iv2))
        assertEquals("synthetic-token", cipher.decrypt("server".toServerId(), "user".toUserId(), first))
        assertEquals("synthetic-token", cipher.decrypt("server".toServerId(), "user".toUserId(), second))
    }

    @Test
    fun `envelopes cannot be moved between users servers or ambiguous identity pairs`() {
        val encrypted = cipher.encrypt("ab".toServerId(), "c".toUserId(), "synthetic-token")
        for ((server, user) in listOf("ab" to "d", "a" to "bc", "other" to "c")) {
            assertFailsWith<CredentialStorageException> {
                cipher.decrypt(server.toServerId(), user.toUserId(), encrypted)
            }
        }
        assertEquals("synthetic-token", cipher.decrypt("ab".toServerId(), "c".toUserId(), encrypted))
    }

    @Test
    fun `tampering wrong key and invalid encodings fail without plaintext fallback`() {
        val encrypted = assertNotNull(cipher.encrypt("server".toServerId(), "user".toUserId(), "synthetic-token"))
        val payload = Base64.getUrlDecoder().decode(encrypted.substringAfter(':'))
        for (index in listOf(0, 12, payload.lastIndex)) {
            val mutated = payload.copyOf().apply { this[index] = (this[index].toInt() xor 1).toByte() }
            val envelope = "erkv-jellyfin-v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(mutated)
            assertFailsWith<CredentialStorageException> { cipher.decrypt("server".toServerId(), "user".toUserId(), envelope) }
        }
        for (invalid in listOf("synthetic-token", "erkv-jellyfin-v2:abc", "erkv-jellyfin-v1:", encrypted + "=", "erkv-jellyfin-v1:???")) {
            assertFailsWith<CredentialStorageException> { cipher.decrypt("server".toServerId(), "user".toUserId(), invalid) }
        }
        val other = StoredTokenCipher { SecretKeySpec(ByteArray(32) { 99.toByte() }, "AES") }
        assertFailsWith<CredentialStorageException> { other.decrypt("server".toServerId(), "user".toUserId(), encrypted) }
    }

    @Test
    fun `missing key fails closed and provider details do not escape`() {
        val encrypted = cipher.encrypt("server".toServerId(), "user".toUserId(), "synthetic-token")
        val missing = StoredTokenCipher { error("provider detail synthetic-secret") }
        val write = assertFailsWith<CredentialStorageException> {
            missing.encrypt("server".toServerId(), "user".toUserId(), "synthetic-token")
        }
        val read = assertFailsWith<CredentialStorageException> {
            missing.decrypt("server".toServerId(), "user".toUserId(), encrypted)
        }
        for (error in listOf(write, read)) {
            assertEquals("Jellyfin credential storage unavailable or invalid", error.message)
            assertNull(error.cause)
        }
    }
}
