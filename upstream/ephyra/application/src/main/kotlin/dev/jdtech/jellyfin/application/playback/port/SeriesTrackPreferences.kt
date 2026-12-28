package dev.jdtech.jellyfin.application.playback.port

import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.playback.model.SeriesTrackPreference

/**
 * #967: the audio and subtitle tracks the user picked by hand in a series (CE, #580). One of the
 * roles the repository was split into; kept in Room, per user.
 */
interface SeriesTrackPreferences {
    /** CE (#580): the calling user's picks in [seriesId], one per track type.
     * If the account changes during the read, no new account's rows are returned.
     */
    suspend fun getSeriesTrackPreferences(seriesId: ItemId): List<SeriesTrackPreference>

    /**
     * Remembers [preference] for its user, series and track type, replacing the one before.
     * The preference owner must match the current authenticated user; a stale or mismatched
     * owner is rejected rather than silently rewritten to another user's ID.
     */
    suspend fun saveSeriesTrackPreference(preference: SeriesTrackPreference)
}
