package com.fireprogram.speakloop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val SpeakLoopColors = lightColorScheme(
    primary = Color(0xFF006C67), secondary = Color(0xFF2D5F8B), tertiary = Color(0xFF3E7B47),
    background = Color(0xFFF6FBFA), surface = Color(0xFFFFFFFF),
)

@Composable
fun SpeakLoopTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = SpeakLoopColors, content = content)
