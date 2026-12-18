package com.camoron.feature.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.camoron.core.designsystem.PlusLockBadge
import com.camoron.core.designsystem.PlusLockedDialog
import com.camoron.core.designsystem.Spotlight
import com.camoron.domain.model.Entitlement
import com.camoron.domain.model.Feature
import com.camoron.domain.usecase.FeatureGate
import com.camoron.domain.usecase.ObserveTrial
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** Whether the free trial is still on, so the AI tools know which need Camoron Plus. */
@HiltViewModel
class AiToolsViewModel @Inject constructor(observeTrial: ObserveTrial) : ViewModel() {
    val entitlement: StateFlow<Entitlement> = observeTrial()
        .map { it.entitlement }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Entitlement.Plus)
}

/**
 * The AI tools tab: Camoron's smart edits in one place. Each asks for a photo, then opens it in the
 * right tool.
 */
@Composable
fun AiToolsScreen(
    onOpenTool: (uri: String, tab: EditorTab) -> Unit,
    bottomPadding: Dp = 0.dp,
    viewModel: AiToolsViewModel = hiltViewModel(),
    onOpenScan3d: () -> Unit = {},
    scan3d: Scan3dViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val entitlement by viewModel.entitlement.collectAsStateWithLifecycle()
    val locked = { feature: Feature -> !FeatureGate().isEnabled(feature, entitlement) }
    var plusPrompt by rememberSaveable { mutableStateOf(false) }
    if (plusPrompt) PlusLockedDialog(onDismiss = { plusPrompt = false })
    // Which tool the picked photo is for; null means Optimise, which runs outside the editor.
    var pending by rememberSaveable { mutableStateOf<EditorTab?>(null) }
    val pick = rememberPhotoPicker { uri ->
        val tab = pending
        if (tab == null) optimise(context, uri) else onOpenTool(uri, tab)
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.padding(top = 16.dp, bottom = 4.dp)) {
            Text(stringResource(R.string.ai_tools), style = MaterialTheme.typography.headlineMedium, color = Color.White)
            Text(stringResource(R.string.ai_tools_hint), style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.7f))
        }
        // After the free trial a Plus tool shows a lock and explains Plus instead of asking for a photo.
        ToolCard(Icons.Outlined.AutoFixHigh, R.string.ai_eraser, R.string.ai_eraser_desc, locked(EditorTab.ERASE.feature)) {
            pending = EditorTab.ERASE
            if (locked(EditorTab.ERASE.feature)) plusPrompt = true else pick()
        }
        ToolCard(Icons.Outlined.Face, R.string.ai_try_on, R.string.ai_try_on_desc, locked(EditorTab.TRY_ON.feature)) {
            pending = EditorTab.TRY_ON
            if (locked(EditorTab.TRY_ON.feature)) plusPrompt = true else pick()
        }
        ToolCard(Icons.Outlined.AutoAwesome, R.string.ai_optimise, R.string.ai_optimise_desc, locked(Feature.AI_UPSCALING)) {
            pending = null
            if (locked(Feature.AI_UPSCALING)) plusPrompt = true else pick()
        }
        // Hidden on phones that can't build models (no Play services, or very little memory).
        if (scan3d.supported) {
            ToolCard(Icons.Outlined.ViewInAr, R.string.ai_scan3d, R.string.ai_scan3d_desc, locked(Feature.SCAN_3D)) {
                if (locked(Feature.SCAN_3D)) plusPrompt = true else onOpenScan3d()
            }
        }
        Spacer(Modifier.height(bottomPadding))
    }
}

@Composable
private fun ToolCard(icon: ImageVector, title: Int, description: Int, locked: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color.White.copy(alpha = 0.06f), shape)
            .border(1.dp, Color.White.copy(alpha = 0.10f), shape)
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(Spotlight.Light.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = Spotlight.Light)
        }
        Column(Modifier.padding(start = 14.dp).weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = Color.White)
            Text(stringResource(description), style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.7f))
        }
        if (locked) PlusLockBadge(Modifier.padding(start = 8.dp), size = 18.dp)
    }
}
