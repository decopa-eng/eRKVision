package dev.jdtech.jellyfin.settings.domain

import android.content.SharedPreferences
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.playback.model.QualityNetwork
import dev.jdtech.jellyfin.settings.domain.models.Preference
import javax.inject.Inject
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import timber.log.Timber

class AppPreferences @Inject constructor(val sharedPreferences: SharedPreferences) {
    // Server
    val currentServer = Preference<String?>("pref_current_server", null)
    // CE (#250): the session the API client starts with, a copy of what the database says for
    // [currentServer], metadata only. The access token is read from encrypted Room storage.
    val sessionServerId = Preference<String?>("pref_session_server_id", null)
    val sessionBaseUrl = Preference<String?>("pref_session_base_url", null)
    val sessionUserId = Preference<String?>("pref_session_user_id", null)
    // CE (#770): the server's stored type. A copy without it was saved before servers had a type,
    // when every server was a Jellyfin server.
    val sessionServerType = Preference<String?>("pref_session_server_type", null)

    // Language
    /** A language code, or [ORIGINAL_LANGUAGE] for the language each item was made in (#1215). */
    val preferredAudioLanguage = Preference<String?>("pref_audio_language", null)
    val preferredSubtitleLanguage = Preference<String?>("pref_subtitle_language", null)

    // Interface
    val theme = Preference("pref_theme", "system")
    val dynamicColors = Preference("pref_dynamic_colors", false)
    // CE (#1240): how large the posters on Home and in the library grids are, as
    // PosterSize.storedValue.
    val posterSize = Preference<String?>("pref_poster_size", "medium")
    val homeSuggestions = Preference<Boolean>("home_suggestions", true)
    val homeContinueWatching = Preference<Boolean>("home_continue_watching", true)
    val homeNextUp = Preference<Boolean>("home_next_up", true)
    // 0 is no limit. The web client's default is 365.
    val homeNextUpMaxDays = Preference("pref_home_next_up_max_days", 0)
    val homeLatest = Preference<Boolean>("home_latest", true)
    // CE (#608): Continue Watching and Next Up show the series' or movie's thumb (the wide art
    // with the title on it) unless this is on, like the web client's setting of the same name.
    // On the phone the header of the episode page follows it too (#630).
    val homeEpisodeImages = Preference("pref_home_episode_images", false)
    // CE (#622): in a landscape window on a tablet, the item page shows its backdrop at 16:9
    // beside the text instead of across the full width. Off by default; phone app only.
    val sideBackdrop = Preference("pref_side_backdrop", false)
    // CE (#138): the Android TV launcher's Watch Next row. Only the TV app shows and uses it.
    val tvWatchNext = Preference("pref_tv_watch_next", true)
    // CE (#140): Android TV screensaver.
    val tvScreensaverSource = Preference("pref_tv_screensaver_source", "random")
    val tvScreensaverInterval = Preference("pref_tv_screensaver_interval", "20")
    val tvScreensaverShowClock = Preference("pref_tv_screensaver_show_clock", true)
    // CE (#141): play a series' theme song on the TV show page. Only the TV app shows and uses it.
    val tvThemeMusic = Preference("pref_tv_theme_music", false)
    val displayCastAndCrew = Preference("pref_display_cast_and_crew", true)
    // CE (#332): which of the server's metadata the detail pages show.
    val detailCriticRating = Preference("pref_detail_critic_rating", true)
    val detailTagline = Preference("pref_detail_tagline", true)
    // CE (#510): the credits under the overview are off until asked for. The director and the
    // writers also need "Display cast and crew", which they were part of before.
    val detailCredits = Preference("pref_detail_credits", false)
    val detailStudios = Preference("pref_detail_studios", false)
    val detailAirSchedule = Preference("pref_detail_air_schedule", true)
    val detailWatchHistory = Preference("pref_detail_watch_history", true)
    val detailExternalLinks = Preference("pref_detail_external_links", true)
    val detailExtras = Preference("pref_detail_extras", true)
    val detailCollections = Preference("pref_detail_collections", true)
    val detailSimilar = Preference("pref_detail_similar", true)
    // CE (#331): scores from MDBList on the movie and show pages, with the user's own key. Off by
    // default; while off, nothing is ever sent to MDBList. The key is kept here like the session's
    // access token: app-private, and these preferences are left out of backups. The ratings service
    // reads both through ExternalRatingsSettings (core).
    val externalRatings = Preference("pref_external_ratings", false)
    val mdbListApiKey = Preference<String?>("pref_mdblist_api_key", null)
    // CE (#618): an unwatched episode's still, title and overview are hidden until held.
    val hideSpoilers = Preference("pref_hide_spoilers", false)
    // CE (#188): show the Favorites tab in the bottom navigation bar.
    val showFavoritesTab = Preference("pref_show_favorites_tab", true)
    // CE (#245): open on the user list when the server has more than one saved user.
    val askUserOnStart = Preference("pref_ask_user_on_start", false)

    // CE (#626): Cast, in builds that have it. 0 Mbps is no limit of the user's: the receiver's
    // device profile still has its own.
    val castEnabled = Preference("pref_cast_enabled", true)
    val castMaxBitrateMbps = Preference("pref_cast_max_bitrate_mbps", 0)
    // The receiver does not tell a sender which codecs it plays, so HEVC is sent as it is only to
    // the models known to play it, and to every receiver once the user says theirs does.
    val castReceiverHevc = Preference("pref_cast_receiver_hevc", false)

    // Player
    val playerBackend = Preference("pref_player_backend", "exoplayer")
    val playerBrightness = Preference("pref_player_brightness", -1.0f)
    val playerBackgroundAudio = Preference("pref_player_background_audio", false)

    // CE (#363): a wide window (tablet, unfolded foldable) plays in landscape, as up to v2.1.
    // Off: it follows the device (R6). See KeepPlayerLandscape for where it applies.
    val playerKeepLandscape = Preference("pref_player_keep_landscape", false)

    // CE (#1224): which buttons the phone player shows at the top right. All on by default.
    val playerButtonLock = Preference("pref_player_button_lock", true)
    val playerButtonPip = Preference("pref_player_button_pip", true)
    val playerButtonQuality = Preference("pref_player_button_quality", true)
    val playerButtonSpeed = Preference("pref_player_button_speed", true)
    val playerButtonSleepTimer = Preference("pref_player_button_sleep_timer", true)
    val playerButtonAudio = Preference("pref_player_button_audio", true)
    val playerButtonSubtitles = Preference("pref_player_button_subtitles", true)

    // Maximum streaming bitrate in bits per second; the server transcodes
    // anything above it. 0 means no cap (original quality). Set from the
    // player's quality selector.
    // CE (#837): this one is the cap on Wi-Fi and Ethernet (a network that is not metered), and
    // the TV app's only one. The phone app has its own for mobile data, see [maxBitrate].
    val playerMaxBitrate = Preference("pref_player_max_bitrate", 0)
    // CE (#837): the cap on mobile data (a metered network). Filled from [playerMaxBitrate] once,
    // by [migrateMaxBitratePerNetwork].
    val playerMaxBitrateMobile = Preference("pref_player_max_bitrate_mobile", 0)

    // Platform audio decoders that failed during playback on this device, see
    // AudioDecoderFallback. Not a user setting.
    val playerBrokenAudioDecoders =
        Preference("pref_player_broken_audio_decoders", emptySet<String>())

    // ExoPlayer direct-plays the Dolby Vision profiles the device's decoders and
    // display advertise. They can advertise DV and still give a bad picture, so
    // this can hand DV back to the server. mpv always direct-plays.
    val playerDirectPlayDolbyVision = Preference("pref_player_direct_play_dovi", true)

    // Player - mpv
    val playerMpv = Preference("pref_player_mpv", false)
    val playerMpvHwdec = Preference("pref_player_mpv_hwdec", "mediacodec")
    val playerMpvVo = Preference("pref_player_mpv_vo", "gpu-next")

    // CE divergence from upstream (issue #52 / upstream #1246): upstream defaults this to
    // "aaudio", which freezes the video pipeline after any flush (seek, audio-track switch,
    // next episode, surface recreation) while audio keeps playing. Every confirmed report so
    // far is a Samsung device, but upstream's own bisect concluded the fault is with the
    // aaudio output itself and reproduces it in mpv-android too, so do not narrow this to a
    // manufacturer check — see mpv-android/mpv-android#1283, still unfixed.
    // "audiotrack" is also what mpv's own autoprobe order picks on Android, and what
    // mpv-android uses. aaudio stays selectable for anyone who wants it.
    val playerMpvAo = Preference("pref_player_mpv_ao", Constants.MpvAudioOutput.AUDIOTRACK)

    // Player - gestures
    val playerGestures = Preference("pref_player_gestures", true)
    val playerGesturesVB = Preference("pref_player_gestures_vb", true)
    val playerGesturesZoom = Preference("pref_player_gestures_zoom", true)
    val playerGesturesSeek = Preference("pref_player_gestures_seek", true)
    val playerGesturesSeekTrickplay = Preference("pref_player_gestures_seek_trickplay", true)
    val playerGesturesHold = Preference("pref_player_gestures_hold", "chapter")
    val playerGesturesBrightnessRemember = Preference("pref_player_brightness_remember", false)
    val playerGesturesStartMaximized = Preference("pref_player_start_maximized", false)

    // Player - seeking
    val playerSeekBackInc = Preference("pref_player_seek_back_inc", 5_000L)
    val playerSeekForwardInc = Preference("pref_player_seek_forward_inc", 15_000L)
    val playerChapterMarkers = Preference("pref_player_chapter_markers", true)

    // CE (#126): TV remote. The steps are strings because TV settings only have selects.
    val playerTvSeekBackInc = Preference("pref_player_tv_seek_back_inc", "10000")
    val playerTvSeekForwardInc = Preference("pref_player_tv_seek_forward_inc", "30000")
    val playerTvOkPauses = Preference("pref_player_tv_ok_pauses", false)
    val playerTvMatchRefreshRate = Preference("pref_player_tv_match_refresh_rate", false)
    val playerTvMatchDisplayResolution = Preference("pref_player_tv_match_display_resolution", false)
    // CE (#1216): remote buttons for player actions, as Android key codes; 0 is not set. One
    // button does one action: saving a button clears it from the others (SettingsTree.save).
    val playerTvButtonNextAudio = Preference("pref_player_tv_button_next_audio", 0)
    val playerTvButtonNextSubtitle = Preference("pref_player_tv_button_next_subtitle", 0)
    val playerTvButtonToggleSubtitles = Preference("pref_player_tv_button_toggle_subtitles", 0)
    val playerTvButtonAudioMenu = Preference("pref_player_tv_button_audio_menu", 0)
    val playerTvButtonSubtitleMenu = Preference("pref_player_tv_button_subtitle_menu", 0)
    val playerTvButtons
        get() =
            listOf(
                playerTvButtonNextAudio,
                playerTvButtonNextSubtitle,
                playerTvButtonToggleSubtitles,
                playerTvButtonAudioMenu,
                playerTvButtonSubtitleMenu,
            )

    // Player - Media Segments
    //
    // CE (#271): the old global switches and type lists below are no longer in the settings UI.
    // migrateMediaSegmentActions reads them once to fill in the per-type actions.
    val playerMediaSegmentsSkipButton
        get() = Preference("pref_player_media_segments_skip_button", true)

    val playerMediaSegmentsSkipButtonType
        get() = Preference("pref_player_media_segments_skip_button_type", setOf("INTRO", "OUTRO"))

    val playerMediaSegmentsAutoSkip
        get() = Preference("pref_player_media_segments_auto_skip", false)

    val playerMediaSegmentsAutoSkipType
        get() = Preference("pref_player_media_segments_auto_skip_type", setOf("INTRO", "OUTRO"))

    /** How long the skip button shows after entering a segment, in seconds. Phone and TV. */
    val playerMediaSegmentsSkipButtonDuration
        get() = Preference("pref_player_media_segments_skip_button_duration", 5L)

    /** Auto-skip always, or only in picture-in-picture (phone). */
    val playerMediaSegmentsAutoSkipMode
        get() =
            Preference(
                "pref_player_media_segments_auto_skip_mode",
                Constants.PlayerMediaSegmentsAutoSkip.ALWAYS,
            )

    /** CE (#681): draw every media segment as a range of the seek bar. Phone, TV and Cast. */
    val playerMediaSegmentsOnSeekBar = Preference("pref_player_media_segments_on_seek_bar", true)

    val playerMediaSegmentsNextEpisodeThreshold
        get() = Preference("pref_player_media_segments_next_episode_threshold", 5_000L)

    // Player - "Are you still watching?" inactivity prompt.
    // 0 disables the corresponding axis. Either axis tripping fires the prompt.
    // CE: the prompt as a whole. Off by default; the thresholds below only count when it is on.
    val stillWatchingEnabled = Preference("pref_player_still_watching_enabled", false)
    val stillWatchingAfterEpisodes = Preference("pref_player_still_watching_after_episodes", 3)
    val stillWatchingAfterMinutes = Preference("pref_player_still_watching_after_minutes", 90)
    val stillWatchingPromptTimeoutSeconds =
        Preference("pref_player_still_watching_prompt_timeout_seconds", 30)

    // Player - "Play next episode automatically". "server" follows the Jellyfin user's
    // enableNextEpisodeAutoPlay; "on" / "off" override it (Constants.PlayerAutoPlayNext).
    val playerAutoPlayNext =
        Preference<String?>("pref_player_autoplay_next", Constants.PlayerAutoPlayNext.SERVER)

    // CE (#1222): the "Up next" card at the end of an episode. Off hides it; whether the next
    // episode starts at the end is still playerAutoPlayNext.
    val playerUpNextCard = Preference("pref_player_up_next_card", true)

    // Player - Media Segments per-type action (MediaSegmentsMigration.SKIP / ASK / IGNORE).
    // CE (#271): always set. Existing installs get their values from the old switches through
    // migrateMediaSegmentActions; the defaults are what a fresh install had before.
    val playerMediaSegmentsIntroAction
        get() = Preference("pref_player_media_segments_intro_action", MediaSegmentsMigration.ASK)

    val playerMediaSegmentsOutroAction
        get() = Preference("pref_player_media_segments_outro_action", MediaSegmentsMigration.ASK)

    val playerMediaSegmentsRecapAction
        get() = Preference("pref_player_media_segments_recap_action", MediaSegmentsMigration.IGNORE)

    val playerMediaSegmentsPreviewAction
        get() =
            Preference("pref_player_media_segments_preview_action", MediaSegmentsMigration.IGNORE)

    val playerMediaSegmentsCommercialAction
        get() =
            Preference(
                "pref_player_media_segments_commercial_action",
                MediaSegmentsMigration.IGNORE,
            )

    /** The per-type action preferences, keyed by segment type name (`INTRO`, `OUTRO`, ...). */
    val playerMediaSegmentsActions: Map<String, Preference<String>>
        get() =
            mapOf(
                MediaSegmentsMigration.INTRO to playerMediaSegmentsIntroAction,
                MediaSegmentsMigration.OUTRO to playerMediaSegmentsOutroAction,
                MediaSegmentsMigration.RECAP to playerMediaSegmentsRecapAction,
                MediaSegmentsMigration.PREVIEW to playerMediaSegmentsPreviewAction,
                MediaSegmentsMigration.COMMERCIAL to playerMediaSegmentsCommercialAction,
            )

    // Player - trickplay
    val playerTrickplay = Preference("pref_player_trickplay", true)

    // Player - PiP
    val playerPipGesture = Preference("pref_player_picture_in_picture_gesture", false)

    // Player - Subtitle styling
    // Colors are stored as 8-digit ARGB hex strings (e.g. "#FFFFFFFF") so we can keep the
    // existing primitive-only DataStore. Edge type / font family are short keys mapped to
    // CaptionStyleCompat constants and Android Typefaces respectively by the player wiring.
    val subtitleForegroundColor =
        Preference<String?>(
            "pref_subtitle_foreground_color",
            Constants.SubtitleStyle.DEFAULT_FG_COLOR,
        )
    val subtitleBackgroundColor =
        Preference<String?>(
            "pref_subtitle_background_color",
            Constants.SubtitleStyle.DEFAULT_BG_COLOR,
        )
    val subtitleEdgeColor =
        Preference<String?>("pref_subtitle_edge_color", Constants.SubtitleStyle.DEFAULT_EDGE_COLOR)
    val subtitleEdgeType =
        Preference<String?>("pref_subtitle_edge_type", Constants.SubtitleStyle.EDGE_OUTLINE)
    val subtitleFontFamily =
        Preference<String?>("pref_subtitle_font_family", Constants.SubtitleStyle.FONT_DEFAULT)
    val subtitleFontScale = Preference("pref_subtitle_font_scale", 100)
    // CE (#300): apply the style above to subtitles that bring their own (ASS/SSA), on both
    // backends. Off by default, so those tracks look the way their authors made them.
    val subtitleOverrideEmbeddedStyles = Preference("pref_subtitle_override_embedded_styles", false)

    // Downloads
    val downloadOverMobileData = Preference("pref_downloads_mobile_data", false)
    val downloadWhenRoaming = Preference("pref_downloads_roaming", false)
    val downloadStorageIndex = Preference<String?>("pref_downloads_storage_index", null)
    val maxConcurrentDownloads = Preference("pref_downloads_max_concurrent", 2)
    // CE (#1241): the quality every download starts at, or ask each time (VideoQualities).
    val downloadQuality = Preference("pref_downloads_quality", VideoQualities.ASK_FOR_DOWNLOAD)
    val smartDownloads = Preference("pref_downloads_smart", false)
    val smartDownloadsKeepReady = Preference("pref_downloads_smart_keep", 3)

    // Epoch ms at which Smart Downloads was turned on. It only removes downloads that were
    // watched after this moment; 0 means not recorded yet.
    val smartDownloadsSince = Preference("pref_downloads_smart_since", 0L)

    // When enabled, Dolby Vision files are downloaded as a device-compatible
    // (H.264) transcode so they play offline. Non-DV files stay original.
    val downloadTranscodeDolbyVision = Preference("pref_downloads_transcode_dovi", true)

    // Network
    val requestTimeout =
        Preference("pref_network_request_timeout", Constants.NETWORK_DEFAULT_REQUEST_TIMEOUT)
    val connectTimeout =
        Preference("pref_network_connect_timeout", Constants.NETWORK_DEFAULT_CONNECT_TIMEOUT)
    val socketTimeout =
        Preference("pref_network_socket_timeout", Constants.NETWORK_DEFAULT_SOCKET_TIMEOUT)

    // Library filter
    val filterWatched = Preference("pref_filter_watched", false)

    // Cache
    val imageCache = Preference("pref_image_cache", true)
    val imageCacheSize = Preference("pref_image_cache_size", 20)
    // CE (#254): on by default. A cold Home load fetched ~70 % fewer image bytes with it on
    // (1.4-1.7 MB vs 5.1-5.9 MB) at the same time to first poster; a slow server can turn it off.
    val imageDisplaySize = Preference("pref_image_display_size", true)
    // CE (#251): Home shows the rows of the last visit while the server answers.
    val homeCache = Preference("pref_home_cache", true)

    // Sorting
    val sortBy = Preference("pref_sort_by", "SortName")
    val sortOrder = Preference("pref_sort_order", "Ascending")

    // Permissions
    val localNetworkPermissionDecided = Preference("pref_permission_local_network_decided", false)

    // Migrations
    val mpvMigrated = Preference("mpv_migrated", false)

    val mpvAoAaudioMigrated = Preference("pref_player_mpv_ao_aaudio_migrated", false)

    val mediaSegmentActionsMigrated =
        Preference("pref_player_media_segments_actions_migrated", false)

    /**
     * CE (#281): the Offline Mode setting is gone, and nothing reads its value. It is removed so an
     * older build installed over this one does not start in Offline Mode either.
     */
    fun removeOfflineMode() {
        if (sharedPreferences.contains(OFFLINE_MODE_KEY)) {
            sharedPreferences.edit().remove(OFFLINE_MODE_KEY).apply()
        }
    }

    /**
     * CE (#271): one-shot move from the old global media segment switches (show skip button, auto
     * skip, and their type lists) to one stored action per segment type, so the settings show every
     * type's effective value. An action the user already picked per type is kept. See
     * [MediaSegmentsMigration.actions] for the mapping.
     */
    fun migrateMediaSegmentActions() {
        if (getValue(mediaSegmentActionsMigrated)) return
        val preferences = playerMediaSegmentsActions
        val explicit = preferences.mapValues { (_, preference) ->
            // Read without the default: an absent value is "never picked".
            try {
                sharedPreferences.getString(preference.backendName, null)
            } catch (_: ClassCastException) {
                null
            }
        }
        val actions =
            MediaSegmentsMigration.actions(
                explicit = explicit,
                autoSkip = getValue(playerMediaSegmentsAutoSkip),
                autoSkipTypes = getValue(playerMediaSegmentsAutoSkipType),
                skipButton = getValue(playerMediaSegmentsSkipButton),
                skipButtonTypes = getValue(playerMediaSegmentsSkipButtonType),
            )
        Timber.i("Migrating media segment settings to per-type actions: %s", actions)
        preferences.forEach { (type, preference) -> setValue(preference, actions.getValue(type)) }
        setValue(mediaSegmentActionsMigrated, true)
    }

    /**
     * One-shot move off the broken "aaudio" audio output (issue #52).
     *
     * Flipping [playerMpvAo]'s default is not enough on its own: the settings picker persists a
     * value on *any* tap, including on the row that is already selected, so everyone who merely
     * opened Audio output while troubleshooting the freeze has "aaudio" written to disk — which is
     * exactly the population that hit the bug. Rewrite that one value once.
     *
     * Guarded by [mpvAoAaudioMigrated] so a deliberate re-selection afterwards sticks; we correct
     * an accidental value, we don't keep overruling the user.
     */
    fun migrateMpvAudioOutput() {
        if (getValue(mpvAoAaudioMigrated)) return
        if (getValue(playerMpvAo) == Constants.MpvAudioOutput.AAUDIO) {
            Timber.i("Migrating mpv audio output off aaudio")
            setValue(playerMpvAo, Constants.MpvAudioOutput.AUDIOTRACK)
        }
        setValue(mpvAoAaudioMigrated, true)
    }

    /** CE (#837): the streaming cap the player uses on [network]. */
    fun maxBitrate(network: QualityNetwork): Preference<Int> =
        when (network) {
            QualityNetwork.WIFI -> playerMaxBitrate
            QualityNetwork.MOBILE -> playerMaxBitrateMobile
        }

    /**
     * CE (#837): the streaming quality used to be one value for every network. It stays the Wi-Fi
     * value, and becomes the mobile-data value too, once: only while that has never been stored, so
     * a later choice for mobile data is kept.
     */
    fun migrateMaxBitratePerNetwork() {
        if (sharedPreferences.contains(playerMaxBitrateMobile.backendName)) return
        val bitrate = getValue(playerMaxBitrate)
        Timber.i("Copying the streaming quality %d to mobile data", bitrate)
        setValue(playerMaxBitrateMobile, bitrate)
    }

    /**
     * CE (#902): the server [currentServer] names. The preference keeps the id's text exactly as
     * before; these read and write it as a [ServerId].
     */
    fun currentServerId(): ServerId? = getValue(currentServer)?.toServerId()

    /** [currentServerId] and every change of it. */
    fun observeCurrentServerId(): Flow<ServerId?> = observe(currentServer).map { it?.toServerId() }

    /**
     * Remove the obsolete plaintext token copy before restoring any authenticated session.
     * Commit synchronously: a failed cleanup must not be mistaken for durable removal.
     * No token is read, migrated from preferences, or written here.
     */
    fun removeLegacySessionAccessToken(): Boolean =
        !sharedPreferences.contains(LEGACY_SESSION_ACCESS_TOKEN) ||
            sharedPreferences.edit().remove(LEGACY_SESSION_ACCESS_TOKEN).commit()

    /** Makes [id] the current server, or none. */
    fun setCurrentServerId(id: ServerId?) = setValue(currentServer, id?.asString())

    inline fun <reified T> getValue(preference: Preference<T>): T {
        return try {
            @Suppress("UNCHECKED_CAST")
            when (preference.defaultValue) {
                is Boolean ->
                    sharedPreferences.getBoolean(preference.backendName, preference.defaultValue)
                        as T
                is Int ->
                    sharedPreferences.getInt(preference.backendName, preference.defaultValue) as T
                is Long ->
                    sharedPreferences.getLong(preference.backendName, preference.defaultValue) as T
                is Float ->
                    sharedPreferences.getFloat(preference.backendName, preference.defaultValue) as T
                is String? ->
                    sharedPreferences.getString(preference.backendName, preference.defaultValue)
                        as T
                is Set<*> ->
                    sharedPreferences.getStringSet(
                        preference.backendName,
                        preference.defaultValue as Set<String>,
                    ) as T
                else -> preference.defaultValue
            }
        } catch (_: Exception) {
            Timber.w(
                "Failed to load ${preference.backendName} preference. Resetting to default value...",
            )
            setValue(preference, preference.defaultValue)
            preference.defaultValue
        }
    }

    /** Emits the current value of [preference] and then emits a new value every time it changes. */
    inline fun <reified T> observe(preference: Preference<T>): Flow<T> = callbackFlow {
        trySend(getValue(preference))

        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
            if (changedKey == preference.backendName) {
                trySend(getValue(preference))
            }
        }
        sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    inline fun <reified T> setValue(preference: Preference<T>, value: T) {
        val editor = sharedPreferences.edit()
        @Suppress("UNCHECKED_CAST")
        when (preference.defaultValue) {
            is Boolean -> editor.putBoolean(preference.backendName, value as Boolean)
            is Int -> editor.putInt(preference.backendName, value as Int)
            is Long -> editor.putLong(preference.backendName, value as Long)
            is Float -> editor.putFloat(preference.backendName, value as Float)
            is String? -> editor.putString(preference.backendName, value as String?)
            is Set<*> -> editor.putStringSet(preference.backendName, value as Set<String>)
            else ->
                throw IllegalArgumentException(
                    "Unsupported preference type: ${preference.defaultValue}",
                )
        }
        editor.apply()
    }

    companion object {
        /** The key the Offline Mode setting was stored under, see [removeOfflineMode]. */
        private const val OFFLINE_MODE_KEY = "pref_offline_mode"
        private const val LEGACY_SESSION_ACCESS_TOKEN = "pref_session_access_token"

        /**
         * CE (#1215): [preferredAudioLanguage] for the language each item was made in. The value
         * Jellyfin's own setting uses; no language code looks like it.
         */
        const val ORIGINAL_LANGUAGE = "OriginalLanguage"
    }
}
