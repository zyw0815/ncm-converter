package com.ncmconverter.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ncmconverter.app.R
import com.ncmconverter.app.ToastMessage

enum class AppButtonKind { PRIMARY, SECONDARY, DESTRUCTIVE }

private val ButtonShape = RoundedCornerShape(17.dp)

/** The prototype's primary / secondary / destructive footer & sheet buttons. */
@Composable
fun AppButton(
    text: String,
    modifier: Modifier = Modifier,
    kind: AppButtonKind = AppButtonKind.PRIMARY,
    height: Dp = 53.dp,
    fontSize: TextUnit = 16.sp,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
    iconSize: Dp = 21.dp,
    onClick: () -> Unit,
) {
    val c = LocalAppColors.current
    val bg = when (kind) {
        AppButtonKind.PRIMARY -> c.bright
        AppButtonKind.SECONDARY -> c.pale
        AppButtonKind.DESTRUCTIVE -> c.danger.copy(alpha = 0.09f)
    }
    val fg = when (kind) {
        AppButtonKind.PRIMARY -> Color.White
        AppButtonKind.SECONDARY -> c.primary
        AppButtonKind.DESTRUCTIVE -> c.danger
    }
    val base = modifier.fillMaxWidth().height(height)
    val withShadow = if (kind == AppButtonKind.PRIMARY) {
        base.shadow(
            elevation = 7.dp,
            shape = ButtonShape,
            clip = false,
            ambientColor = c.bright.copy(alpha = 0.20f),
            spotColor = c.bright.copy(alpha = 0.42f),
        )
    } else {
        base
    }
    Row(
        // pressable comes before background so the press/disabled alpha (graphicsLayer) covers the
        // whole pill — background included — matching the prototype's `button:disabled{opacity:.42}`.
        modifier = withShadow
            .clip(ButtonShape)
            .pressable(enabled = enabled, onClick = onClick)
            .background(bg)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            AppIcon(id = icon, tint = fg, size = iconSize)
            Spacer(Modifier.width(9.dp))
        }
        Txt(text = text, color = fg, size = fontSize, weight = FontWeight.W600, maxLines = 1)
    }
}

/** Text-only action in the toolbar / page header / link rows (primary coloured, 48dp touch target). */
@Composable
fun LinkButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = LocalAppColors.current.primary,
    size: TextUnit = 14.sp,
    weight: FontWeight = FontWeight.W500,
    enabled: Boolean = true,
    minHeight: Dp = 48.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 5.dp),
    @DrawableRes icon: Int? = null,
    iconSize: Dp = 16.dp,
    iconAtEnd: Boolean = false,
) {
    Row(
        modifier = modifier
            .heightIn(min = minHeight)
            .pressable(enabled = enabled, onClick = onClick)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null && !iconAtEnd) {
            AppIcon(id = icon, tint = color, size = iconSize)
            Spacer(Modifier.width(4.dp))
        }
        Txt(text = text, color = color, size = size, weight = weight, maxLines = 1)
        if (icon != null && iconAtEnd) {
            Spacer(Modifier.width(4.dp))
            AppIcon(id = icon, tint = color, size = iconSize)
        }
    }
}

/** 46x48 header icon button, 22dp line icon. */
@Composable
fun HeaderIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color = LocalAppColors.current.fg,
    iconSize: Dp = 22.dp,
) {
    Box(
        modifier = Modifier
            .size(46.dp, 48.dp)
            .pressable(onClick = onClick)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            },
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(id = icon, tint = tint, size = iconSize, contentDescription = contentDescription)
    }
}

/** 36x36 pale rounded square with the primary line icon (settings rows). */
@Composable
fun ToolIcon(@DrawableRes icon: Int, modifier: Modifier = Modifier, tint: Color = LocalAppColors.current.primary) {
    val c = LocalAppColors.current
    Box(
        modifier = modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(c.pale),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(id = icon, tint = tint, size = 21.dp)
    }
}

/** Visual-only switch (the whole row is the click target, like the prototype's `<button role=switch>`). */
@Composable
fun AppSwitch(checked: Boolean, modifier: Modifier = Modifier) {
    val c = LocalAppColors.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) c.bright else c.switchOff,
        animationSpec = tween(180),
        label = "switchTrack",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 17.dp else 0.dp,
        animationSpec = tween(180),
        label = "switchThumb",
    )
    Box(
        modifier = modifier
            .size(43.dp, 26.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(trackColor)
            .padding(3.dp),
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(20.dp)
                .shadow(
                    elevation = 2.dp,
                    shape = CircleShape,
                    clip = false,
                    ambientColor = Color(0x2025324A),
                    spotColor = Color(0x3325324A),
                )
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

/**
 * Segmented control (覆盖/重命名/跳过, 内嵌歌词/外嵌 LRC, 歌曲/公开歌单).
 * Disabled: the active segment stays fully opaque (matching the prototype's WAV lock), others fade.
 */
@Composable
fun Segmented(
    options: List<String>,
    active: Int,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalAppColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.low)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEachIndexed { index, label ->
            val isActive = index == active
            val shape = RoundedCornerShape(11.dp)
            val base = Modifier.weight(1f).height(40.dp)
            val withShadow = if (isActive) {
                base.shadow(
                    elevation = 2.dp,
                    shape = shape,
                    clip = false,
                    ambientColor = Color(0x14172754),
                    spotColor = Color(0x1F172754),
                )
            } else {
                base
            }
            Box(
                modifier = withShadow
                    .clip(shape)
                    .background(if (isActive) c.bg else Color.Transparent)
                    .then(
                        if (enabled) {
                            Modifier.pressable(onClick = { onSelect(index) })
                        } else {
                            Modifier.alpha(if (isActive) 1f else 0.42f)
                        },
                    )
                    .semantics {
                        selected = isActive
                        role = Role.Tab
                    },
                contentAlignment = Alignment.Center,
            ) {
                Txt(
                    text = label,
                    color = if (isActive) c.primary else c.muted,
                    size = 14.sp,
                    weight = if (isActive) FontWeight.W600 else FontWeight.W500,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 22dp circular multi-select ring. */
@Composable
fun Ring(checked: Boolean, modifier: Modifier = Modifier) {
    val c = LocalAppColors.current
    Box(
        modifier = modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(if (checked) c.bright else Color.Transparent)
            .then(if (checked) Modifier else Modifier.border(1.6.dp, c.ring, CircleShape)),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            AppIcon(id = R.drawable.ic_check_bold, tint = Color.White, size = 15.dp)
        }
    }
}

/** Cover art (real JPEG bytes decoded to a bitmap) or the prototype's gradient + music-note placeholder. */
@Composable
fun CoverBox(bitmap: ImageBitmap?, size: Dp = 50.dp, radius: Dp = 10.dp, modifier: Modifier = Modifier) {
    val c = LocalAppColors.current
    val shape = RoundedCornerShape(radius)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(Brush.linearGradient(listOf(c.placeholderStart, c.placeholderMid, c.placeholderEnd))),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            )
        } else {
            AppIcon(id = R.drawable.ic_music, tint = c.placeholderIcon.copy(alpha = 0.62f), size = size * 0.45f)
        }
    }
}

/** NCM (blue) / MP3 (orange) / FLAC (green) format badge. */
@Composable
fun FormatBadge(kind: String, modifier: Modifier = Modifier) {
    val c = LocalAppColors.current
    val (fg, bg) = when (kind.uppercase()) {
        "MP3" -> c.mp3Fg to c.mp3Bg
        "FLAC" -> c.flacFg to c.flacBg
        else -> c.primary to c.pale
    }
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 38.dp)
            .height(19.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(bg)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Txt(
            text = kind,
            color = fg,
            size = 10.sp,
            weight = FontWeight.W700,
            letterSpacing = 0.25.sp,
            maxLines = 1,
        )
    }
}

/** The little bordered "词" chip shown when a local LRC is paired and lyrics are enabled. */
@Composable
fun LyricTag(modifier: Modifier = Modifier) {
    val c = LocalAppColors.current
    Box(
        modifier = modifier
            .height(16.dp)
            .clip(RoundedCornerShape(4.dp))
            .border(1.dp, c.primary.copy(alpha = 0.35f), RoundedCornerShape(4.dp))
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Txt(text = "词", color = c.primary, size = 10.sp, weight = FontWeight.W500, lineHeight = 14.sp, maxLines = 1)
    }
}

/** Label/value row used by the info, result and download sheets (`.meta`). */
@Composable
fun MetaRow(label: String, value: String, modifier: Modifier = Modifier) {
    val c = LocalAppColors.current
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 42.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Txt(text = label, color = c.muted, size = 14.sp, maxLines = 1)
        Spacer(Modifier.width(10.dp))
        Txt(
            text = value,
            modifier = Modifier.weight(1f),
            color = c.fg,
            size = 14.sp,
            weight = FontWeight.W500,
            textAlign = TextAlign.End,
        )
    }
}

/** Rounded input field matching `.inp` (light `low` fill, 1dp `line` border, 45–50dp tall). */
@Composable
fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    height: Dp = 45.dp,
    maxLength: Int = Int.MAX_VALUE,
    imeAction: ImeAction = ImeAction.Done,
    onImeAction: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    val c = LocalAppColors.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(12.dp)
    BasicTextField(
        value = value,
        onValueChange = { if (enabled) onValueChange(it.take(maxLength)) },
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = true,
        textStyle = TextStyle(color = c.fg, fontSize = 15.sp, fontWeight = FontWeight.W400),
        cursorBrush = SolidColor(c.primary),
        interactionSource = interaction,
        keyboardOptions = KeyboardOptions(imeAction = imeAction),
        keyboardActions = KeyboardActions(
            onDone = { onImeAction?.invoke() },
            onGo = { onImeAction?.invoke() },
            onSearch = { onImeAction?.invoke() },
            onSend = { onImeAction?.invoke() },
        ),
        decorationBox = { inner ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(height)
                    .clip(shape)
                    .background(c.low)
                    .border(1.dp, if (focused) c.primary else c.line, shape)
                    .padding(horizontal = 13.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Txt(text = placeholder, color = c.muted, size = 15.sp, maxLines = 1)
                }
                inner()
            }
        },
    )
}

/** Full-width 1dp divider in the theme's line colour. */
@Composable
fun LineDivider(modifier: Modifier = Modifier) {
    val c = LocalAppColors.current
    Box(modifier = modifier.fillMaxWidth().height(1.dp).background(c.line))
}

/** Dark pill toast that floats above the footer, auto-hidden by the ViewModel after 2.1s. */
@Composable
fun ToastHost(toast: ToastMessage?, modifier: Modifier = Modifier) {
    val c = LocalAppColors.current
    // Keep the last text around so the exit fade isn't empty.
    var lastText by remember { androidx.compose.runtime.mutableStateOf("") }
    if (toast != null) lastText = toast.text
    AnimatedVisibility(
        visible = toast != null,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(160)),
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 88.dp)
                .widthIn(max = 360.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(c.fg)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            Txt(
                text = lastText,
                color = c.bg,
                size = 13.sp,
                weight = FontWeight.W400,
                textAlign = TextAlign.Center,
                maxLines = 4,
            )
        }
    }
}
