package dev.jdtech.jellyfin.player.local.engine.exo

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import dev.jdtech.jellyfin.domain.playback.model.DolbyVisionLimit
import timber.log.Timber

/**
 * Dolby Vision profile 7 is the dual-layer format of UHD Blu-ray remuxes. Its base layer is plain
 * HDR10 HEVC (`bl_signal_compatibility_id` 6, the only one profile 7 allows); the enhancement layer
 * and the RPU ride in NAL unit types 62 and 63, which an HEVC decoder skips.
 *
 * media3 plays the base layer of profiles 4 and 8 on an HEVC decoder when there is no Dolby Vision
 * path, but not of profile 7 (`MediaCodecUtil.getAlternativeCodecMimeType`), so on almost every
 * Android TV device the track has no decoder at all. A download then had no picture, and a stream
 * had to be converted by the server, which can stall on a large remux (#1180).
 *
 * Unless the device plays profile 7 as Dolby Vision ([playsProfile7]), the track is announced as
 * HEVC instead, as other players do, so it direct-plays as HDR10.
 */
@OptIn(UnstableApi::class)
internal object DolbyVisionBaseLayer {
    /** media3's codecs string of a profile 7 stream, `dvhe.07.06` (`DolbyVisionConfig`). */
    private val PROFILE_7_CODECS = Regex("""^dv(he|h1)\.07\.""")

    fun isProfile7(format: Format): Boolean =
        format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
            format.codecs?.let(PROFILE_7_CODECS::containsMatchIn) == true

    /**
     * A reported profile alone does not admit a track that exceeds its reported level.
     * Unknown dimensions/rate are left to the decoder, rather than inventing metadata.
     */
    fun withinReportedLimit(format: Format, limit: DolbyVisionLimit): Boolean =
        (format.width <= 0 || format.width <= limit.maxWidth) &&
            (format.height <= 0 || format.height <= limit.maxHeight) &&
            (!format.frameRate.isFinite() || format.frameRate <= 0f ||
                format.frameRate <= limit.maxFramerate)

    /**
     * The track as its HEVC base layer. The codecs string goes: it names the Dolby Vision profile,
     * and media3 would check it against the HEVC decoder's profiles. The decoder reads the profile
     * from the parameter sets, and the HDR10 colour info stays on the format.
     */
    fun asBaseLayer(format: Format): Format =
        format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build()

    /**
     * Wraps [delegate]'s extractors. [playsProfile7] is read for each track, so a TV box moved to
     * another TV is asked again.
     */
    class Factory(
        private val delegate: ExtractorsFactory,
        private val playsProfile7: (Format) -> Boolean,
    ) : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> =
            delegate.createExtractors().map(::wrap).toTypedArray()

        override fun createExtractors(
            uri: Uri,
            responseHeaders: Map<String, List<String>>,
        ): Array<Extractor> =
            delegate.createExtractors(uri, responseHeaders).map(::wrap).toTypedArray()

        override fun setSubtitleParserFactory(
            subtitleParserFactory: SubtitleParser.Factory,
        ): ExtractorsFactory = apply { delegate.setSubtitleParserFactory(subtitleParserFactory) }

        @Deprecated("Deprecated in media3")
        @Suppress("DEPRECATION")
        override fun experimentalSetTextTrackTranscodingEnabled(
            textTrackTranscodingEnabled: Boolean,
        ): ExtractorsFactory = apply {
            delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        }

        override fun experimentalSetCodecsToParseWithinGopSampleDependencies(
            codecsToParseWithinGopSampleDependencies: Int,
        ): ExtractorsFactory = apply {
            delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(
                codecsToParseWithinGopSampleDependencies,
            )
        }

        override fun setParseHagcMetadata(parseHagcMetadata: Boolean): ExtractorsFactory = apply {
            delegate.setParseHagcMetadata(parseHagcMetadata)
        }

        private fun wrap(extractor: Extractor): Extractor = BaseLayerExtractor(extractor)

        // Kotlin's `by` forwards no Java default method, so each one is passed on by hand: media3
        // tells extractors apart by their underlying implementation.
        private inner class BaseLayerExtractor(private val extractor: Extractor) :
            Extractor by extractor {
            override fun getUnderlyingImplementation(): Extractor =
                extractor.underlyingImplementation

            override fun getSniffFailureDetails(): List<SniffFailure> =
                extractor.sniffFailureDetails

            override fun init(output: ExtractorOutput) {
                extractor.init(
                    object : ForwardingExtractorOutput(output) {
                        override fun track(id: Int, type: Int): TrackOutput {
                            val track = super.track(id, type)
                            return if (type == C.TRACK_TYPE_VIDEO) BaseLayerTrack(track) else track
                        }
                    },
                )
            }
        }

        private inner class BaseLayerTrack(private val track: TrackOutput) : TrackOutput by track {
            override fun durationUs(durationUs: Long) = track.durationUs(durationUs)

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int =
                track.sampleData(input, length, allowEndOfInput)

            override fun sampleData(data: ParsableByteArray, length: Int) =
                track.sampleData(data, length)

            override fun format(format: Format) {
                if (isProfile7(format) && !playsProfile7(format)) {
                    Timber.i(
                        "Dolby Vision profile 7 (%s) without a profile 7 path: playing the HDR10 " +
                            "base layer",
                        format.codecs,
                    )
                    track.format(asBaseLayer(format))
                } else {
                    track.format(format)
                }
            }
        }
    }
}
