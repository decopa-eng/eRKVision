package dev.jdtech.jellyfin.core.presentation.household

import android.app.PictureInPictureParams
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import dev.jdtech.jellyfin.domain.playback.rule.pipDisplayAspect

internal fun localPipRatio(width: Int, height: Int, pixelRatio: Float = 1f): Pair<Int, Int>? =
    pipDisplayAspect(width, height, pixelRatio)

private fun Context.componentActivity(): ComponentActivity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        val base = current.baseContext ?: return null
        if (base === current) return null
        current = base
    }
    return current as? ComponentActivity
}

/** Explicit local phone playback only. No auto-enter or background service. */
internal class LocalPipController(
    private val activity: ComponentActivity?,
    enabled: Boolean,
) {
    val available = enabled && Build.VERSION.SDK_INT >= 26 && activity != null &&
        activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    var active by mutableStateOf(available && activity?.isInPictureInPictureMode == true)
        private set
    var failed by mutableStateOf(false)
        private set

    fun onModeChanged(value: Boolean) {
        active = available && value
        if (active) failed = false
    }

    fun enter(width: Int, height: Int, pixelRatio: Float) {
        if (!available || active || Build.VERSION.SDK_INT < 26 || activity == null) return
        val ratio = localPipRatio(width, height, pixelRatio) ?: return
        failed = try {
            !enterApi26(activity, ratio)
        } catch (_: IllegalArgumentException) {
            true
        } catch (_: IllegalStateException) {
            true
        } catch (_: SecurityException) {
            true
        }
    }

    @RequiresApi(26)
    private fun enterApi26(activity: ComponentActivity, ratio: Pair<Int, Int>): Boolean {
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(ratio.first, ratio.second))
        if (Build.VERSION.SDK_INT >= 31) params.setAutoEnterEnabled(false)
        return activity.enterPictureInPictureMode(params.build())
    }
}

@Composable
internal fun rememberLocalPip(enabled: Boolean): LocalPipController {
    val context = LocalContext.current
    val activity = remember(context) { context.componentActivity() }
    val controller = remember(activity, enabled) { LocalPipController(activity, enabled) }
    DisposableEffect(activity, controller) {
        if (activity == null || !controller.available) {
            onDispose { }
        } else {
            val listener = Consumer<PictureInPictureModeChangedInfo> {
                controller.onModeChanged(it.isInPictureInPictureMode)
            }
            activity.addOnPictureInPictureModeChangedListener(listener)
            controller.onModeChanged(activity.isInPictureInPictureMode)
            onDispose { activity.removeOnPictureInPictureModeChangedListener(listener) }
        }
    }
    return controller
}
