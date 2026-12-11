package com.camoron.core.designsystem

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Shown when a Camoron Plus feature is tapped after the free trial has ended. Play Billing will add
 * the buy button here; until then it explains what Plus is.
 */
@Composable
fun PlusLockedDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Lock, contentDescription = null, tint = Spotlight.Light) },
        title = { Text(stringResource(R.string.plus_title)) },
        text = {
            Column {
                Text(stringResource(R.string.plus_locked_body))
                Text(
                    stringResource(R.string.plus_coming_soon),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.plus_ok)) } },
    )
}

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
