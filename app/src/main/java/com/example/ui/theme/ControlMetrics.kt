package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

internal object ControlMetrics {
    val primary = 44.dp
    val standard = 40.dp
    val compact = 36.dp

    val smallShape = RoundedCornerShape(8.dp)
    val shape = RoundedCornerShape(14.dp)
    val panel = RoundedCornerShape(18.dp)
    val dialog = RoundedCornerShape(24.dp)
    val materialShapes = Shapes(
        extraSmall = smallShape, small = shape, medium = panel, large = dialog,
        extraLarge = RoundedCornerShape(28.dp)
    )
}
