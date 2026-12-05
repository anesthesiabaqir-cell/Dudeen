package com.example.ui.theme

import android.os.Build
import android.view.WindowManager
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider

/**
 * Canvas anchors the page. Low surfaces group sections. Cards carry reading content.
 * High surfaces identify controls. Primary containers mark selection. Semantic feedback
 * and grammatical accents keep their own hues. Only floating windows blur the backdrop.
 */
internal fun ColorScheme.matteSurfaces(dark: Boolean): ColorScheme {
    val neutral = if (dark) Color(0xFF1B2024) else Color(0xFFEEF2F4)
    val card = if (dark) Color(0xFF2A3034) else Color(0xFFF9FBFC)
    fun layer(base: Color, tone: Color) = lerp(base, tone, 0.62f)
    return copy(
        background = layer(background, neutral),
        surface = layer(surface, card),
        surfaceVariant = layer(surfaceVariant, card),
        surfaceContainerLowest = layer(surfaceContainerLowest, neutral),
        surfaceContainerLow = layer(surfaceContainerLow, neutral),
        surfaceContainer = layer(surfaceContainer, card),
        surfaceContainerHigh = layer(surfaceContainerHigh, if (dark) Color(0xFF343940) else Color(0xFFE4E8EB)),
        surfaceContainerHighest = layer(surfaceContainerHighest, if (dark) Color(0xFF40454B) else Color(0xFFDBE1E5)),
        outlineVariant = lerp(outlineVariant, neutral, 0.30f)
    )
}

@Composable
internal fun FrostedWindowBackdrop() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val radius = with(LocalDensity.current) { 18.dp.roundToPx() }
    DisposableEffect(window, radius) {
        if (Build.VERSION.SDK_INT >= 31 && window != null) {
            val params = window.attributes
            val previous = params.blurBehindRadius
            val oldFlags = params.flags
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            params.blurBehindRadius = radius
            window.attributes = params
            onDispose {
                val current = window.attributes
                if (oldFlags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND == 0)
                    current.flags = current.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
                current.blurBehindRadius = previous
                window.attributes = current
            }
        } else onDispose { }
    }
}
