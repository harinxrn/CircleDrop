package com.dropit.sender.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

fun animDurationMs(context: Context, baseMs: Int): Int {
    val scale = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }.getOrDefault(1f)
    return if (scale <= 0f) 0 else (baseMs * scale).toInt().coerceIn(0, 300)
}

@Composable
fun GroupedCard(
    modifier: Modifier = Modifier,
    surfaceColor: Color = CircleDropColors.Surface1,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleDropShapes.Card)
            .background(surfaceColor)
            .border(1.dp, CircleDropColors.Border, CircleDropShapes.Card),
        content = content,
    )
}

@Composable
fun HairlineDivider(insetStart: Boolean = false) {
    HorizontalDivider(
        modifier = Modifier.padding(start = if (insetStart) 72.dp else 0.dp),
        thickness = 1.dp,
        color = CircleDropColors.Border,
    )
}

@Composable
fun SectionLabel(
    text: String,
    trailing: String? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text.uppercase(),
            style = CircleDropType.SectionLabel,
        )
        if (!trailing.isNullOrBlank()) {
            Text(
                text = trailing,
                style = CircleDropType.Secondary,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DeviceRow(
    alias: String,
    statusText: String,
    online: Boolean,
    selected: Boolean = false,
    trailingText: String? = null,
    icon: ImageVector = CircleDropIcons.forDeviceAlias(alias),
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onMoreClick: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val bg = when {
        pressed -> CircleDropColors.Surface3
        selected -> CircleDropColors.Surface2
        else -> Color.Transparent
    }
    val rowTalkBack = buildString {
        if (selected) append("Selected, ") else append("Select ")
        append(alias)
        append(", ")
        append(statusText)
        if (online) append(", online")
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CircleDropSpacing.DeviceRowMinHeight)
            .background(bg)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(start = 16.dp, end = if (onMoreClick != null) 4.dp else 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .semantics(mergeDescendants = true) {
                    contentDescription = rowTalkBack
                    role = Role.Button
                    this.selected = selected
                }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(CircleDropSpacing.IconBoxSize)
                    .clip(CircleDropShapes.IconBox)
                    .background(if (selected) CircleDropColors.Surface3 else CircleDropColors.Surface2)
                    .border(
                        1.dp,
                        if (selected) CircleDropColors.TextPrimary.copy(alpha = 0.7f) else CircleDropColors.Border,
                        CircleDropShapes.IconBox,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = CircleDropColors.TextPrimary,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = alias,
                    style = CircleDropType.DeviceName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (online) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleDropShapes.Pill)
                                .background(CircleDropColors.Online),
                        )
                    }
                    Text(
                        text = statusText,
                        style = CircleDropType.Secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (selected) {
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleDropShapes.Pill)
                        .background(CircleDropColors.TextPrimary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = CircleDropIcons.Check,
                        contentDescription = null,
                        tint = CircleDropColors.Canvas,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }
        Spacer(Modifier.width(4.dp))
        if (!trailingText.isNullOrBlank()) {
            Text(
                text = trailingText,
                style = CircleDropType.Secondary.copy(color = CircleDropColors.TextPrimary),
                modifier = Modifier.padding(end = 12.dp),
            )
        } else if (onMoreClick != null) {
            Box(
                modifier = Modifier
                    .size(CircleDropSpacing.MinTouchTarget)
                    .clip(CircleDropShapes.Pill)
                    .clickable(role = Role.Button, onClick = onMoreClick)
                    .semantics { contentDescription = "$alias details" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = CircleDropIcons.ChevronRight,
                    contentDescription = null,
                    tint = CircleDropColors.TextTertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            Icon(
                imageVector = CircleDropIcons.ChevronRight,
                contentDescription = null,
                tint = CircleDropColors.TextTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
fun PrimaryPillButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (enabled) CircleDropColors.PrimaryBg else CircleDropColors.Surface3
    val fg = if (enabled) CircleDropColors.PrimaryText else CircleDropColors.TextTertiary
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = CircleDropSpacing.PrimaryButtonHeight)
            .clip(CircleDropShapes.Pill)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = CircleDropType.Button.copy(color = fg),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SecondaryPillButton(
    text: String,
    destructive: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val borderColor = if (destructive) CircleDropColors.Destructive.copy(alpha = 0.55f) else CircleDropColors.Border
    val fg = when {
        !enabled -> CircleDropColors.TextTertiary
        destructive -> CircleDropColors.Destructive
        else -> CircleDropColors.TextPrimary
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = CircleDropSpacing.SecondaryButtonHeight)
            .clip(CircleDropShapes.Pill)
            .background(if (pressed) CircleDropColors.Surface2 else Color.Transparent)
            .border(1.dp, borderColor, CircleDropShapes.Pill)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 24.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = CircleDropType.Button.copy(color = fg, fontSize = 15.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

enum class AppTab(val label: String) {
    Home("Home"),
    History("History"),
    Settings("Settings"),
}

@Composable
fun FloatingTabBar(
    activeTab: AppTab,
    onSelect: (AppTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val ctx = LocalContext.current
    val dur = animDurationMs(ctx, 180)

    Row(
        modifier = modifier
            .padding(
                horizontal = CircleDropSpacing.TabBarHorizontalMargin,
                vertical = CircleDropSpacing.TabBarBottomMargin,
            )
            .fillMaxWidth()
            .heightIn(min = CircleDropSpacing.TabBarHeight)
            .clip(CircleDropShapes.Pill)
            .background(CircleDropColors.TabBarBg)
            .border(1.dp, CircleDropColors.Border, CircleDropShapes.Pill)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppTab.entries.forEach { tab ->
            val isActive = tab == activeTab
            val tint by animateColorAsState(
                targetValue = if (isActive) CircleDropColors.TextPrimary else CircleDropColors.TextTertiary,
                animationSpec = tween(dur),
                label = "tabTint",
            )
            val iconScale by animateFloatAsState(
                targetValue = if (isActive) 1f else 0.92f,
                animationSpec = tween(dur),
                label = "tabScale",
            )
            val pillBg by animateColorAsState(
                targetValue = if (isActive) CircleDropColors.Surface3 else Color.Transparent,
                animationSpec = tween(dur),
                label = "tabBg",
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = CircleDropSpacing.MinTouchTarget)
                    .clip(CircleDropShapes.Pill)
                    .background(pillBg)
                    .clickable {
                        if (!isActive) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect(tab)
                    }
                    .semantics {
                        selected = isActive
                        role = Role.Tab
                    }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = when (tab) {
                        AppTab.Home -> CircleDropIcons.Home
                        AppTab.History -> CircleDropIcons.Clock
                        AppTab.Settings -> CircleDropIcons.Settings
                    },
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier
                        .size(19.dp)
                        .scale(iconScale),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = tab.label,
                    style = CircleDropType.Secondary.copy(
                        color = tint,
                        fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                    ),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
fun EmptyState(
    title: String,
    subtitle: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 28.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleDropShapes.IconBox)
                .background(CircleDropColors.Surface1)
                .border(1.dp, CircleDropColors.Border, CircleDropShapes.IconBox),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = CircleDropIcons.BrandMark,
                contentDescription = null,
                tint = CircleDropColors.TextSecondary,
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(text = title, style = CircleDropType.ScreenTitle, textAlign = TextAlign.Center)
        Text(
            text = subtitle,
            style = CircleDropType.Secondary,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        PrimaryPillButton(text = actionLabel, onClick = onAction)
    }
}

@Composable
fun ErrorBanner(
    message: String,
    isWarning: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val accent = if (isWarning) CircleDropColors.Warning else CircleDropColors.Destructive
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleDropShapes.Card)
            .background(CircleDropColors.Surface1)
            .border(1.dp, accent.copy(alpha = 0.45f), CircleDropShapes.Card)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = CircleDropIcons.Warning,
                contentDescription = null,
                tint = accent,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(18.dp),
            )
            Text(
                text = message,
                style = CircleDropType.Body.copy(fontSize = 14.sp),
                modifier = Modifier.weight(1f),
            )
        }
        if (actionLabel != null && onAction != null) {
            SecondaryPillButton(
                text = actionLabel,
                destructive = !isWarning,
                onClick = onAction,
            )
        }
    }
}

enum class FileRowState { DONE, ACTIVE, WAITING, FAILED }

@Composable
fun FileTransferRow(
    name: String,
    sizeLabel: String,
    state: FileRowState,
    activePercent: Int? = null,
) {
    val stateDesc = when (state) {
        FileRowState.DONE -> "Done"
        FileRowState.ACTIVE -> if (activePercent != null) "$activePercent percent" else "Sending"
        FileRowState.WAITING -> "Waiting"
        FileRowState.FAILED -> "Failed"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "$name, $sizeLabel, $stateDesc"
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleDropShapes.IconBox)
                .background(CircleDropColors.Surface2)
                .border(1.dp, CircleDropColors.Border, CircleDropShapes.IconBox),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = CircleDropIcons.File,
                contentDescription = null,
                tint = CircleDropColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = middleEllipsize(name, 30),
                style = CircleDropType.Body.copy(fontSize = 15.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitleText = when {
                state == FileRowState.ACTIVE && activePercent != null -> sizeLabel.ifBlank { "Sending" }
                sizeLabel.isNotBlank() -> "$sizeLabel  $stateDesc"
                else -> stateDesc
            }
            Text(
                text = subtitleText,
                style = CircleDropType.Secondary,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(12.dp))
        when (state) {
            FileRowState.DONE -> Icon(
                imageVector = CircleDropIcons.Check,
                contentDescription = null,
                tint = CircleDropColors.Online,
                modifier = Modifier.size(18.dp),
            )
            FileRowState.ACTIVE -> if (activePercent != null) {
                Text(
                    text = "$activePercent%",
                    style = CircleDropType.Secondary.copy(color = CircleDropColors.TextPrimary),
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = CircleDropColors.Online,
                    trackColor = CircleDropColors.Border,
                )
            }
            FileRowState.WAITING -> Icon(
                imageVector = CircleDropIcons.Clock,
                contentDescription = null,
                tint = CircleDropColors.TextTertiary,
                modifier = Modifier.size(17.dp),
            )
            FileRowState.FAILED -> Icon(
                imageVector = CircleDropIcons.Warning,
                contentDescription = null,
                tint = CircleDropColors.Destructive,
                modifier = Modifier.size(17.dp),
            )
        }
    }
}

/**
 * 6-digit PIN entry styled as 6 individual boxes with numeric keyboard,
 * auto-advance, backspace handling, and full paste support.
 */
@Composable
fun PinBoxes(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BasicTextField(
        value = value,
        onValueChange = { raw ->
            onValueChange(raw.filter { it.isDigit() }.take(6))
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        singleLine = true,
        cursorBrush = SolidColor(Color.Transparent),
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = "6-digit PIN entry, ${value.length} of 6 digits entered" },
        decorationBox = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (i in 0 until 6) {
                    val ch = value.getOrNull(i)?.toString() ?: ""
                    val focused = i == value.length || (i == 5 && value.length == 6)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(54.dp)
                            .clip(CircleDropShapes.PinBox)
                            .background(CircleDropColors.Surface1)
                            .border(
                                width = 1.dp,
                                color = if (focused) CircleDropColors.TextPrimary else CircleDropColors.Border,
                                shape = CircleDropShapes.PinBox,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = ch,
                            style = CircleDropType.PinDigit,
                        )
                    }
                }
            }
        },
    )
}

fun middleEllipsize(name: String, maxChars: Int): String {
    if (name.length <= maxChars || maxChars < 10) return name
    val keep = (maxChars - 3) / 2
    return name.take(keep) + "..." + name.takeLast(maxChars - 3 - keep)
}
