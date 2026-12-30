package com.example.dalyoko.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

@Composable
fun statusSuccessColor(): Color = Color(statusSuccessArgb(isSystemInDarkTheme()))

@Composable
fun statusWarningColor(): Color = Color(statusWarningArgb(isSystemInDarkTheme()))
