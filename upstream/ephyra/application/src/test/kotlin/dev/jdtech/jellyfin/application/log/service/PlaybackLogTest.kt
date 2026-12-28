package dev.jdtech.jellyfin.application.log.service

import java.io.IOException
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class PlaybackLogTest {

    private var clock = 0L

    /** How far the wall clock is off the monotonic one: a user or the network can set it back. */
    private var wallShift = 0L

    private fun log(headLines: Int = 100, tailLines: Int = 300, maxLineLength: Int = 400) =
        PlaybackLog(
            now = { clock + wallShift },
            elapsed = { clock },
            afterEndMs = 5_000,
            zone = ZoneOffset.UTC,
            headLines = headLines,
            tailLines = tailLines,
            maxLineLength = maxLineLength,
        )

    @Test
    fun `nothing is kept while no playback is open`() {
        val log = log()
        log.record('D', null, "before")
        assertFalse(log.isRecording)
        assertTrue(log.isEmpty())
        assertNull(log.export(listOf("Ephyra")))

        log.begin(listOf("Player: mpv"))
        log.end()
        clock = 60_000
        log.record('D', null, "after")
        val text = assertNotNull(log.export(listOf("Ephyra")))
        assertFalse("before" in text)
        assertFalse("after" in text)
        assertTrue("Player: mpv" in text)
    }

    @Test
    fun `lines are kept for a while after the end, for the stop report`() {
        val log = log()
        log.begin(emptyList())
        clock = 10_000
        log.end()
        clock = 14_999
        assertTrue(log.isRecording)
        log.record('D', null, "Sending stop")
        clock = 15_000
        assertFalse(log.isRecording)
        log.record('D', null, "much later")

        val text = assertNotNull(log.export(emptyList()))
        assertTrue("Sending stop" in text)
        assertFalse("much later" in text)
    }

    @Test
    fun `setting the wall clock back does not reopen an ended attempt`() {
        val log = log()
        log.begin(emptyList())
        clock = 10_000
        log.end()
        clock = 16_000
        wallShift = -6_000
        assertFalse(log.isRecording)
    }

    @Test
    fun `the export has the header, each attempt and its lines with time and level`() {
        val log = log()
        clock = 3_723_004L // 01:02:03.004
        log.begin(listOf("Player: exoplayer"))
        log.record('W', "mpv", "error ffmpeg: Stream ends prematurely")
        log.end()

        val text = assertNotNull(log.export(listOf("Ephyra 3.0.0")))
        val lines = text.lines()
        assertEquals("Ephyra 3.0.0", lines.first())
        assertTrue(
            "== Playback 1 of 1: 1970-01-01 01:02:03 to 01:02:03.004 ==" in lines,
            text,
        )
        assertTrue("01:02:03.004 W mpv: error ffmpeg: Stream ends prematurely" in lines, text)
    }

    @Test
    fun `each attempt starts with the attempt header, read when it begins`() {
        var network = "online"
        val log = PlaybackLog(now = { clock }, attemptHeader = { listOf("Network: $network") })
        log.begin(listOf("Item: Movie 1"))
        network = "offline"
        log.begin(listOf("Item: Movie 2"))

        val text = assertNotNull(log.export(emptyList()))
        val headers = text.lines().filter { it.startsWith("Network:") || it.startsWith("Item:") }
        assertEquals(
            listOf("Network: online", "Item: Movie 1", "Network: offline", "Item: Movie 2"),
            headers,
        )
    }

    @Test
    fun `the first item joins the attempt begun before the engine, a later one begins anew`() {
        val log = log()
        log.startItem(listOf("Item: before any attempt"))
        log.begin()
        log.record('D', null, "engine built")
        log.startItem(listOf("Item: Episode 1"))
        log.record('D', null, "playing 1")
        log.startItem(listOf("Item: Episode 2"))
        log.record('D', null, "playing 2")

        val text = assertNotNull(log.export(emptyList()))
        val attempts = text.split("== Playback ").drop(1)
        assertEquals(2, attempts.size, text)
        assertTrue("Item: Episode 1" in attempts[0] && "engine built" in attempts[0], text)
        assertFalse("Item: before any attempt" in attempts[0], text)
        assertTrue("Item: Episode 2" in attempts[1] && "playing 2" in attempts[1], text)
        assertFalse("Episode 1" in attempts[1], text)
    }

    @Test
    fun `only the last two attempts are kept`() {
        val log = log()
        for (n in 1..3) {
            log.begin(listOf("Attempt $n"))
            log.record('I', null, "line of $n")
        }
        val text = assertNotNull(log.export(emptyList()))
        assertFalse("line of 1" in text)
        assertTrue("line of 2" in text)
        assertTrue("line of 3" in text)
        assertTrue("== Playback 2 of 2:" in text)
        assertTrue("still open ==" in text)
    }

    @Test
    fun `a long attempt keeps its start and its end and counts what was left out`() {
        val log = log(headLines = 2, tailLines = 3)
        log.begin(emptyList())
        for (n in 1..10) log.record('D', null, "line $n")

        val text = assertNotNull(log.export(emptyList()))
        val kept = text.lines().filter { " D line " in it }.map { it.substringAfter(" D ") }
        assertEquals(listOf("line 1", "line 2", "line 8", "line 9", "line 10"), kept)
        assertTrue("… 5 lines left out …" in text)
    }

    @Test
    fun `an error adds its causes`() {
        val log = log()
        log.begin(emptyList())
        val error = IllegalStateException("Source error", IOException("Connection reset"))
        log.record('E', null, "Player error: ERROR_CODE_IO_UNSPECIFIED", error)

        val text = assertNotNull(log.export(emptyList()))
        assertTrue("E Player error: ERROR_CODE_IO_UNSPECIFIED" in text)
        assertTrue("    java.lang.IllegalStateException: Source error at " in text, text)
        assertTrue("    Caused by: java.io.IOException: Connection reset at " in text, text)
    }

    @Test
    fun `long lines are cut`() {
        // The limit counts the time, the level and the tag too: "00:00:00.000 D tag: " is 20.
        val log = log(maxLineLength = 30)
        log.begin(emptyList())
        log.record('D', "tag", "x".repeat(50))
        val text = assertNotNull(log.export(emptyList()))
        val line = text.lines().first { "x" in it }
        assertEquals("00:00:00.000 D tag: " + "x".repeat(9) + "…", line)
    }

    @Test
    fun `URL user info and fragment credentials are masked in exported diagnostics`() {
        val cases = mapOf(
            "GET https://alice:p%40ss@example.com/sub.srt?ApiKey=q123" to
                "GET https://…@example.com/sub.srt?…",
            "http://alice:pass123@[::1]:8096/x#private456" to
                "http://…@[::1]:8096/x#…",
            "https://alice@example.com/ and https://host/x#private456" to
                "https://…@example.com/ and https://host/x#…",
            "https://host/path@name" to "https://host/path@name",
            "http://host:8096/web/" to "http://host:8096/web/",
        )
        for ((line, expected) in cases) assertEquals(expected, PlaybackLog.redact(line))

        val log = log()
        log.begin(listOf("Item: https://alice:pass123@host/x"))
        log.record('E', null, "failed", IOException("GET https://host/a#private456"))
        val text = assertNotNull(log.export(listOf("Source: https://alice:p%40ss@host")))
        for (secret in listOf("alice", "pass123", "p%40ss", "private456")) {
            assertFalse(secret in text, text)
        }
        assertTrue("https://…@host/x" in text)
        assertTrue("https://host/a#…" in text)
    }

    @Test
    fun `bounded log scan masks authority even when truncation hides the at delimiter`() {
        val log = log(maxLineLength = 80)
        val credential = "secret-prefix-" + "x".repeat(500)
        val url = "https://alice:$credential@host.example/sub.srt"
        log.begin(listOf("Item: $url"))
        log.record('E', null, "failed", IOException("GET $url"))
        log.record('D', null, "https://host.example/" + "p".repeat(500))
        val text = assertNotNull(log.export(listOf("Source: $url")))
        assertFalse("alice" in text, text)
        assertFalse("secret-prefix" in text, text)
        assertFalse("xxxxxxxx" in text, text)
        assertTrue("Item: https://…" in text, text)
        assertTrue("Source: https://…" in text, text)
        assertTrue("GET https://…" in text, text)
        assertTrue("https://host.example/" in text, "complete authority and ordinary path retained")
    }

    @Test
    fun `native diagnostic masks recognized credentials before publication`() {
        val raw = "stream: Failed to open https://alice:secret@host.example/video?api_key=synthetic-token"
        assertEquals("stream: Failed to open https://…@host.example/video?…", PlaybackLog.safeDiagnosticText(raw))
        assertEquals("ffmpeg: http: HTTP error 403 Forbidden", PlaybackLog.safeDiagnosticText("ffmpeg: http: HTTP error 403 Forbidden"))
        val folded = PlaybackLog.safeDiagnosticText("Authorization: Bearer\r\n synthetic-secret")
        assertEquals("Authorization: …", folded)
        assertFalse("synthetic-secret" in folded)
    }

    @Test
    fun `native diagnostic bounds input before truncation without leaking partial authority`() {
        val huge = "stream: https://alice:synthetic-prefix-" + "x".repeat(5000) + "@host.example/video"
        val safe = PlaybackLog.safeDiagnosticText(huge)
        assertEquals("stream: https://…", safe)
        assertEquals(400, PlaybackLog.safeDiagnosticText("x".repeat(600)).length)
        assertEquals("", PlaybackLog.safeDiagnosticText(""))
    }

    @Test
    fun `multiline credentials cannot escape through export continuation lines`() {
        val log = log()
        log.begin(listOf("Authorization: Bearer\r\n header-secret"))
        log.startItem(listOf("password=\"item\nsecret\""))
        log.record('D', "HTTP", "Authorization: Bearer\r\n message-secret")
        log.record('E', null, "request failed", IOException("Authorization: Bearer\n cause-secret"))
        log.record('D', null, "first diagnostic\nsecond diagnostic")
        val text = assertNotNull(log.export(listOf("Authorization:\n export-secret")))
        for (secret in listOf("header-secret", "item secret", "message-secret", "cause-secret", "export-secret")) {
            assertFalse(secret in text, text)
        }
        assertTrue("Authorization: …" in text, text)
        assertTrue("password=\"…\"" in text, text)
        assertTrue("first diagnostic second diagnostic" in text, text)
    }

    @Test
    fun `tokens and query strings never reach the log`() {
        val cases =
            mapOf(
                "Opening https://jf.example.com/Videos/1/stream.mkv?static=true&api_key=abc123" to
                    "Opening https://jf.example.com/Videos/1/stream.mkv?…",
                "http://10.0.2.2:8096/videos/1/master.m3u8?MediaSourceId=2&ApiKey=abc123 failed" to
                    "http://10.0.2.2:8096/videos/1/master.m3u8?… failed",
                "api_key=abc123" to "api_key=…",
                "header X-Emby-Token: abc123" to "header X-Emby-Token: …",
                "MediaBrowser Client=\"Ephyra\", Token=\"abc123\"" to
                    "MediaBrowser Client=\"Ephyra\", Token=\"…\"",
                "Authorization: MediaBrowser Token=\"abc123\", Client=\"Ephyra\"" to
                    "Authorization: …",
                "access_token: abc123" to "access_token: …",
                "refresh_token=abc123&x=1" to "refresh_token=…&x=1",
                "{\"AccessToken\":\"abc123\"}" to "{\"AccessToken\":\"…\"}",
                "password=\"abc 123\" next" to "password=\"…\" next",
                "secret_key='abc 123'" to "secret_key='…'",
                "secret_key=abc123" to "secret_key=…",
                "keyframe: 12 at 3.5" to "keyframe: 12 at 3.5",
                "no secret here, http://host:8096/web/" to "no secret here, http://host:8096/web/",
            )
        for ((line, expected) in cases) assertEquals(expected, PlaybackLog.redact(line))

        val log = log()
        log.begin(listOf("Item: https://host/x?api_key=abc123"))
        log.record('E', null, "failed", IOException("GET https://host/a?api_key=abc123"))
        val text = assertNotNull(log.export(listOf("token=abc123")))
        assertFalse("abc123" in text, text)
    }
}
