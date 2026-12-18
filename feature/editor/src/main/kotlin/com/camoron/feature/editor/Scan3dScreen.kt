package com.camoron.feature.editor

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Size
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camoron.core.designsystem.Motion
import com.camoron.core.designsystem.Spotlight
import com.camoron.domain.model.ScanExport
import com.camoron.domain.model.ScanMath
import com.camoron.domain.model.ScanSet
import com.camoron.domain.repository.ScanBuildException
import com.camoron.domain.repository.ScanModel
import com.camoron.domain.repository.ScanProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

/**
 * The 3D Scanner: Object mode's photo sets (or photos picked by hand) become coloured 3D models,
 * shown in a viewer that turns them, and shared as .glb or .ply.
 *
 * [setId] builds that set as soon as the screen opens, for Object mode's "Build 3D model".
 */
@Composable
fun Scan3dScreen(onBack: () -> Unit, setId: String? = null, viewModel: Scan3dViewModel = hiltViewModel()) {
    LaunchedEffect(setId) { viewModel.start(setId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val pickMany = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PICKED)) { uris ->
        if (uris.isNotEmpty()) viewModel.buildFromPhotos(uris.map(Uri::toString))
    }
    val open = state.open
    BackHandler(enabled = open != null || state.building != null) {
        if (state.building != null) viewModel.cancelBuild() else viewModel.close()
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AnimatedContent(
            targetState = when {
                state.building != null -> Page.BUILDING
                open != null -> Page.VIEWER
                else -> Page.LIST
            },
            transitionSpec = { fadeIn(Motion.standard()) togetherWith fadeOut(Motion.quick()) },
            label = "scan3d",
        ) { page ->
            when (page) {
                Page.BUILDING -> Building(state.building ?: ScanProgress(ScanProgress.Stage.SAVING, 1f), onCancel = viewModel::cancelBuild)
                Page.VIEWER -> if (open != null) {
                    Viewer(open, state, onBack = viewModel::close, onDelete = { viewModel.delete(open) })
                }
                Page.LIST -> ScanList(
                    state = state,
                    onBack = onBack,
                    onBuild = viewModel::build,
                    onOpen = viewModel::open,
                    onPick = { pickMany.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                )
            }
        }
        state.error?.let { reason ->
            AlertDialog(
                onDismissRequest = viewModel::dismissError,
                confirmButton = { TextButton(onClick = viewModel::dismissError) { Text(stringResource(android.R.string.ok)) } },
                title = { Text(stringResource(R.string.scan3d_failed)) },
                text = {
                    Text(
                        when (reason) {
                            ScanBuildException.Reason.TOO_FEW_PHOTOS -> stringResource(R.string.scan3d_too_few, ScanMath.MIN_SHOTS)
                            ScanBuildException.Reason.NO_OBJECT_FOUND -> stringResource(R.string.scan3d_no_object)
                            ScanBuildException.Reason.FAILED -> stringResource(R.string.scan3d_error)
                        },
                    )
                },
            )
        }
    }
}

private enum class Page { LIST, BUILDING, VIEWER }

@Composable
private fun ScanList(
    state: Scan3dUiState,
    onBack: () -> Unit,
    onBuild: (ScanSet) -> Unit,
    onOpen: (ScanModel) -> Unit,
    onPick: () -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.cd_back), tint = Color.White)
                }
                Text(stringResource(R.string.ai_scan3d), style = MaterialTheme.typography.headlineMedium, color = Color.White)
            }
            Text(
                stringResource(R.string.scan3d_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.7f),
                modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
            )
        }
        if (state.models.isNotEmpty()) {
            item { SectionTitle(R.string.scan3d_models) }
            items(state.models, key = { "m-" + it.id }) { model ->
                Card(
                    cover = model.coverUri,
                    title = formatDate(model.createdMillis),
                    subtitle = stringResource(R.string.scan3d_triangles, NumberFormat.getIntegerInstance().format(model.triangles)),
                    onClick = { onOpen(model) },
                )
            }
        }
        item { SectionTitle(R.string.scan3d_sets) }
        if (state.loading) {
            item { CircularProgressIndicator(Modifier.padding(16.dp), color = Spotlight.Light) }
        } else if (state.sets.isEmpty()) {
            item {
                Text(
                    stringResource(R.string.scan3d_no_sets),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.padding(4.dp),
                )
            }
        }
        items(state.sets, key = { "s-" + it.id }) { set ->
            Card(
                cover = set.shots.firstOrNull()?.uri,
                title = if (set.takenMillis > 0) formatDate(set.takenMillis) else set.id,
                subtitle = stringResource(R.string.scan3d_photos, set.shots.size, NumberFormat.getPercentInstance().format(set.coverage.toDouble())),
                action = stringResource(R.string.scan3d_build),
                onClick = { onBuild(set) },
            )
        }
        item {
            TextButton(onClick = onPick, modifier = Modifier.padding(top = 4.dp)) {
                Icon(Icons.Outlined.PhotoLibrary, contentDescription = null, tint = Spotlight.Light, modifier = Modifier.padding(end = 8.dp))
                Text(stringResource(R.string.scan3d_pick), color = Spotlight.Light)
            }
            Text(
                stringResource(R.string.scan3d_pick_hint),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.6f),
                modifier = Modifier.padding(start = 4.dp, bottom = 24.dp),
            )
        }
    }
}

@Composable
private fun SectionTitle(text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.titleMedium,
        color = Color.White,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
    )
}

@Composable
private fun Card(cover: String?, title: String, subtitle: String, action: String? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color.White.copy(alpha = 0.06f), shape)
            .border(1.dp, Color.White.copy(alpha = 0.10f), shape)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(cover)
        Column(Modifier.padding(start = 14.dp).weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Color.White)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.7f))
        }
        if (action != null) {
            Text(action, color = Spotlight.Light, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 8.dp))
        } else {
            Icon(Icons.Outlined.ViewInAr, contentDescription = null, tint = Spotlight.Light)
        }
    }
}

@Composable
private fun Cover(uri: String?) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, uri) {
        value = uri?.let { withContext(Dispatchers.IO) { thumbnail(context, Uri.parse(it)) } }
    }
    Box(
        Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)).background(Spotlight.Light.copy(alpha = 0.12f)),
        contentAlignment = Alignment.Center,
    ) {
        val b = bitmap
        if (b != null) {
            Image(b, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Outlined.ViewInAr, contentDescription = null, tint = Spotlight.Light)
        }
    }
}

private fun thumbnail(context: Context, uri: Uri): ImageBitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        context.contentResolver.loadThumbnail(uri, Size(COVER_PX, COVER_PX), null).asImageBitmap()
    } else {
        PhotoDecode.upright(context, uri, COVER_PX)?.asImageBitmap()
    }
}.getOrNull()

@Composable
private fun Building(progress: ScanProgress, onCancel: () -> Unit) {
    val label = when (progress.stage) {
        ScanProgress.Stage.READING -> R.string.scan3d_stage_reading
        ScanProgress.Stage.FINDING_OBJECT -> R.string.scan3d_stage_finding
        ScanProgress.Stage.CARVING -> R.string.scan3d_stage_carving
        ScanProgress.Stage.SURFACE -> R.string.scan3d_stage_surface
        ScanProgress.Stage.COLOUR -> R.string.scan3d_stage_colour
        ScanProgress.Stage.SAVING -> R.string.scan3d_stage_saving
    }
    // The stages in order, each a share of the whole bar.
    val overall = (progress.stage.ordinal + progress.fraction.coerceIn(0f, 1f)) / ScanProgress.Stage.entries.size
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Outlined.ViewInAr, contentDescription = null, tint = Spotlight.Light, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.scan3d_building), style = MaterialTheme.typography.titleLarge, color = Color.White)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.7f))
        Spacer(Modifier.height(20.dp))
        LinearProgressIndicator(
            progress = { overall },
            color = Spotlight.Light,
            trackColor = Color.White.copy(alpha = 0.12f),
            modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
        )
        Spacer(Modifier.height(20.dp))
        TextButton(onClick = onCancel) { Text(stringResource(R.string.scan3d_cancel), color = Color.White) }
    }
}

@Composable
private fun Viewer(model: ScanModel, state: Scan3dUiState, onBack: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    Box(Modifier.fillMaxSize()) {
        val mesh = state.openMesh
        if (mesh != null) {
            ModelViewer(mesh, Modifier.fillMaxSize())
        } else {
            CircularProgressIndicator(Modifier.align(Alignment.Center), color = Spotlight.Light)
        }
        Row(
            Modifier.align(Alignment.TopStart).statusBarsPadding().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.cd_back), tint = Color.White)
            }
            Column {
                Text(formatDate(model.createdMillis), style = MaterialTheme.typography.titleMedium, color = Color.White)
                Text(stringResource(R.string.scan3d_drag_hint), style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.7f))
            }
        }
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(16.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xCC0B1113))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ViewerAction(Icons.Outlined.Share, R.string.scan3d_share_glb) { share(context, File(model.glbPath), ScanExport.GLB_MIME) }
            ViewerAction(Icons.Outlined.Share, R.string.scan3d_share_ply) { share(context, File(model.plyPath), ScanExport.PLY_MIME) }
            ViewerAction(Icons.AutoMirrored.Outlined.OpenInNew, R.string.scan3d_open_with) { openWith(context, File(model.glbPath)) }
            ViewerAction(Icons.Outlined.Delete, R.string.scan3d_delete, onDelete)
        }
    }
}

@Composable
private fun ViewerAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: Int, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = Color.White)
        Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = Color.White)
    }
}

private fun formatDate(millis: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

private fun fileUri(context: Context, file: File): Uri = FileProvider.getUriForFile(context, context.packageName + ScanFileProvider.SUFFIX, file)

private fun share(context: Context, file: File, mime: String) {
    if (!file.exists()) return
    val uri = fileUri(context, file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, context.getString(R.string.scan3d_share_title)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Hands the .glb to a 3D viewer app on the phone, if there is one. */
private fun openWith(context: Context, file: File) {
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(fileUri(context, file), ScanExport.GLB_MIME)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(view)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, R.string.scan3d_no_viewer, Toast.LENGTH_LONG).show()
    }
}

/** Shares the scanner's model files; its own class so it never clashes with another FileProvider. */
class ScanFileProvider : FileProvider() {
    companion object {
        const val SUFFIX = ".scan3d.files"
    }
}

private const val MAX_PICKED = 36
private const val COVER_PX = 192
