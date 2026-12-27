package com.ncmconverter.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Palette lifted from the prototype's CSS variables (light + dark themes) plus a few derived
 * tokens (warning colour, badge pairs, placeholder gradient).
 */
@Immutable
data class AppColors(
    val isDark: Boolean,
    val bg: Color,
    val fg: Color,
    val muted: Color,
    val line: Color,
    val low: Color,
    val primary: Color,
    val bright: Color,
    val pale: Color,
    val danger: Color,
    val ok: Color,
    val warning: Color,
    val mp3Fg: Color,
    val mp3Bg: Color,
    val flacFg: Color,
    val flacBg: Color,
    val ring: Color,
    val switchOff: Color,
    val scrim: Color,
    val placeholderStart: Color,
    val placeholderMid: Color,
    val placeholderEnd: Color,
    val placeholderIcon: Color,
)

val LightColors = AppColors(
    isDark = false,
    bg = Color(0xFFFFFFFF),
    fg = Color(0xFF181E30),
    muted = Color(0xFF727D90),
    line = Color(0xFFE9EDF3),
    low = Color(0xFFF3F6FB),
    primary = Color(0xFF235DEF),
    bright = Color(0xFF2865FC),
    pale = Color(0xFFECF2FF),
    danger = Color(0xFFD63743),
    ok = Color(0xFF009A73),
    warning = Color(0xFFAE6B04),
    mp3Fg = Color(0xFFAA6216),
    mp3Bg = Color(0xFFFFF4DF),
    flacFg = Color(0xFF008265),
    flacBg = Color(0xFFE2F7F1),
    ring = Color(0xFFAEBACF),
    switchOff = Color(0xFFA6AFC2),
    scrim = Color(0x660D163F),
    placeholderStart = Color(0xFFE7EEFD),
    placeholderMid = Color(0xFFDEE8FA),
    placeholderEnd = Color(0xFFEAE4FB),
    placeholderIcon = Color(0xFF235DEF),
)

val DarkColors = AppColors(
    isDark = true,
    bg = Color(0xFF171C28),
    fg = Color(0xFFF3F6FF),
    muted = Color(0xFFA0ADC6),
    line = Color(0xFF2B3243),
    low = Color(0xFF222A3A),
    primary = Color(0xFF8FB2FF),
    bright = Color(0xFF3068FA),
    pale = Color(0xFF233553),
    danger = Color(0xFFFF828E),
    ok = Color(0xFF5AD8B4),
    warning = Color(0xFFFFCC72),
    mp3Fg = Color(0xFFFFD189),
    mp3Bg = Color(0xFF433724),
    flacFg = Color(0xFF71DEC6),
    flacBg = Color(0xFF153E3A),
    ring = Color(0xFFAEBACF),
    switchOff = Color(0xFFA6AFC2),
    scrim = Color(0x660D163F),
    placeholderStart = Color(0xFF25314E),
    placeholderMid = Color(0xFF2B3656),
    placeholderEnd = Color(0xFF34305A),
    placeholderIcon = Color(0xFF8FB2FF),
)

val LocalAppColors = staticCompositionLocalOf { LightColors }

/** Text helper with the prototype's defaults (system sans-serif, custom colour/size/weight). */
@Composable
fun Txt(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = LocalAppColors.current.fg,
    size: TextUnit = 14.sp,
    weight: FontWeight = FontWeight.W400,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified,
    textAlign: TextAlign? = null,
    maxLines: Int = Int.MAX_VALUE,
    fontFeatureSettings: String? = null,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(
            color = color,
            fontSize = size,
            fontWeight = weight,
            letterSpacing = letterSpacing,
            lineHeight = lineHeight,
            textAlign = textAlign ?: TextAlign.Start,
            fontFeatureSettings = fontFeatureSettings,
        ),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun AppIcon(
    @DrawableRes id: Int,
    tint: Color = LocalAppColors.current.fg,
    size: Dp = 21.dp,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    Image(
        painter = painterResource(id),
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        colorFilter = ColorFilter.tint(tint),
    )
}

/**
 * Touch feedback copied from the prototype's `button:active { transform: scale(.975); opacity: .76 }`
 * and `button:disabled { opacity: .42 }`, without pulling in a ripple library.
 */
@Composable
fun Modifier.pressable(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val active = enabled && pressed
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (active) 0.975f else 1f,
        animationSpec = tween(90),
        label = "pressScale",
    )
    val alpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = when {
            !enabled -> 0.42f
            active -> 0.76f
            else -> 1f
        },
        animationSpec = tween(90),
        label = "pressAlpha",
    )
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            this.alpha = alpha
            transformOrigin = TransformOrigin.Center
        }
        .clickable(
            interactionSource = interaction,
            indication = null,
            enabled = enabled,
            onClick = onClick,
        )
}

/** Plain clickable without press animation (scrim, sheet rows that handle their own feedback). */
@Composable
fun Modifier.tap(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    return clickable(
        interactionSource = interaction,
        indication = null,
        enabled = enabled,
        onClick = onClick,
    )
}

/** The prototype's 1.3s linear spinner (used for "转换中" and the import busy banner). */
@Composable
fun SpinningIcon(
    @DrawableRes id: Int,
    tint: Color,
    size: Dp,
    modifier: Modifier = Modifier,
    durationMillis: Int = 1300,
) {
    val transition = rememberInfiniteTransition(label = "spinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = durationMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "spinnerAngle",
    )
    AppIcon(
        id = id,
        tint = tint,
        size = size,
        modifier = modifier.graphicsLayer { rotationZ = angle },
    )
}
