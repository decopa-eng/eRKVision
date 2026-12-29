package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.domain.common.model.ItemId
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import kotlin.text.RegexOption.IGNORE_CASE
import kotlin.text.RegexOption.MULTILINE

/** CE (#853): the largest subtitle file the player loads from the device, as for the sync cues. */
const val MAX_DEVICE_SUBTITLE_BYTES = 5L * 1024 * 1024

/** CE (#853): the subtitle formats the player loads from the device. */
enum class DeviceSubtitleFormat(val extension: String) {
    SRT("srt"),
    ASS("ass"),
    SSA("ssa"),
    VTT("vtt"),
    TTML("ttml");

    companion object {
        private val timingLine = Regex("""\d+:\d{2}[,.]\d+\s*-->\s*\d""")
        private val assHeader = Regex("""^[ \t]*\[(Script Info|Events)\][ \t]*$""", MULTILINE)

        /** An SSA script (v4.00) rather than ASS (v4.00+), which libass and media3 read alike. */
        private val ssaScriptType =
            Regex("""^[ \t]*ScriptType:[ \t]*v4\.00[ \t]*$""", setOf(MULTILINE, IGNORE_CASE))

        /**
         * The format of a file called [fileName] with the content [text]. The content decides (a
         * WEBVTT header, an ASS section, SRT timing lines): a name can be wrong, and the copy's
         * extension and MIME type follow the format. The extension decides only when the content is
         * none of these, and the cue parser then checks it. Null when neither says.
         */
        fun detect(fileName: String, text: String): DeviceSubtitleFormat? {
            val extension = fileName.substringAfterLast('.', "").lowercase()
            val byExtension = if (extension == "dfxp") TTML else entries.firstOrNull { it.extension == extension }
            val content = text.removePrefix("\uFEFF")
            return when {
                looksLikeDeviceTtml(content) -> TTML
                content.trimStart().startsWith("WEBVTT") -> VTT
                assHeader.containsMatchIn(content) ->
                    if (ssaScriptType.containsMatchIn(content)) SSA else ASS
                timingLine.containsMatchIn(content) -> SRT
                else -> byExtension
            }
        }
    }
}

/** CE (#853): a subtitle file from the device, copied to the app's cache. */
data class DeviceSubtitle(
    /** The file's name on the device: the track's name in the list. */
    val name: String,
    /** The absolute path of the copy. */
    val path: String,
    /** A short hash of the content: the same file loaded twice is one track. */
    val hash: String,
    val format: DeviceSubtitleFormat,
)

/** CE (#853): why a file from the device did not become a subtitle track. */
enum class DeviceSubtitleFailure {
    /** It could not be read: no access, a read error, or larger than the limit. */
    UNREADABLE,

    /** It is not a subtitle file the player reads (SRT, ASS, SSA, VTT or supported TTML). */
    NOT_SUBTITLE,
}

/** CE (#853): the result of copying a file from the device. */
sealed interface DeviceSubtitleCopy {
    data class Copied(val subtitle: DeviceSubtitle) : DeviceSubtitleCopy

    data class Failed(val reason: DeviceSubtitleFailure) : DeviceSubtitleCopy
}

/**
 * CE (#853): reads a subtitle file from the device, checks it and copies it under [root], named
 * after its content ([cacheFileName]). Plain Kotlin: the Android side only opens the document and
 * names it.
 */
class DeviceSubtitleImport(
    private val root: File,
    private val maxBytes: Long = MAX_DEVICE_SUBTITLE_BYTES,
) {
    /** Reads the file [displayName] from [open], and copies it when it is a subtitle file. */
    fun import(displayName: String, open: () -> InputStream): DeviceSubtitleCopy =
        import(displayName, preferTurkishLegacy = false, open = open)

    /** Explicit Turkish legacy fallback; Unicode detection always takes precedence. */
    fun import(displayName: String, preferTurkishLegacy: Boolean, open: () -> InputStream): DeviceSubtitleCopy {
        val bytes =
            try {
                open().use { readAtMost(it) }
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                // No access (SecurityException), or a URI the provider does not take.
                null
            } ?: return DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE)
        val decoded = decodeSubtitle(bytes, preferTurkishLegacy)
        val text = decoded.text
        val format =
            DeviceSubtitleFormat.detect(displayName, text)
                ?: return DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE)
        if (format == DeviceSubtitleFormat.TTML && !validDeviceTtml(text)) {
            return DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE)
        }
        if (AutoSyncSubtitleCueParser.parse(text, "subtitle.${format.extension}").isEmpty()) {
            return DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE)
        }
        // A distinct identity is needed only when the alternate decoding changes the text.
        // Unicode and equivalent legacy decodings reuse the ordinary cache and track.
        val hash = if (decoded.alternate) {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update("erkvision-windows-1254\u0000".toByteArray(Charsets.UTF_8))
            digest.digest(bytes).take(8).joinToString("") { "%02x".format(it) }
        } else shortHash(bytes)
        val file = File(root, cacheFileName(hash, format))
        // A copy that is there is this content already. A new one is written next to it first, so
        // a copy that is there is always whole.
        if (!file.exists()) {
            var partial: File? = null
            try {
                root.mkdirs()
                // Each import owns its staging file, even when another importer uses this root
                // and the same content hash. Never write into another import's open file.
                val staging = File.createTempFile("${file.name}.", ".partial", root)
                partial = staging
                // As UTF-8 without a BOM: ExoPlayer's SubRip and SSA parsers read UTF-8.
                staging.writeText(text, Charsets.UTF_8)
                if (!staging.renameTo(file) && !file.isFile) {
                    throw IOException("Could not publish subtitle copy")
                }
            } catch (_: IOException) {
                return DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE)
            } finally {
                partial?.delete()
            }
        }
        return DeviceSubtitleCopy.Copied(
            DeviceSubtitle(
                if (decoded.alternate) "$displayName [Windows-1254]" else displayName,
                file.absolutePath, hash, format,
            ),
        )
    }

    /** Deletes the copy at [path]. */
    fun delete(path: String) {
        val file = File(path)
        // Only copies under root: a path from elsewhere is never deleted.
        if (file.parentFile?.canonicalPath != root.canonicalPath) return
        file.delete()
    }

    /** Deletes every copy, also those a closed player left behind. */
    fun deleteAll() {
        root.deleteRecursively()
    }

    /** The whole stream, or null when it is longer than [maxBytes]. */
    private fun readAtMost(input: InputStream): ByteArray? {
        if (maxBytes < 0) return null
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(minOf(READ_BUFFER_BYTES.toLong(), maxBytes.coerceAtLeast(1)).toInt())
        while (true) {
            val allowed = minOf(buffer.size.toLong(), maxBytes - out.size()).toInt()
            // At the limit request only one probe byte. Never append bytes beyond
            // the budget, which could otherwise grow the backing array before rejection.
            val requested = allowed.coerceAtLeast(1)
            val read = input.read(buffer, 0, requested)
            if (read == -1) break
            // Reject nonprogress, invalid counts and the extra probe byte.
            if (read !in 1..allowed) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        private const val READ_BUFFER_BYTES = 64 * 1024

        /** The first 16 hex digits of the SHA-256 of [bytes]. */
        fun shortHash(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).take(8).joinToString("") {
                "%02x".format(it)
            }

        /**
         * The copy's file name: the hash of its content and the format's extension, so a file
         * without one is still read as what it is, and the same content is one file. Never the name
         * on the device: mpv drops the title of a subtitle file whose path ends in it, and a device
         * file's track is found by its title. The "~" keeps a short title such as "1.srt" from
         * being the end of the hash.
         */
        fun cacheFileName(hash: String, format: DeviceSubtitleFormat): String =
            "$hash~.${format.extension}"
    }
}

/**
 * CE (#853): the subtitle files loaded from the device, per item. They are kept with their item
 * until the player closes, also through a new playback in the same player, so Previous back to it
 * still finds its files. The caller deletes the copies when the player closes.
 *
 * Not thread-safe: the player uses it on the main thread.
 */
class DeviceSubtitleList {
    private val files = LinkedHashMap<ItemId, List<DeviceSubtitle>>()

    sealed interface Added {
        /** A new track: the item is loaded again with it. */
        data object New : Added

        /** The same content is a track already: [existing] is selected, nothing loads. */
        data class Duplicate(val existing: DeviceSubtitle) : Added
    }

    fun add(itemId: ItemId, subtitle: DeviceSubtitle): Added {
        val current = files[itemId].orEmpty()
        current
            .firstOrNull { it.hash == subtitle.hash }
            ?.let {
                return Added.Duplicate(it)
            }
        files[itemId] = current + subtitle
        return Added.New
    }

    /** The files of [itemId], in the order they were added. */
    fun of(itemId: ItemId): List<DeviceSubtitle> = files[itemId].orEmpty()
}

/**
 * CE (#853): the text of a subtitle file: by its byte order mark (UTF-8, UTF-16 LE or BE), else
 * UTF-8 when the bytes are valid UTF-8, else Windows-1252 (an old SRT from Western Europe). Without
 * the mark.
 */
fun decodeSubtitleText(bytes: ByteArray): String = decodeSubtitleText(bytes, preferTurkishLegacy = false)

fun decodeSubtitleText(bytes: ByteArray, preferTurkishLegacy: Boolean): String =
    decodeSubtitle(bytes, preferTurkishLegacy).text

private data class DecodedSubtitle(val text: String, val alternate: Boolean = false)

private fun decodeSubtitle(bytes: ByteArray, preferTurkishLegacy: Boolean): DecodedSubtitle {
    fun startsWith(vararg mark: Int) =
        bytes.size >= mark.size && mark.indices.all { bytes[it] == mark[it].toByte() }
    return when {
        startsWith(0xEF, 0xBB, 0xBF) -> DecodedSubtitle(String(bytes, 3, bytes.size - 3, Charsets.UTF_8))
        startsWith(0xFF, 0xFE) -> DecodedSubtitle(String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE))
        startsWith(0xFE, 0xFF) -> DecodedSubtitle(String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE))
        else ->
            try {
                DecodedSubtitle(
                    Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString(),
                )
            } catch (_: CharacterCodingException) {
                val normal = String(bytes, Charset.forName("windows-1252"))
                if (!preferTurkishLegacy) DecodedSubtitle(normal)
                else {
                    val turkish = String(bytes, Charset.forName("windows-1254"))
                    DecodedSubtitle(turkish, alternate = turkish != normal)
                }
            }
    }
}

/**
 * CE (#853): the index among [labels] (the item's supported text tracks, in the player's order) of
 * device file [position] of [deviceNames] (the item's device files, in the order they were added),
 * or null while it is not listed. Device files come last on both engines: ExoPlayer merges the
 * subtitle files after the stream in the item's order, and mpv lists the item's files after the
 * stream's tracks. So the file is at its place from the end, if the name there matches; else (a
 * track the engine left out) the last track of the last [deviceNames] with its name.
 */
fun deviceSubtitleTrack(labels: List<String?>, deviceNames: List<String>, position: Int): Int? {
    val name = deviceNames.getOrNull(position) ?: return null
    val expected = labels.size - deviceNames.size + position
    if (labels.getOrNull(expected) == name) return expected
    val first = (labels.size - deviceNames.size).coerceAtLeast(0)
    return (labels.lastIndex downTo first).firstOrNull { labels[it] == name }
}
