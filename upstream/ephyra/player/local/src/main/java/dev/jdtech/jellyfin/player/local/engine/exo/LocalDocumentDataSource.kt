package dev.jdtech.jellyfin.player.local.engine.exo

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException

private fun isLocalDocumentUri(uri: Uri): Boolean =
    uri.scheme == "content" || uri.scheme == "file"

/** Validate before a media-source implementation can select its own transport. */
@OptIn(UnstableApi::class)
internal fun requireLocalDocumentItem(item: MediaItem) {
    val local = requireNotNull(item.localConfiguration) { "Local document URI is required" }
    require(isLocalDocumentUri(local.uri)) { "Non-local media URI is disabled in local document preview" }
    require(local.drmConfiguration == null && local.adsConfiguration == null) {
        "DRM and ads are disabled in local document preview"
    }
    require(local.subtitleConfigurations.all { isLocalDocumentUri(it.uri) }) {
        "Non-local subtitle URI is disabled in local document preview"
    }
}

/**
 * Guard every open, including playlist segments, keys and external subtitle files.
 * DefaultDataSource has transports (e.g. UDP) outside the HTTP interceptor.
 * This is an engine boundary, not a restriction on the OS content provider itself.
 */
@OptIn(UnstableApi::class)
internal class LocalDocumentDataSource(private val delegate: DataSource) : DataSource by delegate {
    override fun open(dataSpec: DataSpec): Long {
        if (!isLocalDocumentUri(dataSpec.uri)) {
            throw IOException("Non-local media URI is disabled in local document preview")
        }
        return delegate.open(dataSpec)
    }
}
