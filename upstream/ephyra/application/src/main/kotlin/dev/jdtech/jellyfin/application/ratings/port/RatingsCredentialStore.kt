package dev.jdtech.jellyfin.application.ratings.port

/** Device-local ratings credential. Storage errors must never return an unverified key.
 * Operations may perform disk or platform key I/O on first access or explicit replacement.
 */
interface RatingsCredentialStore {
    fun read(): String?
    /** Null is an explicit removal. Failed persistence is reported, never silently accepted. */
    fun replace(value: String?)
}
