package dev.jdtech.jellyfin.database

import javax.crypto.SecretKey

/** The composition root supplies platform key operations; Room owns database admission. */
class StoredCredentialKeyAccess(
    val requireExisting: () -> SecretKey,
    val provisionForEmptyOrLegacyDatabase: () -> SecretKey,
)
