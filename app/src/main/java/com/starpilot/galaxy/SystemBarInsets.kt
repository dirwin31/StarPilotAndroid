package com.starpilot.galaxy

import android.os.Build
import android.view.View
import android.view.WindowInsets

internal data class SystemBarInsets(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal fun systemBarInsets(insets: WindowInsets): SystemBarInsets =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        insets.getInsets(WindowInsets.Type.systemBars()).let {
            SystemBarInsets(it.left, it.top, it.right, it.bottom)
        }
    } else {
        legacySystemBarInsets(insets)
    }

/**
 * System bars, display cutout and the keyboard. On Android 15+ the app is always edge to edge
 * (targetSdk 35+), so adjustResize no longer shrinks the window and the keyboard must be padded for here.
 */
internal fun safeContentInsets(insets: WindowInsets): SystemBarInsets =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val ime = insets.getInsets(WindowInsets.Type.ime())
        SystemBarInsets(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
    } else {
        legacySystemBarInsets(insets)
    }

/**
 * Pads a WebView's container instead of the WebView: WebView draws its page under its own padding.
 * The WebView then gets no insets, so a page using env(safe-area-inset-*) doesn't pad a second time.
 */
internal fun padWebContainer(container: View, web: View, top: Boolean) {
    container.setOnApplyWindowInsetsListener { v, insets ->
        val safe = safeContentInsets(insets)
        v.setPadding(safe.left, if (top) safe.top else 0, safe.right, safe.bottom)
        insets
    }
    web.setOnApplyWindowInsetsListener { _, insets ->
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WindowInsets.CONSUMED else insets.consumeSystemWindowInsets()
    }
}

@Suppress("DEPRECATION")
private fun legacySystemBarInsets(insets: WindowInsets) = SystemBarInsets(
    insets.systemWindowInsetLeft,
    insets.systemWindowInsetTop,
    insets.systemWindowInsetRight,
    insets.systemWindowInsetBottom
)
