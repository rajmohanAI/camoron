package com.camoron.core.designsystem

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The small lock beside a feature that needs Camoron Plus now the trial is over. */
@Composable
fun PlusLockBadge(modifier: Modifier = Modifier, size: Dp = 14.dp, tint: Color = Spotlight.Light) {
    Icon(
        Icons.Filled.Lock,
        contentDescription = stringResource(R.string.cd_plus_locked),
        tint = tint,
        modifier = modifier.size(size),
    )
}
