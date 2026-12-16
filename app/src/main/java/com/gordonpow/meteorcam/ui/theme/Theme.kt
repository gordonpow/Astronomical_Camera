package com.gordonpow.meteorcam.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// 夜間使用配色：深色背景、深紅強調色，避免破壞暗適應
private val NightRed = Color(0xFFB71C1C)
private val NightRedLight = Color(0xFFE57373)
private val NightBackground = Color(0xFF050507)
private val NightSurface = Color(0xFF120A0A)
private val NightText = Color(0xFFD7A5A5)

private val NightColorScheme = darkColorScheme(
    primary = NightRed,
    onPrimary = Color.White,
    secondary = NightRedLight,
    onSecondary = Color.Black,
    background = NightBackground,
    onBackground = NightText,
    surface = NightSurface,
    onSurface = NightText,
)

@Composable
fun MeteorCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NightColorScheme,
        content = content,
    )
}
