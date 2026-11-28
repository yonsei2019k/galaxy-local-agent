package com.user.localagent.ui

import androidx.compose.animation.core.CubicBezierEasing

/** Same curve as the web's standard ease-out. Compose follows the platform motion duration scale. */
internal val ZipEaseOut = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
