package com.camoron.feature.camera

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MovieCreation
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.Panorama
import androidx.compose.material.icons.filled.PhotoSizeSelectLarge
import androidx.compose.material.icons.filled.PictureInPicture
import androidx.compose.material.icons.filled.SlowMotionVideo
import androidx.compose.material.icons.filled.Timelapse
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.ui.graphics.vector.ImageVector

/** The modes always on the mode row; everything else lives under More. */
internal val MAIN_MODES = listOf(CaptureMode.VIDEO, CaptureMode.PHOTO, CaptureMode.PORTRAIT, CaptureMode.PRO)

/** The modes under More, in the order the More wheel shows them. */
internal val MORE_MODES = listOf(
    CaptureMode.DETAIL,
    CaptureMode.HIGHRES,
    CaptureMode.DUAL,
    CaptureMode.GEOTAG,
    CaptureMode.PANORAMA,
    CaptureMode.OBJECT,
    CaptureMode.SKY,
    CaptureMode.SLOW_MOTION,
    CaptureMode.TIMELAPSE,
    CaptureMode.CINEMATIC,
)

/**
 * The mode row's entries: the main modes this phone can do, the More mode in use (if any) beside
 * them so it stays visible and selected, then More itself (null).
 */
internal fun modeRowEntries(selected: CaptureMode, available: Set<CaptureMode> = CaptureMode.entries.toSet()): List<CaptureMode?> =
    MAIN_MODES.filter { it in available || it == selected } + listOfNotNull(selected.takeIf { it in MORE_MODES }) + listOf(null)

/** The More wheel's modes this phone can do, in the wheel's order. */
internal fun moreModes(available: Set<CaptureMode>): List<CaptureMode> = MORE_MODES.filter { it in available }

/** A tool on the More wheel that isn't a camera mode, such as a scanner. */
internal class MoreTool(val label: Int, val icon: ImageVector, val onClick: () -> Unit)

internal fun modeIcon(mode: CaptureMode): ImageVector = when (mode) {
    CaptureMode.DETAIL -> Icons.Filled.HighQuality
    CaptureMode.HIGHRES -> Icons.Filled.PhotoSizeSelectLarge
    CaptureMode.DUAL -> Icons.Filled.PictureInPicture
    CaptureMode.GEOTAG -> Icons.Filled.LocationOn
    CaptureMode.PANORAMA -> Icons.Filled.Panorama
    CaptureMode.OBJECT -> Icons.Filled.ViewInAr
    CaptureMode.SKY -> Icons.Filled.NightsStay
    CaptureMode.SLOW_MOTION -> Icons.Filled.SlowMotionVideo
    CaptureMode.TIMELAPSE -> Icons.Filled.Timelapse
    CaptureMode.CINEMATIC -> Icons.Filled.MovieCreation
    else -> Icons.Filled.HighQuality
}
