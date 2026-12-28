package com.dropit.sender.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * CircleDrop Linear-style midnight precision tokens from DESIGN.md.
 * System sans is used so zero font binaries inflate the APK.
 */
object CircleDropColors {
    val Canvas = Color(0xFF08090A)
    val Surface1 = Color(0xFF101112)
    val Surface2 = Color(0xFF16181A)
    val Surface3 = Color(0xFF1E2023)
    val Border = Color(0xFF23262B)
    val StrongBorder = Color(0xFF34383F)
    val TextPrimary = Color(0xFFF4F5F5)
    val TextSecondary = Color(0xFF9BA1A6)
    val TextTertiary = Color(0xFF80868D)
    val PrimaryBg = Color(0xFFF4F5F5)
    val PrimaryText = Color(0xFF08090A)
    val Online = Color(0xFF3ECF8E)
    val Warning = Color(0xFFE8B34B)
    val Destructive = Color(0xFFE5534B)
    val TabBarBg = Color(0xEB101112) // Surface1 at ~92% opacity
}

object CircleDropSpacing {
    val ScreenHorizontal = 20.dp
    val Section = 28.dp
    val RowVertical = 16.dp
    val CardRadius = 16.dp
    val IconBoxSize = 40.dp
    val IconBoxRadius = 10.dp
    val PrimaryButtonHeight = 56.dp
    val SecondaryButtonHeight = 52.dp
    val MinTouchTarget = 48.dp
    val DeviceRowMinHeight = 72.dp
    val TabBarHeight = 64.dp
    val TabBarHorizontalMargin = 16.dp
    val TabBarBottomMargin = 16.dp
}

object CircleDropShapes {
    val Card = RoundedCornerShape(CircleDropSpacing.CardRadius)
    val IconBox = RoundedCornerShape(CircleDropSpacing.IconBoxRadius)
    val Pill = RoundedCornerShape(999.dp)
    val PinBox = RoundedCornerShape(12.dp)
}

object CircleDropType {
    private val Sans = FontFamily.SansSerif
    private val Mono = FontFamily.Monospace

    val DisplayTitle = TextStyle(
        fontFamily = Sans,
        fontSize = 32.sp,
        fontWeight = FontWeight(560),
        letterSpacing = (-0.64).sp,
        lineHeight = 38.sp,
        color = CircleDropColors.TextPrimary,
    )

    val ScreenTitle = TextStyle(
        fontFamily = Sans,
        fontSize = 24.sp,
        fontWeight = FontWeight(560),
        letterSpacing = (-0.36).sp,
        lineHeight = 30.sp,
        color = CircleDropColors.TextPrimary,
    )

    val SectionLabel = TextStyle(
        fontFamily = Sans,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.32.sp,
        lineHeight = 14.sp,
        color = CircleDropColors.TextTertiary,
    )

    val DeviceName = TextStyle(
        fontFamily = Sans,
        fontSize = 17.sp,
        fontWeight = FontWeight(540),
        lineHeight = 22.sp,
        color = CircleDropColors.TextPrimary,
    )

    val Body = TextStyle(
        fontFamily = Sans,
        fontSize = 15.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 21.75.sp,
        color = CircleDropColors.TextPrimary,
    )

    val Secondary = TextStyle(
        fontFamily = Sans,
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 18.sp,
        color = CircleDropColors.TextSecondary,
    )

    val Tertiary = TextStyle(
        fontFamily = Sans,
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 18.sp,
        color = CircleDropColors.TextTertiary,
    )

    val Button = TextStyle(
        fontFamily = Sans,
        fontSize = 16.sp,
        fontWeight = FontWeight(560),
        lineHeight = 20.sp,
    )

    val Percentage = TextStyle(
        fontFamily = Sans,
        fontSize = 56.sp,
        fontWeight = FontWeight.Light,
        letterSpacing = (-1.68).sp,
        lineHeight = 62.sp,
        color = CircleDropColors.TextPrimary,
    )

    val StatValue = TextStyle(
        fontFamily = Sans,
        fontSize = 18.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 24.sp,
        color = CircleDropColors.TextPrimary,
    )

    val MonoDetail = TextStyle(
        fontFamily = Mono,
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 18.sp,
        color = CircleDropColors.TextPrimary,
    )

    val MonoFingerprint = TextStyle(
        fontFamily = Mono,
        fontSize = 28.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 2.sp,
        lineHeight = 34.sp,
        color = CircleDropColors.TextPrimary,
    )

    val PinDigit = TextStyle(
        fontFamily = Mono,
        fontSize = 22.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 26.sp,
        color = CircleDropColors.TextPrimary,
    )
}

private val CircleDropColorScheme = darkColorScheme(
    primary = CircleDropColors.PrimaryBg,
    onPrimary = CircleDropColors.PrimaryText,
    background = CircleDropColors.Canvas,
    onBackground = CircleDropColors.TextPrimary,
    surface = CircleDropColors.Surface1,
    onSurface = CircleDropColors.TextPrimary,
    surfaceVariant = CircleDropColors.Surface2,
    onSurfaceVariant = CircleDropColors.TextSecondary,
    outline = CircleDropColors.Border,
    outlineVariant = CircleDropColors.StrongBorder,
    error = CircleDropColors.Destructive,
    onError = CircleDropColors.TextPrimary,
)

private val CircleDropM3Typography = Typography(
    displaySmall = CircleDropType.DisplayTitle,
    headlineSmall = CircleDropType.ScreenTitle,
    titleMedium = CircleDropType.DeviceName,
    bodyMedium = CircleDropType.Body,
    bodySmall = CircleDropType.Secondary,
    labelSmall = CircleDropType.SectionLabel,
    labelLarge = CircleDropType.Button,
)

@Composable
fun CircleDropTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CircleDropColorScheme,
        typography = CircleDropM3Typography,
        content = content,
    )
}
