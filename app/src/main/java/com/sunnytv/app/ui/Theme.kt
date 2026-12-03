package com.sunnytv.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** SunnyTV brand: near-black ground, off-white type, one sunset accent. */
object Brand {
    val Ground = Color(0xFF0A0A0B)
    val Surface = Color(0xFF111113)
    val Raised = Color(0xFF1A1A1D)
    val Line = Color(0xFF26262A)
    val Ink = Color(0xFFF4F4F2)
    val Muted = Color(0xFF8C8C93)
    val Sun = Color(0xFFFF8A3D)
    val Go = Color(0xFF30A46C)
}

private val colors = darkColorScheme(
    primary = Brand.Sun,
    onPrimary = Brand.Ground,
    secondary = Brand.Ink,
    onSecondary = Brand.Ground,
    background = Brand.Surface,
    onBackground = Brand.Ink,
    surface = Brand.Surface,
    onSurface = Brand.Ink,
    surfaceVariant = Brand.Raised,
    onSurfaceVariant = Brand.Muted,
    outline = Brand.Line,
)

private val tight = (-0.02).em

private val type = Typography(
    headlineMedium = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = tight),
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = tight),
    titleMedium = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold, letterSpacing = tight),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    labelLarge = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
)

@Composable
fun SunnyTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = colors, typography = type, content = content)
