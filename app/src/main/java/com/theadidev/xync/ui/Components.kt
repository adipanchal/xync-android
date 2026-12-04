package com.theadidev.xync.ui

import android.view.Gravity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBackIosNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlin.math.ceil
import kotlin.math.min

/** Background of a [Panel]; sheets raise it so panels stand out on them. */
private val LocalPanelColor = compositionLocalOf<Color?> { null }

/** A rounded group of rows. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().card(LocalPanelColor.current).then(modifier), content = content)
}

private val CardShape = RoundedCornerShape(26.dp)

/** A card's surface: raised colour, and in dark mode a faint lit edge so it doesn't melt into the black page. */
@Composable
fun Modifier.card(color: Color? = null, shape: Shape = CardShape): Modifier {
    val dark = isSystemInDarkTheme()
    return clip(shape).background(color ?: MaterialTheme.colorScheme.surfaceContainer)
        .then(if (dark) Modifier.border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.09f), Color.White.copy(alpha = 0.03f))), shape) else Modifier)
}

/** Label above a [Panel]. */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 20.dp, top = 24.dp, bottom = 8.dp),
    )
}

/** Explanation under a [Panel]. */
@Composable
fun SectionFooter(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
    )
}

/** Line between rows in a [Panel], under the text only. */
@Composable
fun RowDivider(inset: Dp = 72.dp) {
    Box(Modifier.fillMaxWidth().padding(start = inset, end = 20.dp).height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
}

/** White icon on a coloured circle, lit from the top. */
@Composable
fun IconTile(icon: ImageVector, color: Color, size: Dp = 36.dp) {
    Box(
        Modifier.size(size).clip(CircleShape).background(tileBrush(color)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(size * 0.54f))
    }
}

/** A soft pool of [color] light, brightest at [center] (fractions of the size), fading out towards the edges. */
@Composable
fun Glow(color: Color, modifier: Modifier = Modifier, center: Offset = Offset(0.5f, 0.3f), strength: Float = 1f) {
    val c by animateColorAsState(color, tween(500), label = "glow")
    val dark = isSystemInDarkTheme()
    val k = strength
    Canvas(modifier) {
        // a faint wash from the top, then most of the colour as a pool around [center], as if lit by a screen there
        drawRect(Brush.verticalGradient(0f to c.copy(alpha = (if (dark) 0.16f else 0.4f) * k), 0.6f to c.copy(alpha = (if (dark) 0.04f else 0.1f) * k), 1f to Color.Transparent))
        val at = Offset(size.width * center.x, size.height * center.y)
        val r = size.width * 0.72f
        drawCircle(Brush.radialGradient(0f to c.copy(alpha = 0.62f * k), 0.4f to c.copy(alpha = 0.26f * k), 0.75f to c.copy(alpha = 0.06f * k), 1f to Color.Transparent,
            center = at, radius = r), r, at)
    }
}

/** The colour of the glow behind a Mac: its wallpaper's colour, Xync's violet without one, grey while not connected. */
@Composable
fun macGlowColor(wallpaper: ImageBitmap?, lit: Boolean): Color {
    val tint = remember(wallpaper) { wallpaper?.let { runCatching { WallpaperTint.of(it) }.getOrNull() } ?: Brand.Tint }
    val dark = isSystemInDarkTheme()
    // on black, a bright clean colour at low opacity reads as light; a dark one (olive, brown) reads as mud
    val shown = if (lit) WallpaperTint(tint.hue, min(tint.saturation * 1.25f, 0.85f)) else WallpaperTint(tint.hue, 0f)
    return if (dark) shown.color(if (lit) 0.95f else 0.45f) else shown.pastel(if (lit) 1.6f else 0f).let { lerp(it, Color(0xFFDADAE2), if (lit) 0f else 1f) }
}

/** A small capsule: status dot or icon, then a word or two. */
@Composable
fun StatusChip(text: String, dot: Color? = null, icon: ImageVector? = null, pulsing: Boolean = false) {
    val dark = isSystemInDarkTheme()
    Row(
        Modifier.clip(CircleShape).background(if (dark) Color.White.copy(alpha = 0.1f) else Color.Black.copy(alpha = 0.06f))
            .padding(start = 10.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dot != null) PulsingDot(dot, 8.dp, pulsing)
        if (icon != null) Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(7.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f), maxLines = 1)
    }
}

/** A ring that fills up as [progress] goes from 0 to 1, in Xync's violet (green once full). */
@Composable
fun ProgressRing(progress: Float, size: Dp, stroke: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit = {}) {
    val p by animateFloatAsState(progress.coerceIn(0f, 1f), tween(700), label = "ring")
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = stroke.toPx()
            val box = Size(this.size.width - w, this.size.height - w)
            drawArc(track, 0f, 360f, false, Offset(w / 2, w / 2), box, style = Stroke(w))
            val brush = if (p >= 1f) SolidColor(StatusGreen) else Brush.sweepGradient(listOf(Brand.Light, Brand.Deep, Brand.Light))
            rotate(-90f) { drawArc(brush, 0f, 360f * p, false, Offset(w / 2, w / 2), box, style = Stroke(w, cap = StrokeCap.Round)) }
        }
        content()
    }
}

/** A dot that gently pulses (searching / connecting). */
@Composable
fun PulsingDot(color: Color, size: Dp = 10.dp, pulsing: Boolean = true) {
    if (!pulsing) { Box(Modifier.size(size).clip(CircleShape).background(color)); return }
    val t = rememberInfiniteTransition(label = "pulse")
    val a by t.animateFloat(1f, 0.25f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "alpha")
    Box(Modifier.size(size).graphicsLayer { alpha = a }.clip(CircleShape).background(color))
}

/** The standard list row: icon, title, its current value in blue or an explanation under it, and a control on the right. */
@Composable
fun ListRow(
    icon: ImageVector,
    color: Color,
    title: String,
    subtitle: String? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }.heightIn(min = 64.dp)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(icon, color)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (value != null) Text(value, style = MaterialTheme.typography.bodySmall, color = if (value == "Off") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
        }
        if (trailing != null) { Spacer(Modifier.width(12.dp)); trailing() }
    }
}

/** One step of a checklist: done = green tick, otherwise a button. */
@Composable
fun SetupStepRow(icon: ImageVector, color: Color, title: String, why: String, done: Boolean, button: String, onClick: () -> Unit) {
    ListRow(icon, color, title, why) {
        if (done) DoneMark() else PillButton(button, onClick = onClick)
    }
}

/** A filled green circle with a tick. */
@Composable
fun DoneMark(size: Dp = 26.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(tileBrush(StatusGreen)), contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.Check, "Done", tint = Color.White, modifier = Modifier.size(size * 0.62f))
    }
}

@Composable
fun ProgressLine(progress: Float, modifier: Modifier = Modifier) {
    val p by animateFloatAsState(progress.coerceIn(0f, 1f), label = "progress")
    Box(modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
        Box(Modifier.fillMaxWidth(p).height(4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
    }
}

// ---------------------------------------------------------------- controls

/** The full-width main button, in Xync's violet. */
@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, icon: ImageVector? = null, onClick: () -> Unit) {
    Row(
        modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.4f).clip(CircleShape).background(Brand.Gradient)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, tint = Color.White, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium, color = Color.White, textAlign = TextAlign.Center)
    }
}

/** A wide button in a soft tint of [color] ([glass]: solid white with black text, for buttons on a coloured card). */
@Composable
fun TonalButton(
    text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary, icon: ImageVector? = null, glass: Boolean = false,
    glassContent: Color = Color.Black, onClick: () -> Unit,
) {
    val fill = if (!glass) tonal(color) else Color.White
    val content = if (!glass) color else glassContent
    Row(
        modifier.clip(CircleShape).background(fill).clickable(role = Role.Button, onClick = onClick).heightIn(min = 46.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, tint = content, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1)
    }
}

/** Small button in a soft tint of the accent ("Allow"). */
@Composable
fun PillButton(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary, onClick: () -> Unit) {
    Box(
        modifier.minimumInteractiveComponentSize().clip(CircleShape).background(tonal(color))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = MaterialTheme.typography.labelLarge, color = color, maxLines = 1) }
}

/** Plain coloured text that can be tapped. */
@Composable
fun LinkButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color = MaterialTheme.colorScheme.primary, onClick: () -> Unit) {
    Text(
        text, style = MaterialTheme.typography.bodyLarge, color = color,
        modifier = modifier.alpha(if (enabled) 1f else 0.35f).clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 12.dp),
    )
}

@Composable
fun XSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val track by animateColorAsState(if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest, label = "track")
    val x by animateDpAsState(if (checked) 25.dp else 3.dp, label = "thumb")
    Box(
        Modifier.minimumInteractiveComponentSize()
            .toggleable(checked, remember { MutableInteractionSource() }, indication = null, role = Role.Switch, onValueChange = onCheckedChange)
            .size(50.dp, 28.dp).clip(CircleShape).background(track),
        contentAlignment = Alignment.CenterStart,
    ) { Box(Modifier.offset(x = x).size(22.dp).background(Color.White, CircleShape)) }
}

/** The round mark in front of a single choice. */
@Composable
fun RadioMark(selected: Boolean) {
    val color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Box(Modifier.size(22.dp).border(2.dp, color, CircleShape), contentAlignment = Alignment.Center) {
        if (selected) Box(Modifier.size(12.dp).background(color, CircleShape))
    }
}

@Composable
fun XTextField(value: String, onChange: (String) -> Unit, placeholder: String, keyboardType: KeyboardType = KeyboardType.Uri) {
    val style = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface)
    BasicTextField(
        value, onChange, singleLine = true, textStyle = style, cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType), modifier = Modifier.fillMaxWidth(),
    ) { field ->
        Box(Modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f)).padding(horizontal = 14.dp, vertical = 13.dp)) {
            if (value.isEmpty()) Text(placeholder, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
            field()
        }
    }
}

// ---------------------------------------------------------------- alerts and sheets

class AlertAction(val text: String, val enabled: Boolean = true, val destructive: Boolean = false, val onClick: () -> Unit)

/** A dialog at the bottom of the screen, in reach of the thumb ([centered] for progress), with flat buttons side by side. */
@Composable
fun XAlert(
    title: String,
    onDismiss: () -> Unit,
    confirm: AlertAction,
    cancel: AlertAction? = null,
    dismissable: Boolean = true,
    centered: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Dialog(onDismiss, DialogProperties(dismissOnBackPress = dismissable, dismissOnClickOutside = dismissable, usePlatformDefaultWidth = false)) {
        (LocalView.current.parent as? DialogWindowProvider)?.window?.let { w ->
            SideEffect { w.setGravity(if (centered) Gravity.CENTER else Gravity.BOTTOM) }
        }
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 12.dp).widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(28.dp))
                .background(if (isSystemInDarkTheme()) colors.surfaceContainerHigh else colors.surfaceContainer),
        ) {
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(top = 24.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
                CompositionLocalProvider(LocalContentColor provides colors.onSurface) { ProvideTextStyle(MaterialTheme.typography.bodyLarge) { content() } }
            }
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (cancel != null) {
                    DialogButton(cancel, Modifier.weight(1f))
                    Box(Modifier.size(1.dp, 16.dp).background(colors.outline.copy(alpha = 0.5f)))
                }
                DialogButton(confirm, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun DialogButton(a: AlertAction, modifier: Modifier) {
    Box(
        modifier.alpha(if (a.enabled) 1f else 0.4f).clip(RoundedCornerShape(18.dp)).clickable(enabled = a.enabled, role = Role.Button, onClick = a.onClick)
            .heightIn(min = 48.dp).padding(8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(a.text, style = MaterialTheme.typography.titleMedium, color = if (a.destructive) StatusRed else MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center) }
}

/** A command to type on a computer. */
@Composable
fun CommandText(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f)).padding(12.dp),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.surfaceContainerLow, contentColor = colors.onSurface, shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp),
        dragHandle = { Box(Modifier.padding(top = 8.dp, bottom = 16.dp).size(36.dp, 5.dp).clip(CircleShape).background(colors.outline)) },
    ) {
        CompositionLocalProvider(LocalPanelColor provides if (isSystemInDarkTheme()) colors.surfaceContainerHigh else colors.surfaceContainer) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
        }
    }
}

// ---------------------------------------------------------------- pages

/**
 * A One UI page: the title sits large and centred in the upper viewing area, so the content starts within reach,
 * and moves into the bar at the top when scrolled. With [showTitle] off the page brings its own viewing area.
 * [glow] lights the top of the page in that colour; [header] goes above the big title.
 */
@Composable
fun TabPage(
    title: String,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    bottomSpace: Dp = 112.dp,
    showTitle: Boolean = true,
    glow: Color? = null,
    header: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val viewing = (LocalConfiguration.current.screenHeightDp * 0.24f).coerceIn(96f, 230f).dp
    val threshold = with(LocalDensity.current) { (if (showTitle) viewing * 0.6f else 190.dp).toPx() }
    val collapsed by remember(threshold) { derivedStateOf { scroll.value > threshold } }
    val bar by animateFloatAsState(if (collapsed) 1f else 0f, tween(180), label = "bar")
    val colors = MaterialTheme.colorScheme
    val coverAfter = with(LocalDensity.current) { 24.dp.toPx() }
    Box(Modifier.fillMaxSize().background(colors.background)) {
        if (glow != null) Glow(glow, Modifier.fillMaxWidth().height(560.dp).graphicsLayer { translationY = -scroll.value.toFloat() })
        Column(Modifier.fillMaxSize().verticalScroll(scroll).statusBarsPadding().padding(horizontal = 12.dp)) {
            if (showTitle) {
                Column(
                    Modifier.fillMaxWidth().padding(top = 40.dp).heightIn(min = viewing).graphicsLayer { alpha = (1f - scroll.value / threshold).coerceIn(0f, 1f) }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (header != null) { header(); Spacer(Modifier.height(18.dp)) }
                    Text(title, style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center)
                    if (subtitle != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                    }
                }
            } else Spacer(Modifier.height(24.dp))
            content()
            Spacer(Modifier.height(bottomSpace).navigationBarsPadding())
        }
        // Content never shows behind the clock and status icons (the glow may, until the page scrolls).
        Box(Modifier.fillMaxWidth().drawBehind {
            drawRect(colors.background.copy(alpha = if (glow == null) 1f else (scroll.value / coverAfter).coerceIn(0f, 1f)))
        }.statusBarsPadding())
        Row(
            Modifier.fillMaxWidth().background(colors.background.copy(alpha = bar)).statusBarsPadding().height(if (onBack != null) 60.dp else 56.dp * bar)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) { BackButton(onBack); Spacer(Modifier.width(12.dp)) } else Spacer(Modifier.width(12.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.alpha(bar))
        }
    }
}

/** Floating round back button. */
@Composable
fun BackButton(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier.size(48.dp).padding(2.dp).clip(CircleShape).background(colors.surfaceContainer).clickable(role = Role.Button, onClickLabel = "Back", onClick = onBack),
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Rounded.ArrowBackIosNew, "Back", tint = colors.onSurface, modifier = Modifier.size(18.dp)) }
}

/** A MacBook: the hero on Home. Its screen shows the Mac's own [wallpaper] (or a drawn one) when connected and goes dark otherwise. */
@Composable
fun MacBook(connected: Boolean, wallpaper: ImageBitmap?, modifier: Modifier = Modifier) {
    val glow by animateFloatAsState(if (connected) 1f else 0f, tween(600), label = "screen")
    Canvas(modifier.widthIn(max = 260.dp).fillMaxWidth().aspectRatio(1.7f)) {
        val w = size.width
        val lidW = w * 0.80f; val lidH = lidW * 0.645f; val x = (w - lidW) / 2
        val r = lidW * 0.042f; val bezel = lidW * 0.018f
        // soft shadow on the "table"
        val floor = lidH + lidW * 0.036f
        withTransform({ scale(1f, 0.07f, Offset(w / 2, floor)) }) {
            drawCircle(Brush.radialGradient(listOf(Color.Black.copy(alpha = 0.45f), Color.Black.copy(alpha = 0.12f), Color.Transparent), Offset(w / 2, floor), w * 0.5f),
                w * 0.5f, Offset(w / 2, floor))
        }
        // lid: aluminium edge
        drawRoundRect(Brush.verticalGradient(listOf(Color(0xFFC4C4CA), Color(0xFF75757B)), 0f, lidH), Offset(x, 0f), Size(lidW, lidH + r), CornerRadius(r))
        drawRoundRect(Color(0xFF050506), Offset(x + 1.dp.toPx(), 1.dp.toPx()), Size(lidW - 2.dp.toPx(), lidH + r), CornerRadius(r))
        val screen = Rect(x + bezel, bezel, x + lidW - bezel, lidH - bezel)
        val shape = Path().apply { addRoundRect(RoundRect(screen, CornerRadius(r * 0.6f))) }
        clipPath(shape) {
            drawRect(Color(0xFF161618), screen.topLeft, screen.size)
            if (wallpaper != null) {
                // fills the screen like on the Mac: centred, the overflow cut off
                val k = minOf(wallpaper.width / screen.width, wallpaper.height / screen.height)
                val sw = (screen.width * k).toInt().coerceIn(1, wallpaper.width); val sh = (screen.height * k).toInt().coerceIn(1, wallpaper.height)
                drawImage(wallpaper, IntOffset((wallpaper.width - sw) / 2, (wallpaper.height - sh) / 2), IntSize(sw, sh),
                    IntOffset(screen.left.toInt(), screen.top.toInt()), IntSize(ceil(screen.width).toInt() + 1, ceil(screen.height).toInt() + 1),
                    alpha = glow, filterQuality = FilterQuality.Medium)
                return@clipPath
            }
            drawRect(Brush.linearGradient(listOf(Color(0xFF0B1E4B), Color(0xFF2B59C3), Color(0xFF8FB8F0)), screen.bottomLeft, screen.topRight), screen.topLeft, screen.size, alpha = glow)
            fun wave(y0: Float, y1: Float, c0: Color, c1: Color) {
                val p = Path().apply {
                    moveTo(screen.left, screen.top + screen.height * y0)
                    cubicTo(screen.left + screen.width * 0.35f, screen.top + screen.height * (y0 - 0.35f), screen.left + screen.width * 0.55f, screen.top + screen.height * (y1 + 0.4f),
                        screen.right, screen.top + screen.height * y1)
                    lineTo(screen.right, screen.bottom); lineTo(screen.left, screen.bottom); close()
                }
                drawPath(p, Brush.linearGradient(listOf(c0, c1), screen.bottomLeft, screen.centerRight), alpha = glow)
            }
            wave(0.62f, 0.22f, Color(0xFF12245E), Color(0xFF6F8FE8))
            wave(0.85f, 0.48f, Color(0xFF0A1238), Color(0xFF3E5FCB))
            wave(1.1f, 0.78f, Color(0xFF050A22), Color(0xFF1F3791))
        }
        // notch
        val notchW = lidW * 0.13f
        drawRoundRect(Color(0xFF050506), Offset(w / 2 - notchW / 2, bezel * 0.5f), Size(notchW, bezel * 0.5f + lidW * 0.022f), CornerRadius(lidW * 0.012f))
        // base
        val baseH = lidW * 0.036f
        val base = Path().apply {
            moveTo(w * 0.01f, lidH); lineTo(w * 0.99f, lidH)
            cubicTo(w * 0.99f, lidH + baseH * 0.8f, w * 0.965f, lidH + baseH, w * 0.93f, lidH + baseH)
            lineTo(w * 0.07f, lidH + baseH)
            cubicTo(w * 0.035f, lidH + baseH, w * 0.01f, lidH + baseH * 0.8f, w * 0.01f, lidH); close()
        }
        drawPath(base, Brush.verticalGradient(listOf(Color(0xFFD9D9DE), Color(0xFF8E8E94)), lidH, lidH + baseH))
        val lipW = lidW * 0.17f
        drawRoundRect(Color(0xFF9A9AA0), Offset(w / 2 - lipW / 2, lidH - baseH * 0.3f), Size(lipW, baseH * 0.7f), CornerRadius(baseH * 0.35f))
        drawRect(Color(0xFF050506), Offset(x + r, lidH - baseH * 0.3f), Size(lidW - 2 * r, baseH * 0.3f))
    }
}
