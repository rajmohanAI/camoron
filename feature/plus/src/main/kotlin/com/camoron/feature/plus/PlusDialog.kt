package com.camoron.feature.plus

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camoron.core.designsystem.Spotlight
import com.camoron.domain.model.PlusOffer
import com.camoron.domain.model.PlusOwnership

/**
 * Shown when a Camoron Plus feature is tapped after the free trial has ended: what Plus is, its price
 * from Google Play, and Buy and Restore purchase.
 */
@Composable
fun PlusLockedDialog(onDismiss: () -> Unit, viewModel: PlusViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.onShown() }
    val owned = state.ownership == PlusOwnership.OWNED
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                if (owned) Icons.Filled.Verified else Icons.Filled.Lock,
                contentDescription = null,
                tint = Spotlight.Light,
            )
        },
        title = { Text(stringResource(R.string.plus_title)) },
        text = {
            Column {
                Text(stringResource(if (owned) R.string.plus_owned_body else R.string.plus_locked_body))
                if (!owned) {
                    PlusStatusLine(state, Modifier.padding(top = 12.dp))
                    TextButton(
                        onClick = viewModel::restore,
                        enabled = !state.busy,
                        modifier = Modifier.padding(top = 4.dp),
                    ) { Text(stringResource(R.string.plus_restore)) }
                }
            }
        },
        confirmButton = {
            if (owned) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.plus_ok)) }
            } else {
                BuyButton(state, viewModel::buy)
            }
        },
        dismissButton = {
            if (!owned) TextButton(onClick = onDismiss) { Text(stringResource(R.string.plus_not_now)) }
        },
    )
}

/**
 * Buy and Restore purchase for Profile: during the trial (to buy early) and after it. Hidden once
 * Plus is owned.
 */
@Composable
fun PlusPurchaseActions(modifier: Modifier = Modifier, viewModel: PlusViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    if (state.ownership == PlusOwnership.OWNED) return
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BuyButton(state, viewModel::buy)
            TextButton(onClick = viewModel::restore, enabled = !state.busy) { Text(stringResource(R.string.plus_restore)) }
        }
        PlusStatusLine(state, Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun BuyButton(state: PlusUiState, onBuy: () -> Unit) {
    val offer = state.offer
    Button(
        onClick = onBuy,
        enabled = state.canBuy,
        colors = ButtonDefaults.buttonColors(containerColor = Spotlight.Light, contentColor = Color.Black),
    ) {
        if (state.busy || offer is PlusOffer.Loading) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.Black)
        } else {
            Text(
                if (offer is PlusOffer.Available) {
                    stringResource(R.string.plus_buy_price, offer.price)
                } else {
                    stringResource(R.string.plus_buy)
                },
            )
        }
    }
}

/** Why Buy is unavailable, or how the last Buy or Restore went. Nothing when there's nothing to say. */
@Composable
private fun PlusStatusLine(state: PlusUiState, modifier: Modifier = Modifier) {
    val message = state.message
    val text = when {
        message != null -> messageText(message, state.offer)
        state.ownership == PlusOwnership.PENDING -> R.string.plus_msg_pending
        state.offer is PlusOffer.Unavailable -> unavailableText(state.offer)
        else -> null
    } ?: return
    Text(
        stringResource(text),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

private fun messageText(message: PlusMessage, offer: PlusOffer): Int = when (message) {
    PlusMessage.BOUGHT, PlusMessage.RESTORED -> R.string.plus_msg_unlocked
    PlusMessage.PENDING -> R.string.plus_msg_pending
    PlusMessage.NOTHING_TO_RESTORE -> R.string.plus_msg_nothing_to_restore
    PlusMessage.UNAVAILABLE -> unavailableText(offer)
    PlusMessage.FAILED -> R.string.plus_msg_failed
}

private fun unavailableText(offer: PlusOffer): Int = when ((offer as? PlusOffer.Unavailable)?.reason) {
    PlusOffer.Reason.NO_PLAY_STORE -> R.string.plus_unavailable_no_play
    PlusOffer.Reason.NOT_LISTED -> R.string.plus_unavailable_not_listed
    PlusOffer.Reason.ERROR, null -> R.string.plus_unavailable_error
}
