package com.iptvcinema.tv.core.util

import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Height the TV layouts are designed for: a 1080p TV at 2x density. */
private val TvCanvasHeight = 540.dp

/** Below this the UI gets hard to read and tap, so a very short window scrolls or clips instead. */
private const val MIN_PHONE_SCALE = 0.6f

/**
 * True on phones and tablets: a touchscreen and no TV (leanback) support. Screens built
 * around the remote use it to turn on finger scrolling and drag gestures.
 */
@Composable
fun rememberIsTouchDevice(): Boolean {
    val packageManager = LocalContext.current.packageManager
    return remember(packageManager) {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            !packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
}

/**
 * Lets the TV layouts run on a phone. A landscape phone is only about 400dp tall against
 * the TV's 540dp, so everything was too big. On touch devices this draws the app on a
 * 540dp-tall canvas scaled to the screen, full screen like a video app, clear of the
 * camera cutout. TVs get the content unchanged.
 */
@Composable
fun PhoneCanvas(content: @Composable () -> Unit) {
    if (!rememberIsTouchDevice()) {
        content()
        return
    }
    val activity = LocalActivity.current
    DisposableEffect(activity) {
        activity?.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        onDispose { }
    }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.displayCutout),
    ) {
        val density = LocalDensity.current
        val scale = (maxHeight / TvCanvasHeight).coerceIn(MIN_PHONE_SCALE, 1f)
        val canvasDensity = remember(density, scale) {
            Density(density = density.density * scale, fontScale = density.fontScale)
        }
        CompositionLocalProvider(LocalDensity provides canvasDensity, content = content)
    }
}
