package com.theadidev.xync.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.theadidev.xync.R
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

val StatusGreen = Color(0xFF30D158)
val StatusAmber = Color(0xFFFF9F0A)
val StatusRed = Color(0xFFFF453A)

/** Xync's own violet, from the logo (#8364FF → #5834FF), a touch deeper so white text on it reads well. */
object Brand {
    val Light = Color(0xFF8A6CFF)
    val Deep = Color(0xFF5530F0)
    val Gradient = Brush.linearGradient(listOf(Light, Deep))
    val Tint = WallpaperTint(0.695f, 0.6f)
}

/** One colour per feature, used for the round icon tiles (like system settings apps). */
object FeatureColors {
    val Notifications = Color(0xFFFF5F45)
    val Messages = Color(0xFF25B865)
    val Clipboard = Color(0xFF3D7EFF)
    val Files = Color(0xFFFFA81F)
    val Photos = Color(0xFFF2508F)
    val Mirror = Color(0xFF7458FF)
    val Battery = Color(0xFF14B3A6)
    val Control = Color(0xFF5A6EF0)
    val Status = Color(0xFF8A93A3)
    val Mac = Color(0xFF8A93A3)
}

/** The fill for an icon tile of [color]: lit from the top, a little deeper at the bottom. */
fun tileBrush(color: Color): Brush = Brush.verticalGradient(listOf(lerp(color, Color.White, 0.24f), lerp(color, Color.Black, 0.08f)))

/** A soft tonal background for [color] (accent pills, chips). */
@Composable
fun tonal(color: Color): Color = color.copy(alpha = if (isSystemInDarkTheme()) 0.2f else 0.12f)

/** A picture's most present colour (same method as the Mac app's WallpaperTint: a plain average turns colourful pictures to mud). */
data class WallpaperTint(val hue: Float, val saturation: Float) {
    /** Greys are drawn darker: at the same brightness they look much lighter than a colour. */
    fun color(brightness: Float): Color =
        Color.hsv(hue * 360f, saturation, (brightness * (0.5f + 0.5f * min(saturation / 0.6f, 1f))).coerceIn(0f, 1f))

    /** A light wash of the colour, for light mode. */
    fun pastel(amount: Float): Color = Color.hsv(hue * 360f, min(saturation, 0.6f) * amount, 0.97f)

    companion object {
        /** Sorts a tiny copy's pixels into 12 hues, weighted by how colourful they are, and averages the strongest. */
        fun of(image: ImageBitmap): WallpaperTint {
            val n = 24
            val src = image.asAndroidBitmap().let { if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it }
            val small = Bitmap.createScaledBitmap(src, n, n, true)
            val px = IntArray(n * n).also { small.getPixels(it, 0, n, 0, 0, n, n) }
            val w = DoubleArray(12); val x = DoubleArray(12); val y = DoubleArray(12)
            val hsv = FloatArray(3)
            for (p in px) {
                android.graphics.Color.colorToHSV(p, hsv)
                val h = hsv[0] / 360.0; val weight = (hsv[1] * hsv[2]).toDouble()
                val b = min((h * 12).toInt(), 11)
                w[b] += weight; x[b] += weight * cos(h * 2 * PI); y[b] += weight * sin(h * 2 * PI)
            }
            val top = w.indices.maxBy { w[it] }
            if (w[top] <= 0.0) return WallpaperTint(0f, 0f)
            val hue = (atan2(y[top], x[top]) / (2 * PI)).let { if (it < 0) it + 1 else it }
            val colourful = w.sum() / (n * n) // 0 for a grey picture
            return WallpaperTint(hue.toFloat(), if (colourful < 0.06) 0.08f else min(0.68, 0.45 + colourful * 0.5).toFloat())
        }
    }
}

// One UI structure: black / light grey page, softly raised cards; Xync's violet as the accent.
private val dark = darkColorScheme(
    primary = Color(0xFF9884FF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF2B2B2F),
    onPrimaryContainer = Color.White,
    secondary = Color(0xFF9884FF),
    secondaryContainer = Color(0xFF2B2B2F),
    onSecondaryContainer = Color.White,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color.Black,
    onSurface = Color.White,
    surfaceVariant = Color(0xFF2B2B2F),
    onSurfaceVariant = Color(0xFF9A9AA0),
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF1B1B1E),
    surfaceContainer = Color(0xFF161618),
    surfaceContainerHigh = Color(0xFF242427),
    surfaceContainerHighest = Color(0xFF3A3A3F),
    outline = Color(0xFF5A5A60),
    outlineVariant = Color(0xFF29292D),
    error = StatusRed,
)

private val light = lightColorScheme(
    primary = Color(0xFF5B3DF0),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6E6EA),
    onPrimaryContainer = Color.Black,
    secondary = Color(0xFF5B3DF0),
    secondaryContainer = Color(0xFFE6E6EA),
    onSecondaryContainer = Color.Black,
    background = Color(0xFFF2F2F6),
    onBackground = Color(0xFF0B0B0F),
    surface = Color(0xFFF2F2F6),
    onSurface = Color(0xFF0B0B0F),
    surfaceVariant = Color(0xFFE6E6EA),
    onSurfaceVariant = Color(0xFF6B6B74),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F7FA),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFE9E9ED),
    surfaceContainerHighest = Color(0xFFDCDCE1),
    outline = Color(0xFFB8B8BE),
    outlineVariant = Color(0xFFE6E6EA),
    error = Color(0xFFFF3B30),
)

/** One UI's own font on Samsung phones ("sec"), the system font elsewhere. */
private val OneUi = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { Font(DeviceFontFamilyName("sec"), it) },
)

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, tracking: Float = 0f) =
    TextStyle(fontFamily = OneUi, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = tracking.sp)

private val typography = Typography(
    displaySmall = style(36, 44, FontWeight.SemiBold, -0.6f),
    headlineLarge = style(36, 44, FontWeight.SemiBold, -0.6f), // expanded page title
    headlineMedium = style(28, 34, FontWeight.Bold, -0.4f),
    headlineSmall = style(22, 28, FontWeight.SemiBold, -0.2f),
    titleLarge = style(20, 26, FontWeight.SemiBold), // collapsed page title
    titleMedium = style(17, 22, FontWeight.SemiBold),
    titleSmall = style(17, 22), // list row title
    bodyLarge = style(16, 22),
    bodyMedium = style(15, 20),
    bodySmall = style(13, 18),
    labelLarge = style(15, 20, FontWeight.SemiBold),
    labelMedium = style(14, 19, FontWeight.SemiBold), // section header
    labelSmall = style(11, 14, FontWeight.Medium), // bottom bar
)

private val shapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** Pressed things darken or lighten evenly; no ripple. Also shown for keyboard focus. */
private object PressHighlight : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = HighlightNode(interactionSource)
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 1

    private class HighlightNode(private val source: InteractionSource) : Modifier.Node(), DrawModifierNode {
        private var presses = 0
        private var focused = false

        override fun onAttach() {
            coroutineScope.launch {
                source.interactions.collect {
                    when (it) {
                        is PressInteraction.Press -> presses++
                        is PressInteraction.Release, is PressInteraction.Cancel -> presses--
                        is FocusInteraction.Focus -> focused = true
                        is FocusInteraction.Unfocus -> focused = false
                    }
                    invalidateDraw()
                }
            }
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            if (presses > 0 || focused) drawRect(Color.Gray.copy(alpha = 0.22f))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XyncTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) dark else light, typography = typography, shapes = shapes) {
        CompositionLocalProvider(
            LocalIndication provides PressHighlight,
            LocalRippleConfiguration provides null,
            LocalContentColor provides MaterialTheme.colorScheme.onBackground,
        ) { ProvideTextStyle(MaterialTheme.typography.bodyLarge, content) }
    }

/** The app icon as the launcher shows it: the glass logo (adaptive foreground) on its dark background, in a rounded square. */
@Composable
fun XyncAppIcon(size: Dp, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(size * 0.28f)
    Box(
        modifier.size(size).clip(shape)
            .background(Brush.linearGradient(listOf(Color(0xFF2E2E2E), Color.Black)))
            .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.18f), Color.White.copy(alpha = 0.03f))), shape),
        contentAlignment = Alignment.Center,
    ) {
        // adaptive icons are 108 dp, of which the launcher shows the middle 72
        Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = "Xync", modifier = Modifier.requiredSize(size * 1.5f))
    }
}

@Composable
fun XyncLogo(size: Dp = 28.dp) {
    Image(painterResource(R.drawable.xync_logo), contentDescription = "Xync", modifier = Modifier.size(size * 389 / 302, size))
}
