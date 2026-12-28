package dev.jdtech.jellyfin.player.local.engine.mpv

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import dev.jdtech.jellyfin.player.local.mapping.trackName
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

/**
 * Unit tests for [MpvSubtitleFiles] and the track list [MPVPlayer] makes with it: mpv fetches a
 * subtitle file when it is wanted, the dialog lists every file the server offers, and a file that
 * comes late shows without a new pick (#711).
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class MpvSubtitleFilesTest {

    private val server = "http://server/Videos/1/1/Subtitles"

    /** As the server offers the test server's Big Subs Movie during a transcode. */
    private val pgs =
        MpvSubtitleFiles.SubtitleFile(
            url = "$server/2/0/Stream.pgssub?ApiKey=k",
            title = "",
            language = "eng",
            mimeType = MimeTypes.APPLICATION_PGS,
            forced = false,
            default = true,
        )
    private val srt =
        MpvSubtitleFiles.SubtitleFile(
            url = "$server/3/0/Stream.srt?ApiKey=k",
            title = "",
            language = "nld",
            mimeType = MimeTypes.APPLICATION_SUBRIP,
            forced = false,
            default = false,
        )

    private val video = """{"id":1,"type":"video","selected":true,"codec":"h264"}"""
    private val audio = """{"id":1,"type":"audio","selected":true,"codec":"aac"}"""

    private fun files(vararg files: MpvSubtitleFiles.SubtitleFile, language: String? = null) =
        MpvSubtitleFiles().apply { reset(files.toList(), language) }

    /** mpv's track list with the stream and the given subtitle tracks. */
    private fun trackList(vararg subtitles: String) =
        "[" + (listOf(video, audio) + subtitles).joinToString(",") + "]"

    private fun subtitle(id: Int, path: String, lang: String, codec: String, selected: Boolean) =
        """{"id":$id,"type":"sub","selected":$selected,"external-filename":"$path",""" +
            """"lang":"$lang","codec":"$codec","external":true}"""

    private fun mpvTracks(json: String) =
        org.json.JSONArray(json).let { array ->
            (0 until array.length()).map {
                val track = array.getJSONObject(it)
                MpvSubtitleFiles.MpvTrack(
                    id = track.optInt("id").toString(),
                    type = track.optString("type"),
                    externalFilename =
                        track.optString("external-filename").takeIf {
                            track.has("external-filename")
                        },
                    selected = track.optBoolean("selected"),
                )
            }
        }

    @Test
    fun `only the file mpv would pick by default is fetched at the start`() {
        val files = files(pgs, srt)

        assertEquals(listOf(pgs.url), files.toFetch(), "not every file, as before #711")
    }

    @Test
    fun `nothing is fetched at the start when no file would be picked`() {
        val files = files(srt)

        assertEquals(emptyList(), files.toFetch(), "subtitles off: no request")
    }

    @Test
    fun `the default file follows mpv's rules as far as the files go`() {
        val forced = srt.copy(url = "forced", forced = true)

        assertEquals(1, MpvSubtitleFiles.defaultSubtitleFile(listOf(pgs, srt), "nl"), "slang")
        assertEquals(
            1,
            MpvSubtitleFiles.defaultSubtitleFile(listOf(pgs, forced), null, audioLanguage = "nl"),
            "forced, in the audio's language",
        )
        assertEquals(0, MpvSubtitleFiles.defaultSubtitleFile(listOf(pgs, srt), "de"), "default")
        assertNull(MpvSubtitleFiles.defaultSubtitleFile(listOf(srt), null), "none")
    }

    @Test
    fun `regional Turkish preference finds the matching server file before an English default`() {
        val turkish = srt.copy(language = "tur", url = "$server/turkish.srt")
        val candidates = listOf(pgs, turkish)
        for (language in listOf("tr", "tur", "tr-TR", "tr_TR")) {
            assertEquals(1, MpvSubtitleFiles.defaultSubtitleFile(candidates, language), language)
            val files = MpvSubtitleFiles().apply { reset(candidates, language) }
            assertEquals(listOf(turkish.url), files.toFetch(), language)
            files.select("no")
            assertEquals(emptyList(), files.toFetch())
        }
    }

    @Test
    fun `forced Turkish matches regional audio but undetermined language does not match`() {
        val turkish = srt.copy(language = "tur", forced = true)
        val unknown = srt.copy(language = "und", forced = true, url = "unknown")
        assertEquals(1, MpvSubtitleFiles.defaultSubtitleFile(listOf(unknown, turkish), null, "tr-TR"))
        assertNull(MpvSubtitleFiles.defaultSubtitleFile(listOf(unknown), "und", "und"))
        assertNull(MpvSubtitleFiles.defaultSubtitleFile(listOf(turkish), null, "en-US"))
    }

    // #1134. No parentheses in the name: Robolectric 4.19-beta-1's engine selects a Jupiter test by
    // its unique id, and a method name with "(" fails the discovery of the whole module.
    @Test
    fun `a forced file in another language than the audio is not picked`() {
        // Tracks Movie during a transcode: English audio, the stream's forced Dutch track as a
        // file, nothing marked default.
        val forcedDutch = srt.copy(url = "$server/4/0/Stream.srt?ApiKey=k", forced = true)
        val english = srt.copy(url = "$server/5/0/Stream.srt?ApiKey=k", language = "eng")

        assertNull(
            MpvSubtitleFiles.defaultSubtitleFile(listOf(english, forcedDutch), null, "eng"),
            "English audio",
        )
        assertNull(
            MpvSubtitleFiles.defaultSubtitleFile(listOf(english, forcedDutch), null, null),
            "audio language unknown",
        )
        val files =
            MpvSubtitleFiles().apply {
                reset(listOf(english, forcedDutch), null, audioLanguage = "eng")
            }
        assertEquals(emptyList(), files.toFetch(), "nothing fetched, nothing shown")
        files.reset(listOf(english, forcedDutch), null, audioLanguage = "nld")
        assertEquals(listOf(forcedDutch.url), files.toFetch(), "Dutch audio: the forced file")
    }

    @Test
    fun `the dialog lists every file while mpv has none of them`() {
        val files = files(pgs, srt)

        val tracks = MPVPlayer.getTracks(trackList(), files)
        val names =
            tracks.groups
                .filter { it.type == C.TRACK_TYPE_TEXT }
                .map { trackName(it.mediaTrackGroup.getFormat(0), "Forced", Locale.ENGLISH) }

        assertEquals(listOf("English · PGS", "Dutch · SRT"), names, "as the server offers them")
    }

    @Test
    fun `a file keeps its name and id once mpv has it`() {
        val files = files(pgs, srt)
        files.downloaded(pgs.url, "/cache/0-Stream.pgssub")
        val before =
            MPVPlayer.getTracks(trackList(), files).groups.first { it.type == C.TRACK_TYPE_TEXT }

        val json =
            trackList(subtitle(1, "/cache/0-Stream.pgssub", "eng", "hdmv_pgs_subtitle", true))
        files.onTrackList(mpvTracks(json))
        val groups = MPVPlayer.getTracks(json, files).groups.filter { it.type == C.TRACK_TYPE_TEXT }

        assertEquals(2, groups.size, "both files, once each")
        val after = groups[0].mediaTrackGroup.getFormat(0)
        assertEquals("file:0", after.id, "the same id: a pick holds")
        assertEquals(
            "English · PGS",
            trackName(after, "Forced", Locale.ENGLISH),
            "the same name as before mpv had it",
        )
        assertEquals("file:0", before.mediaTrackGroup.getFormat(0).id, "the id before")
    }

    @Test
    fun `the default file shows when mpv has it, while it is listed as coming`() {
        val files = files(pgs, srt)
        assertTrue(files.isWaitingFor(0), "listed as selected while it comes")
        files.downloaded(pgs.url, "/cache/0-Stream.pgssub")

        val show =
            files.onTrackList(
                mpvTracks(trackList(subtitle(1, "/cache/0-Stream.pgssub", "eng", "pgs", false))),
            )

        assertEquals("1", show, "shown without a pick")
    }

    @Test
    fun `the default file does not replace a track mpv shows`() {
        val files = files(pgs)
        files.downloaded(pgs.url, "/cache/0-Stream.pgssub")
        val embedded = """{"id":1,"type":"sub","selected":true,"codec":"subrip"}"""

        val show =
            files.onTrackList(
                mpvTracks(
                    trackList(embedded, subtitle(2, "/cache/0-Stream.pgssub", "eng", "pgs", false)),
                ),
            )

        assertNull(show, "mpv's own choice stays")
    }

    @Test
    fun `a picked file is fetched, listed as picked, and shown once mpv has it`() {
        val files = files(pgs, srt)

        assertEquals("no", files.select(files.id(1)), "nothing shows while it comes")
        assertEquals(listOf(srt.url), files.toFetch(), "the picked file is fetched")
        assertTrue(files.isWaitingFor(1), "the dialog shows the pick")
        assertFalse(files.isWaitingFor(0), "not the default one")
        files.downloadStarted(srt.url)
        files.downloaded(srt.url, "/cache/1-Stream.srt")

        val show =
            files.onTrackList(
                mpvTracks(trackList(subtitle(1, "/cache/1-Stream.srt", "nld", "subrip", false))),
            )

        assertEquals("1", show, "shown without picking it again")
    }

    @Test
    fun `None during the wait keeps the file from showing when it comes`() {
        val files = files(pgs, srt)

        assertEquals("no", files.select("no"), "off")
        files.downloaded(pgs.url, "/cache/0-Stream.pgssub")
        val show =
            files.onTrackList(
                mpvTracks(trackList(subtitle(1, "/cache/0-Stream.pgssub", "eng", "pgs", false))),
            )

        assertNull(show, "stays off")
        assertFalse(files.isWaitingFor(0), "listed as off")
        assertEquals(emptyList(), files.toFetch(), "and nothing is fetched")
    }

    @Test
    fun `a file mpv has is selected by its mpv id`() {
        val files = files(pgs, srt)
        files.downloaded(srt.url, "/cache/1-Stream.srt")
        files.onTrackList(
            mpvTracks(trackList(subtitle(4, "/cache/1-Stream.srt", "nld", "subrip", false))),
        )

        assertEquals("4", files.select(files.id(1)), "mpv's id for it")
        assertEquals("2", files.select("2"), "a track of the stream as it is")
    }

    @Test
    fun `a failed download is tried again while it is wanted, then waits for a new pick`() {
        val files = files(pgs, srt)
        files.downloadStarted(pgs.url)

        val retries =
            (1..MpvSubtitleFiles.MAX_AUTOMATIC_RETRIES).map { files.downloadFailed(pgs.url) }

        assertEquals(MpvSubtitleFiles.MAX_AUTOMATIC_RETRIES - 1, retries.count { it }, "retries")
        assertFalse(files.isWaitingFor(0), "no longer listed as coming")
        assertEquals(emptyList(), files.toFetch(), "a later fetch event must respect the limit")
        files.select("auto")
        assertEquals(emptyList(), files.toFetch(), "automatic selection must not restart exhausted retries")
        files.select(files.id(0))
        assertEquals(listOf(pgs.url), files.toFetch(), "picking it again fetches it again")
    }

    @Test
    fun `a file that is no longer wanted is not tried again`() {
        val files = files(pgs, srt)
        files.downloadStarted(pgs.url)
        files.select(files.id(1))

        assertFalse(files.downloadFailed(pgs.url), "the default one, after another pick")
    }

    @Test
    fun `a file goes to mpv once, after it is there`() {
        val files = files(pgs, srt)
        assertEquals(emptyList(), files.takeToAdd(), "nothing is there yet")

        files.downloaded(pgs.url, "/cache/0-Stream.pgssub")

        assertEquals(listOf(0 to "/cache/0-Stream.pgssub"), files.takeToAdd(), "the download")
        assertEquals(emptyList(), files.takeToAdd(), "once")
    }

    @Test
    fun `the local files of a downloaded item go to mpv as they are`() {
        val local = srt.copy(url = "/storage/item/subtitle.srt")
        val files = files(local)

        assertEquals(emptyList(), files.toFetch(), "nothing to download")
        assertEquals(listOf(0 to local.url), files.takeToAdd(), "the path itself")
    }

    @Test
    fun `a file from the device is added to the item that plays, after its files, once`() {
        val files = files(pgs, srt)
        files.takeToAdd()
        val device =
            srt.copy(url = "/cache/device-subtitles/0123456789abcdef~.srt", title = "Movie.srt")

        assertEquals(2, files.add(device), "after the item's files")
        assertEquals(2, files.add(device), "not twice")
        assertEquals(listOf(pgs, srt, device), files.files)
        assertEquals(listOf(2 to device.url), files.takeToAdd(), "to mpv as it is, at once")

        // Picked before mpv lists it, shown once it does (#853).
        assertEquals("no", files.select(files.id(2)))
        val show =
            files.onTrackList(mpvTracks(trackList(subtitle(5, device.url, "", "subrip", false))))
        assertEquals("5", show)
    }

    @Test
    fun `the state keeps a URL's download across a reset to an item that has the same URL`() {
        // A quality switch or a reload after an error loads the same item again.
        val files = files(pgs, srt)
        files.downloadStarted(pgs.url)
        files.reset(listOf(pgs), null)

        files.downloaded(pgs.url, "/cache/0-Stream.pgssub")

        assertTrue(files.isFileOfItem(pgs.url), "the player keeps a download of this item's")
        assertEquals(listOf(0 to "/cache/0-Stream.pgssub"), files.takeToAdd(), "the same URL")
        assertEquals(emptyList(), files.dropOtherDownloads(), "and does not delete it")
    }

    @Test
    fun `the next item drops the downloads of the one before`() {
        val local = srt.copy(url = "/storage/item/subtitle.srt")
        val files = files(pgs, srt, local)
        files.downloaded(pgs.url, "/cache/0-Stream.pgssub")
        files.downloaded(srt.url, "/cache/1-Stream.srt")
        val next = srt.copy(url = "$server/9/0/Stream.srt?ApiKey=k")

        files.reset(listOf(next), null)

        assertFalse(files.isFileOfItem(pgs.url), "a late download of it is not kept")
        assertEquals(
            setOf("/cache/0-Stream.pgssub", "/cache/1-Stream.srt"),
            files.dropOtherDownloads().toSet(),
            "both go",
        )
        assertEquals(emptyList(), files.dropOtherDownloads(), "once")
        files.reset(listOf(local), null)
        assertEquals(emptyList(), files.toFetch(), "local file is not a download")
        assertEquals(listOf(0 to local.url), files.takeToAdd(), "local source stays usable")
    }

    @Test
    fun `retry budget survives same URL reload but is retired when the item leaves`() {
        val files = files(pgs, srt)
        files.downloadStarted(pgs.url)
        assertFalse(files.downloadFailed(pgs.url, retriable = false))

        files.reset(listOf(pgs), null)
        assertEquals(emptyList(), files.dropOtherDownloads())
        assertEquals(emptyList(), files.toFetch(), "same URL reload preserves terminal failure")
        assertFalse(files.isWaitingFor(0))

        files.reset(listOf(srt), null)
        files.dropOtherDownloads()
        files.reset(listOf(pgs), null)
        files.dropOtherDownloads()
        assertEquals(listOf(pgs.url), files.toFetch(), "returning after another item can fetch afresh")
        assertTrue(files.isWaitingFor(0))
    }

    @Test
    fun `late failure from departed item cannot poison its next visit`() {
        val files = files(pgs)
        files.downloadStarted(pgs.url)

        files.reset(listOf(srt), null)
        files.dropOtherDownloads()
        assertFalse(files.downloadFailed(pgs.url, retriable = false), "retired URL")
        files.reset(listOf(pgs), null)
        files.dropOtherDownloads()

        assertEquals(listOf(pgs.url), files.toFetch(), "late failure did not resurrect old budget")
        assertTrue(files.isWaitingFor(0))
    }

    @Test
    fun `with subtitles off nothing is fetched or shown until a file is picked`() {
        val files = MpvSubtitleFiles().apply { reset(listOf(pgs, srt), null, textOff = true) }

        assertEquals(emptyList(), files.toFetch(), "not the default file")
        assertFalse(files.isWaitingFor(0), "and it is not listed as coming")
        files.downloaded(pgs.url, "/cache/0-Stream.pgssub")
        val show =
            files.onTrackList(
                mpvTracks(trackList(subtitle(1, "/cache/0-Stream.pgssub", "eng", "pgs", false))),
            )
        assertNull(show, "a file that arrives anyway stays off")
        files.select(files.id(1))
        assertEquals(listOf(srt.url), files.toFetch(), "a pick fetches")
    }

    @Test
    fun `a file the server turns down is not tried again by itself`() {
        val files = files(pgs, srt)
        files.downloadStarted(pgs.url)

        assertFalse(files.downloadFailed(pgs.url, retriable = false), "a 4xx: no retry")
        assertFalse(files.isWaitingFor(0), "no longer listed as coming")
        assertEquals(emptyList(), files.toFetch(), "subsequent automatic events do not retry a 4xx")
        files.select(files.id(0))
        assertEquals(listOf(pgs.url), files.toFetch(), "picking it again fetches it again")
    }

    @Test
    fun `a failed manual pick stops waiting until an explicit retry`() {
        val files = files(pgs, srt)
        assertEquals("no", files.select(files.id(1)))
        assertTrue(files.isWaitingFor(1))
        fun selectedInProjection() = MPVPlayer.getTracks(trackList(), files).groups
            .first { it.mediaTrackGroup.getFormat(0).id == files.id(1) }.isSelected
        assertTrue(selectedInProjection(), "published track projection initially selected")
        files.downloadStarted(srt.url)
        assertFalse(files.downloadFailed(srt.url, retriable = false))
        assertFalse(files.isWaitingFor(1), "failed manual selection is not pending")
        assertFalse(selectedInProjection(), "failed file is not selected in the track projection")
        assertEquals(emptyList(), files.toFetch())
        // Unrelated selection updates must not re-admit the failed request.
        files.select("auto")
        assertEquals(listOf(pgs.url), files.toFetch(), "other default remains eligible")
        assertEquals("no", files.select(files.id(1)))
        assertTrue(files.isWaitingFor(1))
        assertTrue(selectedInProjection(), "explicit retry restores the pending selection")
        assertEquals(listOf(srt.url), files.toFetch())
        files.downloadStarted(srt.url)
        files.downloaded(srt.url, "/cache/retry.srt")
        val selected = files.onTrackList(
            mpvTracks(trackList(subtitle(9, "/cache/retry.srt", "nld", "subrip", false))),
        )
        assertEquals("9", selected, "successful explicit retry shows the requested file")
        assertFalse(files.isWaitingFor(1))
    }

    @Test
    fun `a canceled download is fetched again when wanted, and does not count as a failure`() {
        val files = files(pgs, srt)
        files.downloadStarted(pgs.url)

        files.downloadCanceled(pgs.url)

        assertEquals(listOf(pgs.url), files.toFetch(), "still wanted")
        assertTrue(files.isWaitingFor(0), "and still listed as coming")
    }
}
