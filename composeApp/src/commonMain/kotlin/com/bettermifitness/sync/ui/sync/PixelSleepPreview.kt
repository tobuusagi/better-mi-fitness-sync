package com.bettermifitness.sync.ui.sync

import androidx.compose.runtime.Composable
import com.bettermifitness.sync.data.MiSessionManager

/** Android foreground-only Health Connect preview. */
@Composable
internal expect fun PixelSleepPreview(enabled: Boolean, session: MiSessionManager? = null)

internal expect val pixelSleepSyncAvailable: Boolean
