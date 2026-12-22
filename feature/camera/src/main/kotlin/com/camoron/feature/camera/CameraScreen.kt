package com.camoron.feature.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaActionSound
import android.view.OrientationEventListener
import android.view.Surface
import android.net.Uri
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import android.view.TextureView
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import com.camoron.core.common.DiagnosticLog
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import com.camoron.feature.camera.Glass.glass
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camoron.core.common.SurfacePreviewTarget
import com.camoron.domain.model.AspectRatioSetting
import com.camoron.domain.model.CameraError
import com.camoron.domain.model.CameraState
import com.camoron.domain.model.EnhanceParams
import com.camoron.domain.model.FocusTarget
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.ShotLook
import com.camoron.core.designsystem.PlusLockedDialog
import com.camoron.domain.model.PixelSize

@Composable
fun CameraScreen(
    onOpenSettings: () -> Unit,
    onOpenPhoto: (String) -> Unit = {},
    /**
     * Opens the 3D Scanner on an Object mode set just taken; null where the scanner is hidden,
     * and then no offer to build a model is made.
     */
    onBuild3d: ((setId: String) -> Unit)? = null,
    viewModel: CameraViewModel = hiltViewModel(),
    /**
     * The tester build's self-running test, drawn over the camera and driving [viewModel] itself.
     * While it is set, capture results are left for it to read (no toasts here).
     */
    autoTest: (@Composable BoxScope.(CameraViewModel) -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // These change many times a second; they are passed down as lambdas and read only where they
    // are drawn, so they don't recompose the whole screen each time.
    val histogram = viewModel.histogram.collectAsStateWithLifecycle()
    val focusTarget by viewModel.focusTarget.collectAsStateWithLifecycle()
    val enhance = viewModel.enhanceParams.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val haptics = rememberHaptics()
    var quarterTurns by remember { mutableIntStateOf(0) }
    TrackDeviceRotation { degrees ->
        viewModel.onDeviceRotation(degrees)
        // Only whole quarter turns change the UI, so the sensor doesn't recompose the screen.
        val quarter = ((degrees + 45) / 90) % 4
        if (quarter != quarterTurns) quarterTurns = quarter
    }
    TrackForeground(viewModel::onForegroundChanged)
    HideStatusBar()
    ShutterSounds(viewModel)
    ScreenFlashBrightness(state.screenFlash)
    KeepScreenOn(state.recording || state.sweeping)
    RequestMicrophone(state.mode.video?.recordsSound == true)
    RequestLocationForSky(state.mode == CaptureMode.SKY, viewModel::onLocationAllowed)
    RequestLocationForSky(state.mode == CaptureMode.GEOTAG, viewModel::onLocationAllowed)
    val geotagOn = rememberGeotagSwitch(onAllowed = {
        viewModel.setGeotag(true)
        viewModel.onLocationAllowed()
    })
    val skyFeed = remember(viewModel) {
        SkyFeed(viewModel::skyOrientation, viewModel::skyLocation, viewModel::skyCompassUnreliable, viewModel::skyDeclination)
    }

    if (state.plusPrompt && autoTest == null) PlusLockedDialog(onDismiss = viewModel::dismissPlusPrompt)

    // An Object mode set just saved, offered to the 3D Scanner.
    var objectToBuild by remember { mutableStateOf<CameraEvent.ObjectCaptured?>(null) }
    objectToBuild?.let { captured ->
        AlertDialog(
            onDismissRequest = { objectToBuild = null },
            title = { Text(context.resources.getQuantityString(R.plurals.object_saved, captured.shots, captured.shots)) },
            text = { Text(stringResource(R.string.object_build_3d_hint)) },
            confirmButton = {
                TextButton(onClick = {
                    objectToBuild = null
                    onBuild3d?.invoke(captured.setId)
                }) { Text(stringResource(R.string.object_build_3d)) }
            },
            dismissButton = { TextButton(onClick = { objectToBuild = null }) { Text(stringResource(R.string.object_build_later)) } },
        )
    }

    val failedText = stringResource(R.string.capture_failed)
    val recordingFailedText = stringResource(R.string.recording_failed)
    val panoramaShortText = stringResource(R.string.panorama_too_short)
    LaunchedEffect(state.event) {
        if (autoTest != null) return@LaunchedEffect
        when (val event = state.event) {
            // Like the phone's own camera, a saved photo just shows up in the thumbnail.
            is CameraEvent.Saved -> Unit
            CameraEvent.CaptureFailed -> Toast.makeText(context, failedText, Toast.LENGTH_LONG).show()
            CameraEvent.RecordingFailed -> Toast.makeText(context, recordingFailedText, Toast.LENGTH_LONG).show()
            CameraEvent.PanoramaTooShort -> Toast.makeText(context, panoramaShortText, Toast.LENGTH_LONG).show()
            is CameraEvent.ObjectCaptured -> if (onBuild3d != null && event.shots >= MIN_SHOTS_FOR_3D) {
                objectToBuild = event
            } else {
                Toast.makeText(
                    context,
                    context.resources.getQuantityString(R.plurals.object_saved, event.shots, event.shots),
                    Toast.LENGTH_LONG,
                ).show()
            }
            null -> return@LaunchedEffect
        }
        viewModel.eventConsumed()
    }

    ProvideIconRotation(quarterTurns * 90) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { if (it.height > 0) viewModel.onDisplayAspect(it.width.toFloat() / it.height) },
        ) {
            val aspect = state.photoAspect
            // Every photo shape fills the width, as on Samsung, Pixel and iPhone: 9:16 is taller
            // and full screen covers the whole screen. They are crops of the sensor's 3:4 picture,
            // so the picture is larger in them; the frame glides to its new size. The preview
            // always shows exactly the frame being saved. Video is always 16:9.
            val insets = WindowInsets.safeDrawing.asPaddingValues()
            val topInset = (insets.calculateTopPadding() + TOP_BAR_HEIGHT).value
            val bottomInset = insets.calculateBottomPadding().value
            val frame = if (state.mode.isVideo) {
                PreviewFrame.video(16f / 9, maxWidth.value, maxHeight.value, topInset, bottomInset)
            } else {
                val ratio = when (aspect) {
                    AspectRatioSetting.RATIO_3_4 -> 4f / 3
                    AspectRatioSetting.RATIO_9_16 -> 16f / 9
                    AspectRatioSetting.FULL_SCREEN -> maxHeight / maxWidth
                }
                PreviewFrame.photo(ratio, maxWidth.value, maxHeight.value, topInset, bottomInset)
            }
            // The frame glides to its new shape rather than jumping.
            val top by animateDpAsState(frame.top.dp, tween(FRAME_MS), label = "frameTop")
            val width by animateDpAsState(frame.width.dp, tween(FRAME_MS), label = "frameWidth")
            val height by animateDpAsState(frame.height.dp, tween(FRAME_MS), label = "frameHeight")
            val previewArea = Modifier.offset(y = top).size(width, height)
            // A soft blur while the frame changes shape, as the phone's own camera does, so the
            // picture eases into its new crop instead of jumping.
            val shapeBlur = remember { Animatable(0f) }
            var shownAspect by remember { mutableStateOf(aspect) }
            LaunchedEffect(aspect) {
                if (aspect == shownAspect) return@LaunchedEffect
                shownAspect = aspect
                shapeBlur.animateTo(1f, tween(FRAME_MS / 2))
                shapeBlur.animateTo(0f, tween(FRAME_MS))
            }
            PreviewArea(
                state = state,
                enhance = { enhance.value },
                focusTarget = focusTarget,
                onSurfaceReady = viewModel::onSurfaceReady,
                onSurfaceDestroyed = viewModel::onSurfaceDestroyed,
                onTap = viewModel::focusAt,
                onPinch = viewModel::onPinch,
                onSwipeMode = { step ->
                    // Swiping passes over modes locked after the trial rather than stopping on a prompt.
                    swipedMode(state.mode, state.availableModes.filterNotTo(mutableSetOf()) { state.isLocked(it.feature) }, step)?.let { mode ->
                        haptics.tick()
                        viewModel.setMode(mode)
                    }
                },
                shapeBlur = shapeBlur.value,
                modifier = Modifier.align(Alignment.TopCenter).then(previewArea),
                onInsetReady = viewModel::onInsetSurfaceReady,
                onInsetDestroyed = viewModel::onInsetSurfaceDestroyed,
                portrait = viewModel.livePortrait,
                overlay = {
                    if (state.mode == CaptureMode.SKY) {
                        SkyOverlay(
                            catalogue = state.skyCatalogue,
                            feed = skyFeed,
                            focalLength35mm = state.selectedCamera?.equivalentFocalLengthMm,
                            zoom = state.zoomRatio,
                            front = state.selectedCamera?.lensFacing == LensFacing.FRONT,
                            objectScale = state.cameraSettings.skyObjectSize.scale,
                            music = state.cameraSettings.skyMusic,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                },
            )
            CaptureBlink(
                capturing = state.isCapturing && !state.mode.isVideo,
                modifier = Modifier.align(Alignment.TopCenter).then(previewArea),
            )

            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                (state.cameraState as? CameraState.Error)?.let {
                    ErrorMessage(it.error, onRetry = viewModel::retryCamera, modifier = Modifier.align(Alignment.Center))
                }

                TopMenu(
                    state = state,
                    onFlash = viewModel::cycleFlash,
                    onTimer = viewModel::cycleTimer,
                    onAspectRatio = viewModel::cycleAspectRatio,
                    onNight = viewModel::cycleNight,
                    onEnhance = viewModel::toggleEnhance,
                    onResolution = viewModel::toggleVideoResolution,
                    onTimelapseSpeed = viewModel::cycleTimelapseSpeed,
                    onGeotag = {
                        if (state.cameraSettings.geotag) viewModel.setGeotag(false) else geotagOn()
                    },
                    onSettings = onOpenSettings,
                    modifier = Modifier.align(Alignment.TopCenter),
                    onPanoramaDirection = viewModel::togglePanoramaDirection,
                    onSkySize = viewModel::cycleSkyObjectSize,
                    onSkyMusic = viewModel::toggleSkyMusic,
                )

                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                    val previewing = state.cameraState as? CameraState.Previewing
                    if (state.mode == CaptureMode.PRO && previewing != null) {
                        ProControls(
                            capabilities = previewing.capabilities,
                            settings = state.settings,
                            liveExposure = previewing.liveExposure,
                            rawEnabled = state.rawEnabled,
                            histogram = { histogram.value },
                            viewModel = viewModel,
                            modifier = Modifier.padding(horizontal = 12.dp).glass(RoundedCornerShape(20.dp)),
                            selectedPreset = state.proPreset,
                        )
                    }
                    if (state.showExposureControl && previewing != null) {
                        ExposureControl(
                            capabilities = previewing.capabilities,
                            steps = state.portraitExposure,
                            onChange = viewModel::setPortraitExposure,
                            modifier = Modifier.padding(horizontal = 12.dp).glass(RoundedCornerShape(20.dp)),
                        )
                    }
                    // Above the lenses and the shutter, where it can be read, not under them at the
                    // bottom of the picture.
                    if (state.mode == CaptureMode.GEOTAG) {
                        GeoTagCard(state, Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                    }
                    // High-Res is the whole sensor at 1x, without looks.
                    if (!state.highResActive) {
                        LensRow(
                            state = state,
                            onMacro = viewModel::toggleMacro,
                            onPreset = viewModel::selectZoomPreset,
                            onLook = viewModel::setLook,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    BottomBar(
                        state = state,
                        onModeChange = viewModel::setMode,
                        onCapture = viewModel::onShutter,
                        onSwitch = viewModel::switchCamera,
                        onOpenPhoto = onOpenPhoto,
                        onDocumentPages = { uris -> saveScannedPages(context, uris, viewModel::saveScannedPages) },
                    )
                }
            }

            if (state.screenFlash) Box(Modifier.fillMaxSize().background(Color.White))
            autoTest?.invoke(this, viewModel)
        }
    }
}

/** The preview dips dark for an instant when a photo is taken, like a shutter closing. */
@Composable
private fun CaptureBlink(capturing: Boolean, modifier: Modifier) {
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(capturing) {
        if (!capturing) return@LaunchedEffect
        alpha.snapTo(BLINK_ALPHA)
        alpha.animateTo(0f, tween(BLINK_MS))
    }
    if (alpha.value > 0f) Box(modifier.background(Color.Black.copy(alpha = alpha.value)))
}

/**
 * The preview fills [modifier]'s area like a centre-cropped photo: the camera buffer keeps its own
 * aspect ratio and any overflow is clipped, which is exactly the crop applied to the saved photo.
 */
@Composable
private fun PreviewArea(
    state: CameraUiState,
    enhance: () -> EnhanceParams?,
    focusTarget: FocusTarget?,
    onSurfaceReady: (SurfacePreviewTarget) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onTap: (Float, Float) -> Unit,
    onPinch: (Float) -> Unit,
    /** A sideways swipe across the preview: +1 for the next mode, -1 for the previous one. */
    onSwipeMode: (Int) -> Unit = {},
    shapeBlur: Float = 0f,
    modifier: Modifier = Modifier,
    onInsetReady: (SurfacePreviewTarget) -> Unit = {},
    onInsetDestroyed: () -> Unit = {},
    /** Portrait's live background blur; see [CameraPreview]. */
    portrait: LivePortrait? = null,
    /** Drawn over the camera's whole (partly clipped) picture, in its coordinates. */
    overlay: @Composable () -> Unit = {},
) {
    val swipeMode by rememberUpdatedState(onSwipeMode)
    BoxWithConstraints(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val bufferSize = state.previewSize
        if (bufferSize != null) {
            val previewAspect = minOf(bufferSize.width, bufferSize.height).toFloat() /
                maxOf(bufferSize.width, bufferSize.height)
            val (width, height) = if (maxWidth / maxHeight > previewAspect) {
                maxWidth to maxWidth / previewAspect
            } else {
                maxHeight * previewAspect to maxHeight
            }
            // Taps and the focus box share the full (partly clipped) preview's coordinates.
            Box(
                Modifier
                    .requiredSize(width, height)
                    .pointerInput(Unit) {
                        detectTapGestures { offset -> onTap(offset.x / size.width, offset.y / size.height) }
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoom, _ -> if (zoom != 1f) onPinch(zoom) }
                    }
                    .modeSwipe(enabled = !state.recording && !state.sweeping) { step -> swipeMode(step) },
            ) {
                // Video frames arrive already enhanced by the camera's renderer.
                CameraPreview(
                    previewSize = bufferSize,
                    // High-Res photos are saved as the camera took them, so the preview shows them that way.
                    look = if (state.mode.isVideo || state.highResActive) ShotLook.NORMAL else state.cameraSettings.look,
                    enhance = if (state.mode.isVideo || state.highResActive) ({ null }) else enhance,
                    iso = { (state.cameraState as? CameraState.Previewing)?.liveExposure?.iso },
                    live = state.cameraState is CameraState.Previewing,
                    onSurfaceReady = onSurfaceReady,
                    onSurfaceDestroyed = onSurfaceDestroyed,
                    modifier = Modifier.fillMaxSize().then(if (shapeBlur > 0f) Modifier.blur(SHAPE_BLUR * shapeBlur) else Modifier),
                    portrait = portrait.takeIf { state.mode == CaptureMode.PORTRAIT },
                )
                FocusIndicator(focusTarget, Modifier.fillMaxSize())
                overlay()
            }
        }
        // Dual capture: the other camera's picture in the corner, where it will be in the photo.
        val insetSize = state.dualInsetSize
        if (state.mode == CaptureMode.DUAL && insetSize != null) {
            val insetWidth = minOf(maxWidth, maxHeight) / 3
            val insetAspect = minOf(insetSize.width, insetSize.height).toFloat() / maxOf(insetSize.width, insetSize.height)
            val shape = RoundedCornerShape(12.dp)
            CameraPreview(
                previewSize = insetSize,
                look = ShotLook.NORMAL,
                enhance = { null },
                iso = { null },
                live = state.dualOpen,
                onSurfaceReady = onInsetReady,
                onSurfaceDestroyed = onInsetDestroyed,
                gpu = false,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .size(insetWidth, insetWidth / insetAspect)
                    .clip(shape)
                    .border(2.dp, Color.White, shape),
            )
        }
        if (state.cameraSettings.grid) GridOverlay(Modifier.fillMaxSize())
        if (state.cameraSettings.leveller) LevellerOverlay(Modifier.fillMaxSize())
        Row(
            Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.recording) RecordingBadge(state)
            if (state.macro) MacroBadge()
            if (state.nightActive) NightBadge()
        }
        state.countdown?.let { CountdownOverlay(it) }
        if (state.nightCapturing) HoldStillOverlay()
        if (state.highResUnavailable) PreviewNote(stringResource(R.string.highres_unavailable))
        if (state.dualUnavailable) PreviewNote(stringResource(R.string.dual_unavailable))
        if (state.highResActive) {
            state.selectedCamera?.highResJpegSize?.let { size ->
                PreviewNote(stringResource(R.string.highres_note, size.megapixels.roundToInt()))
            }
        }
        if (state.mode == CaptureMode.PANORAMA) PanoramaHint(state.panoramaFrames, state.panoramaVertical)
        state.panoramaGuide?.let { PanoramaGuideOverlay(it) }
        if (state.mode == CaptureMode.OBJECT) ObjectCaptureOverlay(state.objectGuide)
    }
}

/**
 * TextureView-backed preview, so the shot look can be drawn live as a colour filter. The buffer is
 * fixed to the camera's preview size so it is never stretched. The camera's frames reach it through
 * the GPU ([PreviewRenderer]), which builds Portrait's live blur into each frame.
 *
 * While the camera switches (mode, lens, shape) the last frame stays on screen, softly blurred,
 * until the first new frame arrives, so a switch never flashes black or shows a squeezed picture.
 */
@Composable
private fun CameraPreview(
    previewSize: PixelSize,
    look: ShotLook,
    enhance: () -> EnhanceParams?,
    iso: () -> Int?,
    live: Boolean,
    onSurfaceReady: (SurfacePreviewTarget) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Draw the picture through the GPU ([PreviewRenderer]), which Portrait's live blur needs. The
     * small Dual inset draws straight from the camera.
     */
    gpu: Boolean = true,
    /**
     * Portrait's live blur: every frame drawn whole on the GPU, the subject sharp and the
     * background blurred; see [LivePortrait].
     */
    portrait: LivePortrait? = null,
) {
    val ready by rememberUpdatedState(onSurfaceReady)
    var textureView by remember { mutableStateOf<PreviewTextureView?>(null) }
    val portraitRun by rememberUpdatedState(portrait)
    val portraitOn = portrait != null && live
    LaunchedEffect(portraitOn, textureView) {
        val view = textureView
        if (!portraitOn || view == null) {
            view?.setPortrait(false)
            return@LaunchedEffect
        }
        // Kept, as the parameter is gone by the time Portrait is left.
        val opened = portraitRun
        view.setPortrait(true)
        try {
            coroutineScope {
                var finding: Job? = null
                // When the models last finished looking for the subject; see [LivePortrait.findGapMs].
                var foundAt = 0L
                while (true) {
                    val live = portraitRun
                    if (live != null) {
                        // The GPU draws every frame; the models look for the subject now and then
                        // on a small copy of one.
                        if (finding?.isActive != true && System.nanoTime() - foundAt >= live.findGapMs() * 1_000_000) {
                            finding = launch {
                                val frame = view.grabFrame()
                                if (frame != null) {
                                    val (pixels, w, h) = frame
                                    val mask = withContext(Dispatchers.Default) { live.findSubject(pixels, w, h) }
                                    if (mask != null) view.setSubject(mask, pixels, w, h) else view.clearSubject()
                                }
                                foundAt = System.nanoTime()
                            }
                        }
                        view.setBlur(live.blurShare(System.nanoTime()))
                    }
                    delay(PORTRAIT_TICK_MS)
                }
            }
        } finally {
            opened?.stop()
            view.setPortrait(false)
        }
    }
    val destroyed by rememberUpdatedState(onSurfaceDestroyed)
    var freeze by remember { mutableStateOf<ImageBitmap?>(null) }
    // The held frame fades into the live picture rather than vanishing in one step.
    var shownFreeze by remember { mutableStateOf<ImageBitmap?>(null) }
    val freezeAlpha = remember { Animatable(0f) }
    LaunchedEffect(freeze) {
        val held = freeze
        if (held != null) {
            shownFreeze = held
            freezeAlpha.snapTo(1f)
        } else if (shownFreeze != null) {
            freezeAlpha.animateTo(0f, tween(UNFREEZE_FADE_MS))
            shownFreeze = null
        }
    }

    Box(modifier) {
        AndroidView(
            factory = { ctx ->
                PreviewTextureView(
                    ctx,
                    gpu = gpu,
                    onReady = { ready(it) },
                    onDestroyed = { destroyed() },
                    onFreeze = { freeze = it?.asImageBitmap() },
                    onFrameDrawn = { nanos, blurred -> portraitRun?.frameDrawn(nanos, blurred) },
                ).also { textureView = it }
            },
            update = { view ->
                view.setBufferSize(previewSize)
                view.setLive(live)
                // Read here, so new parameters only re-run this update, not the composition.
                view.setFilter(look, enhance(), iso())
            },
            modifier = Modifier.fillMaxSize(),
        )
        shownFreeze?.let {
            // Cropped, never stretched: the camera may be switching to a differently shaped picture.
            Image(
                bitmap = it,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = freezeAlpha.value }.blur(FREEZE_BLUR),
            )
        }
    }
}

private val FREEZE_BLUR = 12.dp
/**
 * How often Portrait's loop checks whether the models should look again and eases the blur; the
 * GPU itself draws every camera frame.
 */
private const val PORTRAIT_TICK_MS = 33L
private const val UNFREEZE_FADE_MS = 220

private class PreviewTextureView(
    context: Context,
    /** Draw through a [PreviewRenderer]; see [CameraPreview]. */
    private val gpu: Boolean,
    private val onReady: (SurfacePreviewTarget) -> Unit,
    private val onDestroyed: () -> Unit,
    private val onFreeze: (Bitmap?) -> Unit,
    private val onFrameDrawn: (Long, Boolean) -> Unit = { _, _ -> },
) : TextureView(context), TextureView.SurfaceTextureListener {

    private var bufferSize: PixelSize? = null
    private var surface: Surface? = null
    private val filter = PreviewFilter(this)

    /** Draws every frame onto this view; null when not wanted or GL couldn't start (the camera then draws straight here). */
    private var renderer: PreviewRenderer? = null
    /** The surface the camera streams into: the renderer's, or this view's own. */
    private var cameraSurface: Surface? = null
    private var rendererFailed = false

    init {
        surfaceTextureListener = this
    }

    /** Showing the last frame (or, if it couldn't be copied, nothing) until the restarted camera sends one. */
    private var frozen = false
    private var sawRestart = false
    private var awaitingFrame = false
    private val unfreezeFallback = Runnable { unfreeze() }

    fun setBufferSize(size: PixelSize) {
        if (size == bufferSize) return
        // Until the camera reopens, the old size's frames would show squeezed into the new buffer,
        // which looks like the picture stretching. Hold the last frame instead.
        if (bufferSize != null) freeze()
        bufferSize = size
        surfaceTexture?.let(::report)
    }

    fun setLive(live: Boolean) {
        if (!live) {
            freeze()
            sawRestart = true
        } else if (frozen && sawRestart && !awaitingFrame) {
            awaitingFrame = true
            // Never leave the picture frozen if the first frame is somehow missed.
            removeCallbacks(unfreezeFallback)
            postDelayed(unfreezeFallback, UNFREEZE_FALLBACK_MS)
        }
    }

    fun setFilter(look: ShotLook, enhance: EnhanceParams?, iso: Int?) = filter.update(look, enhance, iso)

    fun setPortrait(on: Boolean) {
        renderer?.setPortrait(on)
    }

    fun setBlur(share: Float) {
        renderer?.setBlur(share)
    }

    fun setSubject(mask: FloatArray, pixels: IntArray, width: Int, height: Int) {
        renderer?.setSubject(mask, pixels, width, height)
    }

    fun clearSubject() {
        renderer?.clearSubject()
    }

    /**
     * A small upright copy of the next camera frame for Portrait's models (ARGB, width, height),
     * or null while there's no live picture or no GPU drawing.
     */
    suspend fun grabFrame(): Triple<IntArray, Int, Int>? {
        if (frozen) return null
        val drawing = renderer ?: return null
        return withTimeoutOrNull(GRAB_TIMEOUT_MS) {
            suspendCancellableCoroutine { done ->
                drawing.grab(PORTRAIT_LONG_SIDE) { pixels, w, h -> if (done.isActive) done.resume(Triple(pixels, w, h)) }
            }
        }
    }

    private fun freeze() {
        if (frozen || !isAvailable || width == 0 || height == 0) return
        frozen = true
        sawRestart = false
        awaitingFrame = false
        removeCallbacks(unfreezeFallback)
        // A small copy is plenty under the blur, and quick to take.
        val snapshot = runCatching {
            getBitmap((width / FREEZE_SCALE).coerceAtLeast(1), (height / FREEZE_SCALE).coerceAtLeast(1))
        }.getOrNull()
        if (snapshot != null) onFreeze(snapshot) else alpha = 0f
    }

    private fun unfreeze() {
        if (!frozen) return
        frozen = false
        sawRestart = false
        awaitingFrame = false
        removeCallbacks(unfreezeFallback)
        alpha = 1f
        onFreeze(null)
    }

    private fun report(texture: SurfaceTexture) {
        val size = bufferSize ?: return
        texture.setDefaultBufferSize(size.width, size.height)
        val own = surface ?: Surface(texture).also { surface = it }
        renderer?.resize(size)
        if (cameraSurface == null) cameraSurface = startRenderer(own, size) ?: own
        onReady(SurfacePreviewTarget(cameraSurface!!, size.width, size.height))
    }

    /** The GPU drawing onto [own], and the surface the camera should stream into; null to draw straight. */
    private fun startRenderer(own: Surface, size: PixelSize): Surface? {
        if (!gpu || rendererFailed) return null
        val drawing = PreviewRenderer(own)
        return runCatching { drawing.start(size) }
            .onSuccess {
                drawing.onFrame = onFrameDrawn
                renderer = drawing
            }
            .onFailure {
                // The picture still shows, drawn straight by the camera; only Portrait's live blur is lost.
                DiagnosticLog.record("Preview", "GPU preview unavailable; drawing the camera straight", it)
                rendererFailed = true
                drawing.release()
            }
            .getOrNull()
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = report(texture)

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        onDestroyed()
        renderer?.release()
        renderer = null
        cameraSurface = null
        surface?.release()
        surface = null
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        if (awaitingFrame) unfreeze()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(unfreezeFallback)
        super.onDetachedFromWindow()
    }

    private companion object {
        const val FREEZE_SCALE = 4
        /** Long side of the frame Portrait's models look at. */
        const val PORTRAIT_LONG_SIDE = 320
        const val GRAB_TIMEOUT_MS = 1_000L
        const val UNFREEZE_FALLBACK_MS = 1500L
    }
}

@Composable
private fun BottomBar(
    state: CameraUiState,
    onModeChange: (CaptureMode) -> Unit,
    onCapture: () -> Unit,
    onSwitch: () -> Unit,
    onOpenPhoto: (String) -> Unit,
    onDocumentPages: (List<Uri>) -> Unit,
) {
    val haptics = rememberHaptics()
    Column(
        Modifier
            .fillMaxWidth()
            // See-through, so a full-screen preview carries on behind the shutter like the phone's own camera.
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))))
            // The extra room at the bottom holds the folded tab bar's handle, clear of the shutter.
            .padding(top = 8.dp, bottom = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // While recording the mode can't change; keep the space so the shutter doesn't jump.
        Box(Modifier.height(MODE_ROW_HEIGHT), contentAlignment = Alignment.Center) {
            if (!state.recording) {
                ModeCarousel(
                    selected = state.mode,
                    onSelect = onModeChange,
                    onDocumentPages = onDocumentPages,
                    available = state.availableModes,
                    locked = state.availableModes.filterTo(mutableSetOf()) { state.isLocked(it.feature) },
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (!state.recording) GalleryThumbnail(
                    state.lastCaptureUri,
                    saving = state.photosSaving > 0,
                    instant = state.instantThumbnail,
                    instantUri = state.instantThumbnailUri,
                    onOpenPhoto = onOpenPhoto,
                )
            }
            if (state.mode.isVideo) {
                RecordButton(
                    recording = state.recording,
                    busy = state.isCapturing,
                    enabled = state.cameraState is CameraState.Previewing || state.recording,
                    onClick = onCapture,
                )
            } else {
                ShutterButton(
                    busy = state.isCapturing,
                    counting = state.countdown != null,
                    sweeping = state.sweeping,
                    finishDescription = if (state.objectCapturing) R.string.cd_finish_object else R.string.cd_finish_panorama,
                    enabled = state.cameraState is CameraState.Previewing,
                    onClick = onCapture,
                )
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                if (state.canSwitchCamera && !state.recording) {
                    // The arrows spin half a turn on every switch.
                    var turns by remember { mutableStateOf(0) }
                    val spin by animateFloatAsState(turns * 180f, spring(stiffness = Spring.StiffnessLow), label = "switch spin")
                    val description = stringResource(R.string.cd_switch_camera)
                    Box(
                        Modifier
                            .size(52.dp)
                            .glass()
                            .clickable(role = Role.Button, onClickLabel = description) {
                                haptics.tick()
                                turns++
                                onSwitch()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.Cameraswitch,
                            contentDescription = description,
                            tint = Color.White,
                            modifier = Modifier.size(24.dp).rotate(spin + LocalIconRotation.current),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Glass pro shutter: a white ring around a white disc that sinks in when pressed. While a photo is
 * being taken a warm arc runs around the ring; during a timer the disc turns red to cancel.
 */
@Composable
private fun ShutterButton(
    busy: Boolean,
    counting: Boolean,
    sweeping: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    finishDescription: Int = R.string.cd_finish_panorama,
) {
    val description = stringResource(
        when {
            counting -> R.string.cd_cancel_timer
            sweeping -> finishDescription
            else -> R.string.cd_shutter
        },
    )
    val haptics = rememberHaptics()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 0.86f else 1f,
        spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "shutter press",
    )
    val disc by animateColorAsState(
        when {
            !enabled -> Color.White.copy(alpha = 0.35f)
            counting || sweeping -> Glass.Recording
            else -> Color.White
        },
        label = "shutter colour",
    )
    Box(
        Modifier
            .size(80.dp)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled && !busy, onClickLabel = description) {
                haptics.confirm()
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxSize().border(3.dp, Color.White.copy(alpha = 0.9f), CircleShape))
        Box(Modifier.size(64.dp).scale(scale).background(disc, CircleShape))
        if (busy) BusyArc(Modifier.fillMaxSize())
    }
}

/** A short accent arc chasing round the shutter ring while a shot is being taken. */
@Composable
private fun BusyArc(modifier: Modifier) {
    val transition = rememberInfiniteTransition(label = "busy")
    val angle by transition.animateFloat(
        0f,
        360f,
        infiniteRepeatable(tween(BUSY_TURN_MS, easing = LinearEasing)),
        label = "busy angle",
    )
    Canvas(modifier) {
        val stroke = 3.dp.toPx()
        drawArc(
            color = Glass.Accent,
            startAngle = angle - 90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(stroke / 2, stroke / 2),
            size = Size(size.width - stroke, size.height - stroke),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}

/** Red record button that morphs into a rounded stop square while recording. */
@Composable
private fun RecordButton(recording: Boolean, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val description = stringResource(if (recording) R.string.cd_stop_recording else R.string.cd_start_recording)
    val haptics = rememberHaptics()
    val springy = spring<Dp>(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow)
    val size by animateDpAsState(if (recording) 30.dp else 62.dp, springy, label = "record size")
    val corner by animateDpAsState(if (recording) 8.dp else 31.dp, springy, label = "record corner")
    val color = if (enabled) Glass.Recording else Color.White.copy(alpha = 0.35f)
    Box(
        Modifier
            .size(80.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled && !busy, onClickLabel = description) {
                haptics.confirm()
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxSize().border(3.dp, Color.White.copy(alpha = 0.9f), CircleShape))
        Box(Modifier.size(size).background(color, RoundedCornerShape(corner)))
        if (busy) BusyArc(Modifier.fillMaxSize())
    }
}

@Composable
private fun ErrorMessage(error: CameraError, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val text = when (error) {
        CameraError.CAMERA_IN_USE -> R.string.error_in_use
        CameraError.CAMERA_DISABLED -> R.string.error_disabled
        CameraError.PERMISSION_DENIED -> R.string.error_permission
        CameraError.NO_CAMERA -> R.string.error_no_camera
        CameraError.DEVICE_ERROR -> R.string.error_device
    }
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(alpha = 0.7f))
            .clickable(onClick = onRetry)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(text), color = Color.White, style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(R.string.error_tap_to_retry), color = Color.White.copy(alpha = 0.7f))
    }
}

/** Tells the view model when the app comes to the front or goes to the background. */
@Composable
private fun TrackForeground(onForegroundChanged: (Boolean) -> Unit) {
    val owner = LocalLifecycleOwner.current
    val callback by rememberUpdatedState(onForegroundChanged)
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> callback(true)
                Lifecycle.Event.ON_STOP -> callback(false)
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

/** Camera apps own the whole screen: the status bar hides, and a swipe from the top shows it briefly. */
@Composable
private fun HideStatusBar() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.findActivity()?.window ?: return@DisposableEffect onDispose { }
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
        onDispose { controller.show(WindowInsetsCompat.Type.statusBars()) }
    }
}

/** Reports the phone's physical rotation (0..359) for photo orientation while the UI stays portrait. */
@Composable
private fun TrackDeviceRotation(onRotation: (Int) -> Unit) {
    val context = LocalContext.current
    val callback by rememberUpdatedState(onRotation)
    DisposableEffect(context) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation != ORIENTATION_UNKNOWN) callback(orientation)
            }
        }
        if (listener.canDetectOrientation()) listener.enable()
        onDispose { listener.disable() }
    }
}

/** Plays the shutter click and timer ticks the view model asks for. */
@Composable
private fun ShutterSounds(viewModel: CameraViewModel) {
    val sound = remember { MediaActionSound() }
    DisposableEffect(sound) {
        sound.load(MediaActionSound.SHUTTER_CLICK)
        sound.load(MediaActionSound.FOCUS_COMPLETE)
        sound.load(MediaActionSound.START_VIDEO_RECORDING)
        sound.load(MediaActionSound.STOP_VIDEO_RECORDING)
        onDispose { sound.release() }
    }
    LaunchedEffect(viewModel, sound) {
        viewModel.effects.collect { effect ->
            when (effect) {
                CameraEffect.SHUTTER -> sound.play(MediaActionSound.SHUTTER_CLICK)
                CameraEffect.TIMER_TICK -> sound.play(MediaActionSound.FOCUS_COMPLETE)
                CameraEffect.RECORDING_STARTED -> sound.play(MediaActionSound.START_VIDEO_RECORDING)
                CameraEffect.RECORDING_STOPPED -> sound.play(MediaActionSound.STOP_VIDEO_RECORDING)
            }
        }
    }
}

/** The screen doesn't sleep in the middle of a recording. */
@Composable
private fun KeepScreenOn(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, on) {
        view.keepScreenOn = on
        onDispose { view.keepScreenOn = false }
    }
}

/**
 * Asks for the microphone once, the first time a video mode with sound is opened. Declining is
 * fine: videos are then recorded silent.
 */
@Composable
private fun RequestMicrophone(wanted: Boolean) {
    val context = LocalContext.current
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(wanted) {
        if (!wanted || asked) return@LaunchedEffect
        asked = true
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

/**
 * Asks for the location the first time Sky view opens without it: the sky depends on where you
 * stand. Declining leaves Sky view saying it needs the location.
 */
@Composable
private fun RequestLocationForSky(wanted: Boolean, onAllowed: () -> Unit) {
    val context = LocalContext.current
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.any { it }) onAllowed()
    }
    LaunchedEffect(wanted) {
        if (!wanted || asked) return@LaunchedEffect
        asked = true
        val have = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (!have) launcher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
}

/**
 * Turns Save location on from the camera screen: straight away when the location is already
 * allowed, otherwise once the user allows it. Declining leaves it off.
 */
@Composable
private fun rememberGeotagSwitch(onAllowed: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.any { it }) onAllowed()
    }
    return {
        val permissions = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (permissions.any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) onAllowed() else launcher.launch(permissions)
    }
}

/** Turns the display to full brightness while the white screen flash is showing. */
@Composable
private fun ScreenFlashBrightness(active: Boolean) {
    val activity = LocalContext.current.findActivity()
    DisposableEffect(active, activity) {
        val window = activity?.window
        if (!active || window == null) return@DisposableEffect onDispose { }
        val previous = window.attributes.screenBrightness
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        onDispose {
            window.attributes = window.attributes.apply {
                screenBrightness = if (previous >= 0f) previous else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
    }
}

/** Reads the scanner's pages (in its own cache) off the main thread and hands them on to be saved. */
private fun saveScannedPages(context: Context, uris: List<Uri>, save: (List<ScannedPage>) -> Unit) {
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch(kotlinx.coroutines.CoroutineName("scanned-pages")) {
        val pages = uris.mapNotNull { uri ->
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                ScannedPage(bytes, bounds.outWidth, bounds.outHeight)
            }.getOrNull()
        }
        if (pages.isNotEmpty()) save(pages)
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal val TOP_BAR_HEIGHT = 56.dp
private const val BUSY_TURN_MS = 900
private const val BLINK_MS = 280
private const val FRAME_MS = 280
private val SHAPE_BLUR = 16.dp
private const val BLINK_ALPHA = 0.6f
private val MODE_ROW_HEIGHT = 36.dp

/** Fewest Object mode photos worth offering to the 3D Scanner (ScanMath.MIN_SHOTS). */
private const val MIN_SHOTS_FOR_3D = 4
