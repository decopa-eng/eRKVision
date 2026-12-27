package dev.jdtech.jellyfin.application.profiles.port

/** Device-local PIN attempt budget, never part of a household backup or peer payload.
 * A missing record is zero. Storage errors must throw, not reset the budget.
 * Calls are serialized by the app-scoped profile service; no multi-process contract.
 */
interface ProfilePinAttemptStore {
    suspend fun read(profileId: String): Int
    /** Durably replace the count (0..5); zero clears the record. */
    suspend fun write(profileId: String, count: Int)
}
