package dev.jdtech.jellyfin.application.log.service

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * CE (#961): the app's log lines of the last playback attempts, kept in memory so a user can export
 * them from About and attach them to a bug report, without a computer or `adb`.
 *
 * A player opens an attempt with [begin] and closes it with [end]; only lines that come in while
 * one is open are kept ([isRecording]). The last [maxAttempts] attempts are kept. Of a long attempt
 * the first [headLines] and the last [tailLines] lines are kept, and a line says how many were left
 * out between them: the start says what was played and how, the end how it failed.
 *
 * Nothing is written to disk. Every line goes through [redact] before it is kept, so the tokens in
 * stream addresses and headers never reach the buffer. The server's host name stays in it, which
 * the export button says.
 */
class PlaybackLog(
    private val now: () -> Long = System::currentTimeMillis,
    /** A clock that never jumps (milliseconds), for the window after [end]: not the wall clock. */
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val maxAttempts: Int = 2,
    private val headLines: Int = 100,
    private val tailLines: Int = 300,
    private val maxLineLength: Int = 400,
    /** Lines that open every attempt, read when it begins: the backend, the network. */
    private val attemptHeader: () -> List<String> = { emptyList() },
    /** How long after [end] lines are still kept: the stop report goes out after the player. */
    private val afterEndMs: Long = 5_000,
) {
    private class Attempt(val startedAt: Long, val header: MutableList<String>) {
        val head = ArrayList<String>()
        val tail = ArrayDeque<String>()
        var leftOut = 0
        var endedAt: Long? = null
        var endedElapsed: Long? = null
        var hasItem = false
    }

    init {
        require(maxLineLength >= 1) { "maxLineLength must be at least 1" }
    }

    private val lock = Any()
    private val attempts = ArrayDeque<Attempt>()
    private var open: Attempt? = null

    /** The attempt that ended last, which keeps lines until [afterEndMs] after its end. */
    private var ending: Attempt? = null

    /** True while lines are kept, so a logger can skip formatting a line nobody keeps. */
    val isRecording: Boolean
        get() = synchronized(lock) { current() != null }

    /**
     * Opens a new attempt, described by the [attemptHeader] and the [header] lines (what is
     * played). An attempt that is still open is closed first. The oldest attempt beyond
     * [maxAttempts] goes.
     */
    fun begin(header: List<String> = emptyList()) {
        val lines = (attemptHeader() + header).map(::clean)
        synchronized(lock) { beginLocked(lines) }
    }

    private fun beginLocked(lines: List<String>): Attempt {
        closeOpen()
        ending = null
        val attempt = Attempt(now(), lines.toMutableList())
        attempts.addLast(attempt)
        while (attempts.size > maxAttempts) attempts.removeFirst()
        open = attempt
        return attempt
    }

    /**
     * The player starts an item: [header] says which. The attempt the player began before it built
     * its engine gets these lines; when that one has its item already (the player starts another
     * item, or tries again), a new attempt begins with them.
     */
    fun startItem(header: List<String>) {
        val lines = header.map(::clean)
        // Read outside the lock, as in begin(); unused when the open attempt takes the item.
        val fresh = attemptHeader().map(::clean)
        synchronized(lock) {
            val attempt = open?.takeUnless { it.hasItem } ?: beginLocked(fresh)
            attempt.header.addAll(lines)
            attempt.hasItem = true
        }
    }

    /** Closes the open attempt, if there is one. Lines are kept for [afterEndMs] more. */
    fun end() {
        synchronized(lock) { closeOpen() }
    }

    /**
     * Keeps a line in the open attempt. [level] is a one-letter level (`D`, `I`, `W`, `E`), [tag]
     * may be null. With an [error], its class and message and those of its causes follow the line.
     */
    fun record(level: Char, tag: String?, message: String, error: Throwable? = null) {
        synchronized(lock) {
            val attempt = current() ?: return
            val time = TIME.format(Instant.ofEpochMilli(now()).atZone(zone))
            val prefix = if (tag.isNullOrEmpty()) "$time $level " else "$time $level $tag: "
            val lines = message.lines().filter { it.isNotBlank() }.ifEmpty { listOf("") }
            // The limit is on the whole line; the prefix holds no secret.
            add(attempt, clean(prefix + lines.first()))
            for (line in lines.drop(1)) add(attempt, clean("    $line"))
            if (error != null) for (line in causeChain(error)) add(attempt, clean("    $line"))
        }
    }

    /** True when no attempt has been kept since the app started. */
    fun isEmpty(): Boolean = synchronized(lock) { attempts.isEmpty() }

    /**
     * The kept attempts as text, oldest first, after the [header] lines (the app version, the
     * device). Null when nothing was kept.
     */
    fun export(header: List<String>): String? =
        synchronized(lock) {
            if (attempts.isEmpty()) return null
            buildString {
                for (line in header) appendLine(clean(line))
                for ((index, attempt) in attempts.withIndex()) {
                    appendLine()
                    val start =
                        DATE_TIME.format(Instant.ofEpochMilli(attempt.startedAt).atZone(zone))
                    val end =
                        attempt.endedAt?.let {
                            TIME.format(Instant.ofEpochMilli(it).atZone(zone))
                        } ?: "still open"
                    appendLine("== Playback ${index + 1} of ${attempts.size}: $start to $end ==")
                    for (line in attempt.header) appendLine(line)
                    appendLine()
                    for (line in attempt.head) appendLine(line)
                    if (attempt.leftOut > 0) {
                        appendLine("… ${attempt.leftOut} lines left out …")
                    }
                    for (line in attempt.tail) appendLine(line)
                }
            }
        }

    private fun closeOpen() {
        open?.let {
            it.endedAt = now()
            it.endedElapsed = elapsed()
            ending = it
        }
        open = null
    }

    /** The open attempt, or the one that ended less than [afterEndMs] ago. */
    private fun current(): Attempt? =
        open
            ?: ending?.takeIf { attempt ->
                val ended = attempt.endedElapsed ?: return@takeIf false
                elapsed() - ended < afterEndMs && attempt in attempts
            }

    private fun add(attempt: Attempt, line: String) {
        if (attempt.head.size < headLines) {
            attempt.head.add(line)
            return
        }
        attempt.tail.addLast(line)
        if (attempt.tail.size > tailLines) {
            attempt.tail.removeFirst()
            attempt.leftOut++
        }
    }

    private fun clean(line: String): String = boundedRedact(line, maxLineLength, singleLine = false)

    companion object {
        private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        private val DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        /** How many causes of an error are listed. */
        private const val MAX_CAUSES = 6

        /** A truncated authority may have lost the delimiter that identifies user-info. */
        private val INCOMPLETE_AUTHORITY = Regex("""(\b[a-zA-Z][a-zA-Z0-9+.-]*://)[^\s/?#"'<>]*$""")

        /** User-info before the host may contain a username and password, including percent escapes. */
        private val USER_INFO = Regex("""(\b[a-zA-Z][a-zA-Z0-9+.-]*://)[^\s/?#"'<>@]+@""")

        /** URL queries and fragments may carry credentials; retain only the delimiter. */
        private val URL_SUFFIX = Regex("""(\b[a-zA-Z][a-zA-Z0-9+.-]*://[^\s?#"'<>]+)([?#])[^\s"'<>]*""")

        /**
         * A secret named as a key and a value: `api_key=…`, `Token="…"`, `X-Emby-Token: …`, and any
         * key that ends in one of these words (`refresh_token`, `AccessToken`, `secret_key`). A
         * quoted value is taken whole, spaces and all; the quotes stay.
         */
        private val SECRET =
            Regex(
                """(?i)\b([\w-]*?(?:key|token|password|secret|pw)["']?\s*[=:]\s*)("[^"]*"?|'[^']*'?|[^\s"',&;]+)""",
            )

        private fun hideValue(match: MatchResult): String {
            val (key, value) = match.destructured
            val quote = value.first().takeIf { it == '"' || it == '\'' }
            return if (quote == null) "$key…" else "$key$quote…$quote"
        }

        /** An `Authorization` header's value, whatever its scheme. */
        private val AUTHORIZATION = Regex("""(?i)\b(authorization["']?\s*[=:]\s*)[^\r\n]+""")

        /** Masks recognized credentials, URL user-info, queries and fragments. */
        fun redact(line: String): String =
            line.replace(USER_INFO, "$1…@")
                .replace(URL_SUFFIX, "$1$2…")
                .replace(AUTHORIZATION, "$1…")
                .replace(SECRET, ::hideValue)

        /**
         * Bounded, single-line diagnostic for untrusted native error messages passed to UI or
         * platform loggers. Classify the original error separately; never use the sanitized
         * display text as a recovery decision. Masks recognized secrets, not arbitrary payloads.
         */
        fun safeDiagnosticText(message: String): String =
            boundedRedact(message, 400, singleLine = true)

        private fun boundedRedact(line: String, maxLineLength: Int, singleLine: Boolean): String {
            // Bound the regex input under the lock. If cutting inside a URL authority,
            // the missing '@' could otherwise expose the beginning of a long credential.
            val scanLimit = (maxLineLength.toLong() * 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val prefix = line.take(scanLimit)
            val bounded = if (singleLine) prefix.replace('\r', ' ').replace('\n', ' ') else prefix
            val safe = if (bounded.length < line.length) {
                bounded.replace(INCOMPLETE_AUTHORITY, "$1…")
            } else {
                bounded
            }
            val redacted = redact(safe)
            return if (redacted.length <= maxLineLength) redacted
            else redacted.take(maxLineLength - 1) + "…"
        }


        /** The error and its causes, one line each: class, message and where it was thrown. */
        fun causeChain(error: Throwable): List<String> {
            val lines = mutableListOf<String>()
            var cause: Throwable? = error
            val seen = HashSet<Throwable>()
            while (cause != null && seen.add(cause) && lines.size < MAX_CAUSES) {
                val where = cause.stackTrace.firstOrNull()?.let { " at $it" } ?: ""
                val label = if (lines.isEmpty()) "" else "Caused by: "
                lines.add("$label${cause.javaClass.name}: ${cause.message}$where")
                cause = cause.cause
            }
            return lines
        }
    }
}
