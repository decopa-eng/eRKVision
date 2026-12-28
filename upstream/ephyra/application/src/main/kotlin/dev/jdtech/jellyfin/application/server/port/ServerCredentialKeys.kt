package dev.jdtech.jellyfin.application.server.port

import javax.crypto.SecretKey

/** Platform-owned key handle. Only the composition root connects this to credential storage.
 * Provisioning requires explicit fresh/legacy database admission; normal lookup never creates a key.
 */
interface ServerCredentialKeys {
    fun requireExisting(): SecretKey
    fun provisionForEmptyOrLegacyDatabase(): SecretKey
}
