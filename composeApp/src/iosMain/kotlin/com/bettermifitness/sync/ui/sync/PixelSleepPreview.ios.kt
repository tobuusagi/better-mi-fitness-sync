package com.bettermifitness.sync.ui.sync

import androidx.compose.runtime.Composable
import com.bettermifitness.sync.data.MiSessionManager

@Composable
internal actual fun PixelSleepPreview(enabled: Boolean, session: MiSessionManager?) = Unit

internal actual val pixelSleepSyncAvailable: Boolean = false
