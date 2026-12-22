package com.camoron.feature.camera

import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camoron.core.common.DiagnosticLog
import com.camoron.domain.model.AspectRatioSetting
import com.camoron.domain.model.CameraCapabilities
import com.camoron.domain.model.CameraError
import com.camoron.domain.model.ImagePoint
import com.camoron.domain.model.CameraExtension
import com.camoron.domain.model.CameraSettings
import com.camoron.domain.model.CameraState
import com.camoron.domain.model.CapturedImage
import com.camoron.domain.model.DeviceProfile
import com.camoron.domain.model.EnhanceMath
import com.camoron.domain.model.EnhanceParams
import com.camoron.domain.model.FlashMode
import com.camoron.domain.model.FocusTarget
import com.camoron.domain.model.GeoPlace
import com.camoron.domain.model.GeoPoint
import com.camoron.domain.model.GeoStamp
import com.camoron.domain.model.Histogram
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.LookMatrix
import com.camoron.domain.model.Entitlement
import com.camoron.domain.model.Feature
import com.camoron.domain.model.ManualSettings
import com.camoron.domain.model.NightSetting
import com.camoron.domain.model.ObjectCapturePlan
import com.camoron.domain.model.PanoramaPlan
import com.camoron.domain.model.ProPreset
import com.camoron.domain.model.PhotoAdjustments
import com.camoron.domain.model.PixelSize
import com.camoron.domain.model.SkyCatalogue
import com.camoron.domain.model.ShotLook
import com.camoron.domain.model.SkyObjectSize
import com.camoron.domain.model.TimelapseSpeed
import com.camoron.domain.model.TimerSetting
import com.camoron.domain.model.VideoKind
import com.camoron.domain.model.VideoResolution
import com.camoron.domain.usecase.FeatureGate
import com.camoron.domain.usecase.ObserveTrial
import com.camoron.domain.model.VideoSpec
import com.camoron.domain.model.WhiteBalance
import com.camoron.domain.model.ZoomPreset
import com.camoron.domain.portrait.PortraitAutoBlur
import com.camoron.domain.portrait.PortraitMatte
import com.camoron.domain.repository.CameraController
import com.camoron.domain.repository.LocationProvider
import com.camoron.domain.repository.MediaRepository
import com.camoron.domain.repository.PendingVideo
import com.camoron.domain.repository.PreviewTarget
import com.camoron.domain.repository.RotationSensor
import com.camoron.domain.repository.SkyCatalogueSource
import com.camoron.domain.repository.SettingsRepository
import com.camoron.domain.usecase.CaptureAndSavePhoto
import com.camoron.domain.usecase.PlanZoomPresets
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.cos
import kotlin.math.sqrt
import kotlin.math.sign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import javax.inject.Inject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Capture modes in carousel order. Video modes record; the rest take photos. */
enum class CaptureMode(val video: VideoKind? = null) {
    SLOW_MOTION(VideoKind.SLOW_MOTION),
    TIMELAPSE(VideoKind.TIMELAPSE),
    CINEMATIC(VideoKind.CINEMATIC),
    VIDEO(VideoKind.STANDARD),
    PHOTO,
    /** A photo with the people kept sharp and the background blurred. */
    PORTRAIT,
    /** Our own multi-frame RAW pipeline: a burst merged and developed on the phone, for more detail. */
    DETAIL,
    /**
     * The sensor's full resolution, e.g. 50 MP where Photo takes 12.5 MP: 4:3, at 1x, saved as the
     * camera took it, since looks and optimisation can't fit a picture that size in memory.
     */
    HIGHRES,
    /** Front and back cameras at once: the other side's picture in a corner of the photo. */
    DUAL,
    /** A photo with where and when it was taken printed on it, like a site or survey photo. */
    GEOTAG,
    PRO,
    PANORAMA,
    /**
     * AR object capture: walk once around an object and a photo is taken at every 15°, guided by a
     * ring drawn around it; the set is saved together for building a 3D model.
     */
    OBJECT,
    /** The camera with the stars, planets and constellations it points at named on top. */
    SKY;

    val isVideo: Boolean get() = video != null

    /** What unlocks this mode once the free trial is over; null for Photo, which is always open. */
    val feature: Feature?
        get() = when (this) {
            SLOW_MOTION -> Feature.SLOW_MOTION
            TIMELAPSE -> Feature.TIMELAPSE
            CINEMATIC -> Feature.CINEMATIC_VIDEO
            VIDEO -> Feature.VIDEO
            PHOTO -> null
            PORTRAIT -> Feature.PORTRAIT
            DETAIL -> Feature.RAW_CAPTURE
            HIGHRES -> Feature.HIGH_RES
            DUAL -> Feature.DUAL_CAMERA
            GEOTAG -> Feature.GEO_TAG_MODE
            PRO -> Feature.PRO_MODE_CONTROLS
            PANORAMA -> Feature.PANORAMA
            OBJECT -> Feature.OBJECT_CAPTURE
            SKY -> Feature.SKY_VIEW
        }
}

private val featureGate = FeatureGate()

data class CameraUiState(
    val cameraState: CameraState = CameraState.Closed,
    val selectedCamera: CameraCapabilities? = null,
    val canSwitchCamera: Boolean = false,
    val previewSize: PixelSize? = null,
    val mode: CaptureMode = CaptureMode.PHOTO,
    val settings: ManualSettings = ManualSettings.AUTO,
    val cameraSettings: CameraSettings = CameraSettings(),
    val isCapturing: Boolean = false,
    /** Photos taken whose enhancement and saving are still running. */
    val photosSaving: Int = 0,
    /** Dual capture: the second camera's preview size, null until known or where it can't run. */
    val dualInsetSize: PixelSize? = null,
    /** Dual capture: the second camera is streaming beside the main one. */
    val dualOpen: Boolean = false,
    /** Dual capture: this phone wouldn't run both cameras together. */
    val dualFailed: Boolean = false,
    /** The latest shot, shown in the thumbnail the moment it is taken, before the photo is saved. */
    val instantThumbnail: ImageBitmap? = null,
    /** The saved photo [instantThumbnail] stands for, once it is saved. */
    val instantThumbnailUri: String? = null,
    val rawEnabled: Boolean = false,
    /** Portrait's exposure compensation, in the camera's steps; auto exposure does the rest. */
    val portraitExposure: Int = 0,
    /** Portrait: where the user last tapped the preview (0 to 1 across it), to keep that subject sharp. */
    val portraitFocus: ImagePoint? = null,
    /** Seconds left on the self-timer, or null when no countdown is running. */
    val countdown: Int? = null,
    /** The screen is lit white to act as a flash for the front camera. */
    val screenFlash: Boolean = false,
    val lastCaptureUri: String? = null,
    /** Local law requires the shutter sound, whatever the setting says. */
    val shutterSoundForced: Boolean = false,
    /** Zoom buttons for the current side (front or back), only those the hardware supports. */
    val zoomPresets: List<ZoomPreset> = emptyList(),
    /** Zoom of the open camera itself (1 = no zoom on that camera). */
    val zoomRatio: Float = 1f,
    /** How wide the open camera is relative to the main one: 1, or e.g. 0.5 for a separate ultra-wide. */
    val lensBase: Float = 1f,
    val macroAvailable: Boolean = false,
    val macro: Boolean = false,
    /** Modes this phone can really do on the open side; the others are not offered at all. */
    val availableModes: Set<CaptureMode> = CaptureMode.entries.toSet(),
    /** Plus during the free trial (or once bought); Free after it, when Plus features show a lock. */
    val entitlement: Entitlement = Entitlement.Plus,
    /** A locked Plus feature was tapped: explain Camoron Plus. */
    val plusPrompt: Boolean = false,
    /** The phone maker's own mode (Night or HDR) the open session runs, or null for the normal camera. */
    val activeExtension: CameraExtension? = null,
    /** A night photo is being taken: the user should hold still. */
    val nightCapturing: Boolean = false,
    /** The stars and constellations for Sky view, once loaded. */
    val skyCatalogue: SkyCatalogue? = null,
    /** Geo Tag: the place last looked up near the phone, and where it was looked up. */
    val geoPlace: GeoPlace? = null,
    val geoPlacePoint: GeoPoint? = null,
    /** Geo Tag: the latest location fix, shown on the preview's card. */
    val geoPoint: GeoPoint? = null,
    /** Frames taken so far while a panorama is being swept, or null when none is. */
    val panoramaFrames: Int? = null,
    /** Where the sweep is heading, for the on-screen guide; null when no panorama is being swept. */
    val panoramaGuide: PanoramaGuide? = null,
    /** Pro mode's ready-made starting point last picked, if any. */
    val proPreset: ProPreset? = null,
    /** AR object capture in progress, for its ring around the object; null when none is running. */
    val objectGuide: ObjectCaptureGuide? = null,
    /** Panorama sweeps up or down (tilting the phone) instead of sideways. */
    val panoramaVertical: Boolean = false,
    /** System.nanoTime() when the current recording started, or null when not recording. */
    val recordingStartedNanos: Long? = null,
    val event: CameraEvent? = null,
) {
    val recording: Boolean get() = recordingStartedNanos != null

    val panoramaSweeping: Boolean get() = panoramaFrames != null

    val objectCapturing: Boolean get() = objectGuide != null

    /** A panorama or an object capture is running: the mode and camera stay put until it ends. */
    val sweeping: Boolean get() = panoramaSweeping || objectCapturing

    /** How the camera is set up for the current video mode, or null in a photo mode. */
    val videoSpec: VideoSpec?
        get() = mode.video?.let { VideoSpec(it, cameraSettings.videoResolution, cameraSettings.timelapseSpeed) }

    /** 4K is offered where this camera and the phone's encoder can do it. */
    val showResolutionControl: Boolean
        get() = mode.isVideo && mode != CaptureMode.SLOW_MOTION &&
            selectedCamera?.videoResolutions?.contains(VideoResolution.UHD) == true

    /** [feature] needs Camoron Plus and the free trial is over. */
    fun isLocked(feature: Feature?): Boolean = feature != null && !featureGate.isEnabled(feature, entitlement)

    /** Timer and aspect ratio belong to photos; a panorama takes its own shape. */
    val showPhotoControls: Boolean get() = !mode.isVideo && mode != CaptureMode.PANORAMA && mode != CaptureMode.OBJECT

    /** High-Res on a camera that can take bigger photos than usual. */
    val highResActive: Boolean
        get() = mode == CaptureMode.HIGHRES && selectedCamera?.highResJpegSize != null &&
            (cameraState as? CameraState.Previewing)?.capabilities?.let { it.highResJpegSize != null } != false

    /** High-Res is open on a camera (or phone) that has no bigger photos to give. */
    val highResUnavailable: Boolean
        get() = mode == CaptureMode.HIGHRES && cameraState is CameraState.Previewing && !highResActive

    /** The photo shape in use: High-Res is always the sensor's full 4:3. */
    val photoAspect: AspectRatioSetting
        get() = if (highResActive) AspectRatioSetting.RATIO_3_4 else cameraSettings.aspectRatio

    val showAspectControl: Boolean get() = showPhotoControls && !highResActive

    /** Dual capture is open, but the phone won't run the second camera beside this one. */
    val dualUnavailable: Boolean get() = mode == CaptureMode.DUAL && dualFailed

    /** Pro has the full set of dials; the other modes keep exposure automatic. */
    val showExposureControl: Boolean get() = false

    /**
     * The zoom buttons above the shutter. Portrait keeps it simple: up to three from 1x up and no
     * slider, as its blur is set from what is in the frame ([PortraitAutoBlur]).
     */
    val shownZoomPresets: List<ZoomPreset>
        get() = if (mode == CaptureMode.PORTRAIT) PortraitAutoBlur.zoomPresets(zoomPresets) else zoomPresets

    /** Portrait shows only its zoom buttons (and the flash up top): no looks or macro. */
    val showLensExtras: Boolean get() = mode != CaptureMode.PORTRAIT

    /** What the camera's exposure should be in the current mode. */
    val modeSettings: ManualSettings
        get() = when (mode) {
            CaptureMode.PRO -> settings
            CaptureMode.PORTRAIT -> ManualSettings.AUTO.copy(exposureCompensation = portraitExposure)
            else -> ManualSettings.AUTO
        }

    /** Save location applies to every kind of photo; Sky view always uses the location anyway. */
    val showGeotagControl: Boolean get() = !mode.isVideo && mode != CaptureMode.SKY && mode != CaptureMode.GEOTAG

    /** Zoom as the user thinks of it, relative to the main camera. */
    val displayZoom: Float get() = lensBase * zoomRatio

    /** The zoom button to highlight: the widest preset at or below the current zoom, on this camera. */
    val activePreset: ZoomPreset?
        get() {
            val cameraId = selectedCamera?.cameraId ?: return null
            return zoomPresets.filter { it.cameraId == cameraId && it.zoomRatio <= zoomRatio + ZOOM_EPSILON }
                .maxByOrNull { it.zoomRatio }
        }

    /** RAW is a Pro mode option, and only on cameras that can deliver it. */
    val rawActive: Boolean
        get() = rawEnabled && mode == CaptureMode.PRO && selectedCamera?.supportsRaw == true

    /** Detail mode merges RAW frames, on cameras that can deliver them; elsewhere it takes normal photos. */
    val detailActive: Boolean
        get() = mode == CaptureMode.DETAIL && selectedCamera?.supportsRaw == true

    /** The session carries a RAW stream, for Pro's DNGs or Detail's bursts. */
    val rawStream: Boolean get() = rawActive || detailActive

    /**
     * RAW frames to merge for the next photo, or 0 for a normal one. RAW frames are the whole
     * sensor, so a zoomed shot is a normal photo. Dim light gets a longer burst.
     */
    val detailFrames: Int
        get() = when {
            !detailActive || zoomRatio != 1f -> 0
            indoorLight -> DETAIL_LOW_LIGHT_FRAMES
            else -> DETAIL_FRAMES
        }

    val shutterSoundOn: Boolean get() = cameraSettings.shutterSound || shutterSoundForced

    /**
     * The maker's Night mode runs its own exposure, so there is no flash choice while it is open.
     * In video the flash is a steady light, which needs a real flash unit.
     */
    val showFlashControl: Boolean
        get() = if (mode.isVideo) {
            selectedCamera?.hasFlash == true
        } else if (mode == CaptureMode.PANORAMA || mode == CaptureMode.OBJECT || mode == CaptureMode.SKY || mode == CaptureMode.DETAIL) {
            false
        } else {
            selectedCamera?.supportsFlashControl == true && activeExtension == null
        }

    /** Night is a Photo mode option; Pro mode is for exposures the user sets by hand. */
    val showNightControl: Boolean get() = mode == CaptureMode.PHOTO

    /** The live exposure says it is dark: a long shutter at a high ISO. */
    val lowLight: Boolean
        get() {
            val exposure = (cameraState as? CameraState.Previewing)?.liveExposure ?: return false
            return exposure.iso * (exposure.exposureTimeNs / 1e9) >= LOW_LIGHT_EXPOSURE
        }

    /** Flash set to always fire wins over Night. */
    private val flashForced: Boolean
        get() = cameraSettings.flash == FlashMode.ON && selectedCamera?.supportsFlashControl == true

    /** The next photo is a night photo (the maker's Night mode, or our own multi-frame merge). */
    val nightActive: Boolean
        get() = showNightControl && !flashForced && when (cameraSettings.night) {
            NightSetting.OFF -> false
            NightSetting.ON -> true
            // Flash on Auto means the user wants the flash in the dark, so Night on Auto steps aside.
            NightSetting.AUTO -> cameraSettings.flash != FlashMode.AUTO && (activeExtension == CameraExtension.NIGHT || lowLight)
        }

    /** Indoors: dimmer than daylight, though not dark enough for Night. */
    private val indoorLight: Boolean
        get() {
            val exposure = (cameraState as? CameraState.Previewing)?.liveExposure ?: return false
            return exposure.iso * (exposure.exposureTimeNs / 1e9) >= INDOOR_EXPOSURE
        }

    /**
     * Frames to merge for the next photo, or 0 for a single frame: a long burst at night, and a
     * short one indoors, where a single frame is already noisy and smeared by noise reduction. The
     * maker's own modes merge frames themselves, and flash or the screen light needs a single frame.
     */
    val burstFrames: Int
        get() = when {
            activeExtension != null || (mode != CaptureMode.PHOTO && mode != CaptureMode.PORTRAIT && mode != CaptureMode.GEOTAG) -> 0
            nightActive -> NIGHT_FRAMES
            indoorLight && cameraSettings.flash == FlashMode.OFF -> INDOOR_FRAMES
            else -> 0
        }

    /**
     * The maker's own mode to open, if any. Night set to On on a camera whose maker offers its own
     * Night mode uses that; Night on Auto keeps the normal camera, because deciding when it is dark
     * needs the live exposure only it reports. Otherwise Phone's HDR uses the maker's HDR mode (or
     * its automatic mode) for normal photos.
     */
    val wantedExtension: CameraExtension?
        get() {
            if (!showNightControl || flashForced || macro) return null
            val offered = selectedCamera?.extensions.orEmpty()
            if (cameraSettings.night == NightSetting.ON) return CameraExtension.NIGHT.takeIf { it in offered }
            if (!cameraSettings.phoneHdr) return null
            return listOf(CameraExtension.HDR, CameraExtension.AUTO).firstOrNull { it in offered }
        }
}

sealed interface CameraEvent {
    data class Saved(val uri: String) : CameraEvent
    data object CaptureFailed : CameraEvent
    data object RecordingFailed : CameraEvent
    /** The phone wasn't turned far enough for a second panorama frame. */
    data object PanoramaTooShort : CameraEvent
    /** An AR object capture saved [shots] photos as the set [setId]; [uri] is the last of them. */
    data class ObjectCaptured(val setId: String, val shots: Int, val uri: String) : CameraEvent
}

/** One-off cues for the UI, such as sounds. */
enum class CameraEffect { SHUTTER, TIMER_TICK, RECORDING_STARTED, RECORDING_STOPPED }

@HiltViewModel
class CameraViewModel @Inject constructor(
    private val camera: CameraController,
    private val captureAndSave: CaptureAndSavePhoto,
    private val settingsRepository: SettingsRepository,
    private val media: MediaRepository,
    private val planZoomPresets: PlanZoomPresets,
    private val location: LocationProvider,
    private val rotation: RotationSensor,
    private val skyCatalogues: SkyCatalogueSource,
    private val observeTrial: ObserveTrial,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<CameraEffect>(extraBufferCapacity = 4)
    val effects: SharedFlow<CameraEffect> = _effects.asSharedFlow()

    val histogram: StateFlow<Histogram?> = camera.histogram

    val focusTarget: StateFlow<FocusTarget?> = camera.focusTarget

    /**
     * Live enhancement for the preview, worked out from the camera's brightness histogram and eased
     * so it doesn't flicker; null when Enhance is off.
     */
    val enhanceParams: StateFlow<EnhanceParams?> = combine(
        camera.histogram,
        _uiState.map { it.cameraSettings.enhance }.distinctUntilChanged(),
    ) { histogram, on ->
        if (!on) null else histogram?.let { EnhanceMath.fromHistogram(it.bins) } ?: EnhanceParams.DEFAULT
    }.scan(null as EnhanceParams?) { previous, next ->
        if (previous == null || next == null) next else EnhanceMath.blend(previous, next, ENHANCE_EASING)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The file the current recording goes into. */
    private var pendingVideo: PendingVideo? = null

    private var profile = DeviceProfile(emptyList())

    /** Main cameras that list high-speed video but refused to open it for Camoron this run. */
    private val highSpeedRefused = mutableSetOf<String>()

    private var surface: PreviewTarget? = null

    /** Dual capture's corner preview, for the second camera. */
    private var insetSurface: PreviewTarget? = null
    private var companionJob: Job? = null
    private var timerJob: Job? = null

    /** Set to end the panorama being swept. */
    @Volatile
    private var panoramaStop = false

    /** Set to end the object capture running. */
    @Volatile
    private var objectStop = false

    /**
     * The app is on screen. Android takes the camera away from apps in the background (and reports
     * it as "disabled"), so the camera is closed when the app leaves and reopened when it returns.
     */
    private var foreground = true

    /** What the open (or opening) session was opened with, so repeated triggers don't reopen it. */
    private var openKey: OpenKey? = null
    private var retryJob: Job? = null
    private var retries = 0

    private data class OpenKey(
        val cameraId: String,
        val target: PreviewTarget,
        val raw: Boolean,
        val aspect: com.camoron.domain.model.StillAspect,
        val extension: CameraExtension?,
        val video: VideoSpec?,
        val highRes: Boolean,
    )

    @Volatile
    private var deviceRotation = 0

    /** Portrait width over height of the area the preview fills, used to crop full-screen photos. */
    private var displayAspect = DEFAULT_DISPLAY_ASPECT

    init {
        viewModelScope.launch {
            camera.state.collect { state ->
                _uiState.update { it.copy(cameraState = state) }
                when (state) {
                    is CameraState.Previewing -> {
                        retries = 0
                        onPreviewCapabilities(state.capabilities)
                    }
                    is CameraState.Error -> {
                        // Keep what was filmed before the camera went away.
                        if (pendingVideo != null) viewModelScope.launch { finishRecording() }
                        onCameraError(state.error)
                    }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch {
            // Video frames get the same look and enhancement as the preview, drawn by the camera's renderer.
            combine(enhanceParams, _uiState.map { it.cameraSettings.look }.distinctUntilChanged()) { enhance, look ->
                LookMatrix.forLook(look) to enhance
            }.collect { (look, enhance) -> camera.setVideoFilter(look, enhance) }
        }
        viewModelScope.launch {
            val latest = runCatching { media.latestCapture() }.getOrNull()
            _uiState.update { it.copy(lastCaptureUri = it.lastCaptureUri ?: latest) }
        }
        viewModelScope.launch {
            // Settings first, so the first session already has the right aspect ratio and flash.
            onSettingsChanged(settingsRepository.settings.first(), initial = true)
            // Once settings are known, follow the trial: when it ends, step off anything Plus.
            viewModelScope.launch {
                observeTrial().map { it.entitlement }.distinctUntilChanged().collect { entitlement ->
                    _uiState.update { it.copy(entitlement = entitlement) }
                    enforceEntitlement()
                }
            }
            profile = camera.deviceProfile()
            _uiState.update {
                it.copy(
                    canSwitchCamera = profile.bestCamera(LensFacing.FRONT) != null &&
                        profile.bestCamera(LensFacing.BACK) != null,
                    shutterSoundForced = profile.mustPlayShutterSound,
                )
            }
            (profile.bestCamera(LensFacing.BACK) ?: profile.cameras.firstOrNull())?.let { select(it) }
            // While taps of our own are still being saved, the store can echo an older value; the
            // screen already shows the newest, so those echoes are skipped rather than flickering back.
            settingsRepository.settings.collect {
                if (pendingSettingsWrites == 0) onSettingsChanged(it)
                enforceEntitlement()
            }
        }
    }

    /** The preview surface exists and has been sized; open the camera if it matches the selected one. */
    fun onSurfaceReady(target: PreviewTarget) {
        surface = target
        openIfReady()
    }

    fun onSurfaceDestroyed() {
        surface = null
        closeCamera()
    }

    fun onInsetSurfaceReady(target: PreviewTarget) {
        insetSurface = target
        syncCompanion()
    }

    fun onInsetSurfaceDestroyed() {
        insetSurface = null
        syncCompanion()
    }

    /** The camera on the other side from the open one, for Dual capture. */
    private fun companionFor(state: CameraUiState): CameraCapabilities? {
        val selected = state.selectedCamera ?: return null
        val facing = if (selected.lensFacing == LensFacing.FRONT) LensFacing.BACK else LensFacing.FRONT
        return profile.bestCamera(facing)
    }

    /** Dual capture: finds the second camera's preview size, so its corner preview can be laid out. */
    private fun prepareDual() {
        val state = _uiState.value
        if (state.mode != CaptureMode.DUAL) return
        val other = companionFor(state)
        viewModelScope.launch {
            val size = other?.let { runCatching { camera.companionPreviewSize(it.cameraId) }.getOrNull() }
            if (_uiState.value.mode != CaptureMode.DUAL) return@launch
            if (size == null) DiagnosticLog.info(TAG, "Dual capture isn't offered by this phone for camera ${other?.cameraId}")
            _uiState.update { it.copy(dualInsetSize = size, dualFailed = size == null, dualOpen = false) }
            syncCompanion()
        }
    }

    /** Opens the second camera when Dual capture is on and everything is ready, or closes it. */
    private fun syncCompanion() {
        val state = _uiState.value
        companionJob?.cancel()
        val target = insetSurface
        val size = state.dualInsetSize
        val other = companionFor(state)
        val wanted = state.mode == CaptureMode.DUAL && foreground && other != null && size != null && target != null &&
            target.width == size.width && target.height == size.height && state.cameraState is CameraState.Previewing
        if (!wanted) {
            if (state.dualOpen) {
                _uiState.update { it.copy(dualOpen = false) }
                companionJob = viewModelScope.launch { camera.closeCompanion() }
            }
            return
        }
        if (other == null || target == null) return
        companionJob = viewModelScope.launch {
            val ok = camera.openCompanion(other.cameraId, target)
            _uiState.update { it.copy(dualOpen = ok, dualFailed = !ok) }
        }
    }

    /** The app came to the front (true) or went to the background (false). */
    fun onForegroundChanged(foreground: Boolean) {
        if (this.foreground == foreground) return
        this.foreground = foreground
        if (foreground) openIfReady() else closeCamera()
        syncLocation()
        syncSky()
        syncGeoPlace()
    }

    /** Location was just allowed: start following it if anything wants it. */
    fun onLocationAllowed() {
        location.stop()
        syncLocation()
    }

    /** Follows the location only while the camera is on screen and Save location is on, or Sky view or Geo Tag needs it. */
    private fun syncLocation() {
        val mode = _uiState.value.mode
        val wanted = _uiState.value.cameraSettings.geotag || mode == CaptureMode.SKY || mode == CaptureMode.GEOTAG
        if (foreground && wanted) location.start() else location.stop()
    }

    private var geoPlaceJob: Job? = null

    /**
     * In Geo Tag, on screen: keeps the latest fix and the place's name up to date for the card,
     * looking the name up again only after the phone has moved.
     */
    private fun syncGeoPlace() {
        val wanted = foreground && _uiState.value.mode == CaptureMode.GEOTAG
        if (!wanted) {
            geoPlaceJob?.cancel()
            geoPlaceJob = null
            return
        }
        if (geoPlaceJob?.isActive == true) return
        geoPlaceJob = viewModelScope.launch {
            while (true) {
                val point = location.current() ?: location.approximate()
                if (point != null) {
                    _uiState.update { it.copy(geoPoint = point) }
                    val known = _uiState.value.geoPlacePoint
                    if (known == null || distanceMetres(known, point) > PLACE_REFRESH_METRES) {
                        val place = runCatching { location.place(point) }.getOrNull()
                        if (place != null) _uiState.update { it.copy(geoPlace = place, geoPlacePoint = point) }
                    }
                }
                delay(if (point == null) GEO_RETRY_MS else GEO_REFRESH_MS)
            }
        }
    }

    private var skyCompassOn = false

    /** In Sky view, on screen: the compass on and the catalogue loaded; otherwise the compass off. */
    private fun syncSky() {
        val wanted = foreground && _uiState.value.mode == CaptureMode.SKY
        if (wanted == skyCompassOn) return
        skyCompassOn = wanted
        if (!wanted) {
            rotation.stop()
            return
        }
        if (!rotation.start(compass = true)) DiagnosticLog.info(TAG, "No compass for Sky view")
        if (_uiState.value.skyCatalogue == null) {
            viewModelScope.launch {
                val catalogue = runCatching { skyCatalogues.load() }
                    .onFailure { DiagnosticLog.record(TAG, "Couldn't read the star catalogue", it) }
                    .getOrNull()
                _uiState.update { it.copy(skyCatalogue = catalogue) }
            }
        }
    }

    /** What Sky view needs each frame: where the phone points, where it is and whether the compass is trustworthy. */
    fun skyOrientation(): FloatArray? = rotation.orientation()

    fun skyLocation(): GeoPoint? = location.current() ?: location.approximate()

    fun skyCompassUnreliable(): Boolean = rotation.compassUnreliable()

    fun skyDeclination(point: GeoPoint, epochMillis: Long): Float = rotation.declinationDegrees(point, epochMillis)

    override fun onCleared() {
        location.stop()
        rotation.stop()
    }

    /** The user tapped the error message: try the camera again. */
    fun retryCamera() {
        retries = 0
        openKey = null
        openIfReady()
    }

    private fun closeCamera() {
        cancelTimer()
        panoramaStop = true
        objectStop = true
        retryJob?.cancel()
        openKey = null
        companionJob?.cancel()
        _uiState.update { it.copy(dualOpen = false) }
        viewModelScope.launch {
            // A recording in progress is saved before the camera goes.
            finishRecording()
            camera.close()
        }
    }

    /**
     * Losing the camera is usually temporary (another app grabbed it, or Android blocked it while the
     * app was briefly in the background), so try again a few times before leaving the error up.
     */
    private fun onCameraError(error: CameraError) {
        if (error == CameraError.PERMISSION_DENIED || error == CameraError.NO_CAMERA) return
        openKey = null
        if (!foreground || retries >= MAX_RETRIES) return
        retries++
        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            delay(RETRY_DELAY_MS * retries)
            openIfReady()
        }
    }

    fun onDeviceRotation(degrees: Int) {
        deviceRotation = degrees
    }

    fun onDisplayAspect(aspect: Float) {
        if (aspect > 0f) displayAspect = aspect
    }

    fun switchCamera() {
        if (_uiState.value.recording || _uiState.value.sweeping) return
        val current = _uiState.value.selectedCamera ?: return
        val facing = if (current.lensFacing == LensFacing.FRONT) LensFacing.BACK else LensFacing.FRONT
        val target = profile.bestCamera(facing) ?: return
        viewModelScope.launch {
            if (_uiState.value.macro) {
                _uiState.update { it.copy(macro = false) }
                camera.setMacro(false)
            }
            // A mode the other side can't do (High-Res, Detail or Pro on many front cameras) falls
            // back to Photo, so the session below opens straight into it.
            if (_uiState.value.mode !in modesFor(target)) {
                _uiState.update { it.copy(mode = CaptureMode.PHOTO, portraitFocus = null) }
            }
            select(target)
            // The other side's camera is now the corner one.
            prepareDual()
        }
    }

    /** A zoom button: zooms the open camera, or switches to a separate lens such as an ultra-wide. */
    fun selectZoomPreset(preset: ZoomPreset) {
        val state = _uiState.value
        if (state.highResActive) return
        if (state.selectedCamera?.cameraId == preset.cameraId) {
            setZoom(preset.zoomRatio)
            return
        }
        // Changing lens reopens the camera, which would end a recording.
        if (state.recording) return
        val target = profile.cameras.firstOrNull { it.cameraId == preset.cameraId } ?: return
        viewModelScope.launch { select(target, zoom = preset.zoomRatio) }
    }

    /** Pinch gesture: [scale] is the change since the last event (above 1 zooms in). */
    fun onPinch(scale: Float) {
        val selected = _uiState.value.selectedCamera ?: return
        val range = selected.zoomRange
        setZoom((_uiState.value.zoomRatio * scale).coerceIn(range.start, range.endInclusive))
    }

    /**
     * Macro: close-up focus, on the back cameras only. Uses the camera on this side that focuses
     * closest, switching to it if it isn't the open one, or zooms to the close-focusing lens a
     * camera hides behind it; back to the main camera at 1x when turned off.
     */
    fun toggleMacro() {
        val state = _uiState.value
        val selected = state.selectedCamera ?: return
        if (state.recording) return
        viewModelScope.launch {
            if (state.macro) {
                _uiState.update { it.copy(macro = false) }
                camera.setMacro(false)
                val main = profile.bestCamera(selected.lensFacing)
                if (main != null && main.cameraId != selected.cameraId) {
                    select(main)
                } else {
                    if (!selected.supportsMacro) setZoom(1f)
                    syncExtensionSession()
                }
                return@launch
            }
            if (selected.lensFacing != LensFacing.BACK) return@launch
            val target = macroCamera(selected) ?: return@launch
            // A camera that focuses close itself is used at 1x; otherwise zoom to its hidden macro lens.
            val zoom = if (target.supportsMacro) 1f else target.macroLensZoom ?: return@launch
            _uiState.update { it.copy(macro = true) }
            camera.setMacro(true)
            when {
                target.cameraId != selected.cameraId -> select(target, zoom)
                zoom != state.zoomRatio -> {
                    setZoom(zoom)
                    syncExtensionSession()
                }
                else -> syncExtensionSession()
            }
        }
    }

    fun setMode(mode: CaptureMode) {
        if (mode != _uiState.value.mode && _uiState.value.isLocked(mode.feature)) {
            showPlusPrompt()
            return
        }
        setModeUnchecked(mode)
    }

    private fun setModeUnchecked(mode: CaptureMode) {
        val before = _uiState.value
        if (before.recording || before.sweeping || mode == before.mode) return
        val rawBefore = before.rawStream
        _uiState.update { it.copy(mode = mode, portraitFocus = null) }
        if (mode == CaptureMode.SKY || before.mode == CaptureMode.SKY || mode == CaptureMode.GEOTAG || before.mode == CaptureMode.GEOTAG) {
            syncLocation()
            syncSky()
            syncGeoPlace()
        }
        if (mode == CaptureMode.DUAL) prepareDual()
        if (before.mode == CaptureMode.DUAL) {
            _uiState.update { it.copy(dualInsetSize = null, dualOpen = false, dualFailed = false) }
            syncCompanion()
            viewModelScope.launch { camera.closeCompanion() }
        }
        if (mode == CaptureMode.HIGHRES || before.mode == CaptureMode.HIGHRES) {
            // High-Res has its own photo size and shape, at 1x on this side's main camera.
            val selected = before.selectedCamera ?: return
            val target = if (mode == CaptureMode.HIGHRES) profile.bestCamera(selected.lensFacing) ?: selected else selected
            viewModelScope.launch { select(target) }
            applySettings(_uiState.value.modeSettings)
            return
        }
        if (_uiState.value.videoSpec != before.videoSpec) {
            // Photo and video sessions are set up differently (and each video kind has its own frame rate).
            before.selectedCamera?.let { selected -> viewModelScope.launch { select(selected, zoom = before.zoomRatio) } }
            return
        }
        if (syncExtensionSession()) return
        if (_uiState.value.rawStream != rawBefore) {
            // Leaving or entering Pro with RAW on, or Detail, changes the session's streams.
            openIfReady()
            return
        }
        // Pro mode restores whatever the user dialled in, Portrait its exposure; the other modes are fully automatic.
        applySettings(_uiState.value.modeSettings)
        if (mode == CaptureMode.PORTRAIT) portraitZoom()
    }

    /** Portrait opens on one of its own zoom buttons: back to 1x from the ultra-wide, a long zoom or macro. */
    private fun portraitZoom() {
        val state = _uiState.value
        if (state.macro) {
            toggleMacro()
            return
        }
        val shown = state.shownZoomPresets
        if (shown.isEmpty() || state.activePreset in shown) return
        shown.firstOrNull { it.label == 1f }?.let(::selectZoomPreset)
    }

    /** In video the flash is a light that is on or off. */
    fun cycleFlash() {
        if (_uiState.value.mode.isVideo) {
            updateCameraSettings { it.copy(flash = if (it.flash == FlashMode.ON) FlashMode.OFF else FlashMode.ON) }
            return
        }
        updateCameraSettings { it.copy(flash = FlashMode.entries[(it.flash.ordinal + 1) % FlashMode.entries.size]) }
    }

    fun toggleVideoResolution() {
        val state = _uiState.value
        if (state.cameraSettings.videoResolution != VideoResolution.UHD && state.isLocked(Feature.VIDEO_4K)) {
            showPlusPrompt()
            return
        }
        updateCameraSettings {
            it.copy(videoResolution = if (it.videoResolution == VideoResolution.UHD) VideoResolution.FHD else VideoResolution.UHD)
        }
    }

    fun cycleTimelapseSpeed() = updateCameraSettings {
        it.copy(timelapseSpeed = TimelapseSpeed.entries[(it.timelapseSpeed.ordinal + 1) % TimelapseSpeed.entries.size])
    }

    fun cycleSkyObjectSize() = updateCameraSettings {
        it.copy(skyObjectSize = SkyObjectSize.entries[(it.skyObjectSize.ordinal + 1) % SkyObjectSize.entries.size])
    }

    fun toggleSkyMusic() = updateCameraSettings { it.copy(skyMusic = !it.skyMusic) }

    fun cycleTimer() = updateCameraSettings {
        it.copy(timer = TimerSetting.entries[(it.timer.ordinal + 1) % TimerSetting.entries.size])
    }

    fun cycleNight() = updateCameraSettings {
        it.copy(night = NightSetting.entries[(it.night.ordinal + 1) % NightSetting.entries.size])
    }

    fun setLook(look: ShotLook) {
        if (_uiState.value.isLocked(look.feature)) {
            showPlusPrompt()
            return
        }
        updateCameraSettings { it.copy(look = look) }
    }

    fun toggleEnhance() {
        val state = _uiState.value
        if (!state.cameraSettings.enhance && state.isLocked(Feature.AUTO_ENHANCE)) {
            showPlusPrompt()
            return
        }
        updateCameraSettings { it.copy(enhance = !it.enhance) }
    }

    fun dismissPlusPrompt() = _uiState.update { it.copy(plusPrompt = false) }

    private fun showPlusPrompt() = _uiState.update { it.copy(plusPrompt = true) }

    /**
     * After the trial, moves off a Plus mode or setting still in use: back to Photo, the Normal
     * look, 1080p and Enhance off. Buying Plus later lets the user pick them again.
     */
    private fun enforceEntitlement() {
        val state = _uiState.value
        if (state.entitlement == Entitlement.Plus) return
        if (state.isLocked(state.mode.feature)) setModeUnchecked(CaptureMode.PHOTO)
        val settings = state.cameraSettings
        val lockLook = state.isLocked(settings.look.feature)
        val lock4k = settings.videoResolution == VideoResolution.UHD && state.isLocked(Feature.VIDEO_4K)
        val lockEnhance = settings.enhance && state.isLocked(Feature.AUTO_ENHANCE)
        if (lockLook || lock4k || lockEnhance) {
            updateCameraSettings {
                it.copy(
                    look = if (lockLook) ShotLook.NORMAL else it.look,
                    videoResolution = if (lock4k) VideoResolution.FHD else it.videoResolution,
                    enhance = if (lockEnhance) false else it.enhance,
                )
            }
        }
    }

    /** Save location, from the camera screen as well as Settings; the screen asks for the permission first. */
    fun setGeotag(on: Boolean) = updateCameraSettings { it.copy(geotag = on) }

    fun cycleAspectRatio() = updateCameraSettings {
        it.copy(aspectRatio = AspectRatioSetting.entries[(it.aspectRatio.ordinal + 1) % AspectRatioSetting.entries.size])
    }

    fun updateSettings(transform: (ManualSettings) -> ManualSettings) {
        val next = transform(_uiState.value.settings)
        _uiState.update { it.copy(settings = next) }
        if (_uiState.value.mode == CaptureMode.PRO) applySettings(next)
    }

    /** Pro mode: sets the dials from a ready-made preset, matched to the scene in view now. */
    fun selectProPreset(preset: ProPreset) {
        val previewing = _uiState.value.cameraState as? CameraState.Previewing ?: return
        _uiState.update { it.copy(proPreset = preset) }
        updateSettings { preset.settings(previewing.capabilities, previewing.liveExposure, it) }
    }

    fun setIso(iso: Int?) = updateSettings { it.copy(iso = iso) }
    fun setShutter(exposureNs: Long?) = updateSettings { it.copy(exposureTimeNs = exposureNs) }
    fun setExposureCompensation(steps: Int) = updateSettings { it.copy(exposureCompensation = steps) }
    fun setWhiteBalance(wb: WhiteBalance) = updateSettings { it.copy(whiteBalance = wb) }

    /** Portrait's background blur, picked from how much of the frame the subject fills. */
    private val portraitBlur = PortraitAutoBlur()

    private val portraitCounters = PortraitCounters()

    /** The last subject the models found for the live blur, and where its middle was. */
    @Volatile
    private var portraitMask: FloatArray? = null

    @Volatile
    private var portraitCentre: Pair<Float, Float>? = null

    /** Whether the subject moved between the last two looks; the models then look again sooner. */
    @Volatile
    private var portraitMoving = false

    /**
     * Portrait's live viewfinder, driven by the GPU's preview: [LivePortrait.findSubject] runs the
     * models on a small frame every so often ([LivePortrait.findGapMs]), and the GPU blurs every
     * frame around that subject as softly as [PortraitAutoBlur] picks ([LivePortrait.blurShare]).
     */
    val livePortrait: LivePortrait = object : LivePortrait {
        override suspend fun findSubject(pixels: IntArray, width: Int, height: Int): FloatArray? {
            // The preview frame is the same upright picture the user tapped, so the tap applies as is.
            val focus = _uiState.value.portraitFocus
            val started = System.nanoTime()
            val mask = runCatching { captureAndSave.portraitSubject(pixels, width, height, focus) }.getOrNull()
            // Portrait closed while the models worked: leave it forgotten.
            currentCoroutineContext().ensureActive()
            portraitCounters.found(System.nanoTime() - started, mask != null)
            portraitFoundFocus = focus
            // A tap on another subject while the models worked: this mask is for the old one.
            if (focus != _uiState.value.portraitFocus) return portraitMask
            if (mask == null) {
                // One miss (a blink, a turn of the head) keeps the last subject; only when the
                // models keep finding nobody does the blur go.
                if (++portraitMisses >= PORTRAIT_MISSES_TO_CLEAR) {
                    portraitMask = null
                    portraitCentre = null
                }
                return portraitMask
            }
            portraitMisses = 0
            portraitBlur.onSubject(mask, width * height)
            val centre = PortraitMatte.centre(mask, width, height)
            val before = portraitCentre
            portraitMoving = centre != null && before != null &&
                kotlin.math.hypot(centre.first - before.first, centre.second - before.second) >= PORTRAIT_MOVING_SHARE
            portraitCentre = centre
            portraitMask = mask
            return mask
        }

        override fun blurShare(nowNs: Long): Float =
            PreviewRenderer.BLUR_SHARE * PhotoAdjustments.DEFAULT_APERTURE / portraitBlur.step(nowNs)

        override fun findGapMs(): Long = when {
            _uiState.value.isCapturing -> PORTRAIT_FIND_GAP_CAPTURING_MS
            // A tap on another subject: look for it straight away.
            _uiState.value.portraitFocus != portraitFoundFocus -> 0L
            portraitMoving -> PORTRAIT_FIND_GAP_MOVING_MS
            else -> PORTRAIT_FIND_GAP_STILL_MS
        }

        override fun frameDrawn(nanos: Long, blurred: Boolean) = portraitCounters.rendered(nanos, blurred)

        override fun stop() {
            portraitMisses = 0
            portraitMask = null
            portraitCentre = null
            portraitMoving = false
            portraitBlur.reset()
        }
    }

    /** Looks in a row in which the models found nobody; see [livePortrait]. */
    @Volatile
    private var portraitMisses = 0

    /** The tap the latest look for the live subject was made for. */
    @Volatile
    private var portraitFoundFocus: ImagePoint? = null

    /** How the live Portrait blur has been doing since Portrait was opened; for the tester's report. */
    fun portraitStats(): PortraitLiveStats = portraitCounters.snapshot()

    /** Starts [portraitStats] afresh. */
    fun resetPortraitStats() = portraitCounters.reset()

    fun setPortraitExposure(steps: Int) {
        _uiState.update { it.copy(portraitExposure = steps) }
        if (_uiState.value.mode == CaptureMode.PORTRAIT) applySettings(_uiState.value.modeSettings)
    }

    fun setRawEnabled(enabled: Boolean) {
        val rawBefore = _uiState.value.rawStream
        _uiState.update { it.copy(rawEnabled = enabled) }
        if (_uiState.value.rawStream != rawBefore) openIfReady()
    }

    fun focusAt(x: Float, y: Float) {
        // In Portrait a tap also chooses what stays sharp.
        if (_uiState.value.mode == CaptureMode.PORTRAIT) {
            _uiState.update { it.copy(portraitFocus = ImagePoint(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))) }
        }
        val track = _uiState.value.cameraSettings.autoFocusTracking
        viewModelScope.launch { camera.focusAt(x, y, track) }
    }

    /** Shutter button: takes the photo, starts the self-timer, or cancels a running countdown. In video, starts or stops recording. */
    fun onShutter() {
        if (_uiState.value.mode.isVideo) {
            toggleRecording()
            return
        }
        if (_uiState.value.mode == CaptureMode.PANORAMA) {
            togglePanorama()
            return
        }
        if (_uiState.value.mode == CaptureMode.OBJECT) {
            toggleObjectCapture()
            return
        }
        if (cancelTimer()) return
        val state = _uiState.value
        if (state.isCapturing || state.cameraState !is CameraState.Previewing) return
        val seconds = state.cameraSettings.timer.seconds
        if (seconds == 0) {
            viewModelScope.launch { takePhoto() }
            return
        }
        timerJob = viewModelScope.launch {
            for (remaining in seconds downTo 1) {
                _uiState.update { it.copy(countdown = remaining) }
                if (_uiState.value.shutterSoundOn) _effects.tryEmit(CameraEffect.TIMER_TICK)
                delay(1_000)
            }
            _uiState.update { it.copy(countdown = null) }
            timerJob = null
            takePhoto()
        }
    }

    fun eventConsumed() = _uiState.update { it.copy(event = null) }

    /** Panorama: sideways or up-and-down; not while a sweep is running. */
    fun togglePanoramaDirection() {
        if (_uiState.value.panoramaSweeping) return
        _uiState.update { it.copy(panoramaVertical = !it.panoramaVertical) }
    }

    /** Panorama: the first tap starts the sweep, the next one (or the last frame) finishes it. */
    private fun togglePanorama() {
        val state = _uiState.value
        if (state.panoramaSweeping) {
            panoramaStop = true
            return
        }
        if (state.isCapturing || state.cameraState !is CameraState.Previewing) return
        val selected = state.selectedCamera ?: return
        if (!rotation.start()) {
            DiagnosticLog.info(TAG, "No rotation sensor for a panorama")
            _uiState.update { it.copy(event = CameraEvent.CaptureFailed) }
            return
        }
        panoramaStop = false
        _uiState.update { it.copy(panoramaFrames = 0, panoramaGuide = PanoramaGuide(vertical = state.panoramaVertical)) }
        viewModelScope.launch { sweepPanorama(state, selected) }
    }

    /**
     * Takes a frame at the start and another each time the phone has turned on by [PanoramaPlan.step],
     * in whichever direction the user turns first, with exposure held so the frames match; then
     * stitches and saves them.
     */
    private suspend fun sweepPanorama(state: CameraUiState, selected: CameraCapabilities) {
        val front = selected.lensFacing == LensFacing.FRONT
        val vertical = state.panoramaVertical
        val frames = mutableListOf<CapturedImage>()
        val yaws = mutableListOf<Float>()
        // Sideways, the frames follow the turn (yaw); vertically, the tilt (pitch).
        fun heading(): Float? = if (vertical) rotation.cameraPitch(front) else rotation.cameraYaw(front)
        val upright = deviceRotation % 180 == 0
        val step = PanoramaPlan.step(
            selected.equivalentFocalLengthMm,
            state.zoomRatio,
            // A vertical sweep steps across the frame's height, so the frame counts the other way round.
            portrait = if (vertical) !upright else upright,
            longOverShort = state.cameraSettings.aspectRatio.stillAspect.ratio.toFloat(),
        )
        val started = SystemClock.elapsedRealtime()
        try {
            camera.lockExposure(true)
            var last = awaitHeading(::heading) ?: run {
                DiagnosticLog.info(TAG, "The rotation sensor didn't report")
                return
            }
            var turned = 0f
            var shotAt = 0f
            var direction = 0f
            while (!panoramaStop && frames.size < PanoramaPlan.MAX_FRAMES) {
                val due = frames.isEmpty() || (direction != 0f && (turned - shotAt) * direction >= step)
                if (due) {
                    if (state.shutterSoundOn) _effects.tryEmit(CameraEffect.SHUTTER)
                    frames += captureAndSave.captureFrame(deviceRotation)
                    yaws += turned
                    shotAt = turned
                    _uiState.update { it.copy(panoramaFrames = frames.size) }
                    addPanoramaThumbnail(frames.last(), state.cameraSettings.selfieMirror && front)
                }
                delay(PANORAMA_POLL_MS)
                val now = heading() ?: continue
                turned += PanoramaPlan.wrap(now - last)
                last = now
                if (direction == 0f && abs(turned - shotAt) >= step) direction = sign(turned - shotAt)
                // Before the user has picked a way, show how far they've turned either way.
                val progress = if (direction == 0f) abs(turned - shotAt) / step else (turned - shotAt) * direction / step
                val leaning = if (direction != 0f) direction else sign(turned - shotAt)
                _uiState.update { s ->
                    val guide = s.panoramaGuide ?: PanoramaGuide(vertical = vertical)
                    s.copy(panoramaGuide = guide.copy(direction = direction, leaning = leaning, progress = progress.coerceIn(0f, 1f)))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Keep the frames taken so far: the camera may have gone mid-sweep.
            DiagnosticLog.record(TAG, "Panorama frame failed", e)
        } finally {
            rotation.stop()
            runCatching { camera.lockExposure(false) }
            _uiState.update { it.copy(panoramaFrames = null, panoramaGuide = null) }
        }
        DiagnosticLog.info(TAG, "Panorama: ${frames.size} frames over %.0f° in ${SystemClock.elapsedRealtime() - started} ms".format(Math.toDegrees(abs(yaws.lastOrNull() ?: 0f).toDouble())))
        if (frames.size < 2) {
            _uiState.update { it.copy(event = CameraEvent.PanoramaTooShort) }
            return
        }
        _uiState.update { it.copy(photosSaving = it.photosSaving + 1) }
        val adjustments = PhotoAdjustments(
            look = state.cameraSettings.look,
            enhance = state.cameraSettings.enhance,
            zoom = state.zoomRatio,
            location = if (state.cameraSettings.geotag) location.current() else null,
        )
        val focal = selected.equivalentFocalLengthMm?.let { it * state.zoomRatio }
        val uri = runCatching { captureAndSave.savePanorama(frames, yaws, focal, adjustments, vertical) }
            .onFailure { DiagnosticLog.record(TAG, "Couldn't stitch the panorama", it) }
            .getOrNull()
        if (uri != null) DiagnosticLog.info(TAG, "Panorama saved ${SystemClock.elapsedRealtime() - started} ms after the first tap")
        _uiState.update {
            it.copy(
                photosSaving = (it.photosSaving - 1).coerceAtLeast(0),
                lastCaptureUri = uri ?: it.lastCaptureUri,
                instantThumbnail = if (uri != null) null else it.instantThumbnail,
                event = if (uri != null) CameraEvent.Saved(uri) else CameraEvent.CaptureFailed,
            )
        }
    }

    /** Object capture: the first tap starts walking round the object, the next one (or the last angle) finishes it. */
    private fun toggleObjectCapture() {
        val state = _uiState.value
        if (state.objectCapturing) {
            objectStop = true
            return
        }
        if (state.isCapturing || state.cameraState !is CameraState.Previewing) return
        if (!rotation.start()) {
            DiagnosticLog.info(TAG, "No rotation sensor for an object capture")
            _uiState.update { it.copy(event = CameraEvent.CaptureFailed) }
            return
        }
        objectStop = false
        _uiState.update { it.copy(objectGuide = ObjectCaptureGuide()) }
        viewModelScope.launch { captureObject(state) }
    }

    /**
     * Takes a photo at once and then one at each further 15° the phone's heading turns as the user
     * walks round the object, either way round, waiting while the phone turns too fast for a sharp
     * photo. Exposure is held so the set matches. Each photo is saved as soon as it is taken, named
     * and tagged (EXIF UserComment) with its angle, so a set survives the camera going mid-way.
     */
    private suspend fun captureObject(state: CameraUiState) {
        val front = state.selectedCamera?.lensFacing == LensFacing.FRONT
        val setId = OBJECT_SET_PREFIX + SimpleDateFormat(OBJECT_SET_TIME, Locale.US).format(Date())
        val taken = mutableSetOf<Int>()
        val started = SystemClock.elapsedRealtime()
        // Photos are written one at a time behind the capture, so walking on isn't held up by saving.
        val queue = Channel<ObjectShot>(Channel.UNLIMITED)
        var saved = 0
        var lastUri: String? = null
        val saver = viewModelScope.launch {
            for ((frame, slot, comment) in queue) {
                val name = "%s_%02d_%03d".format(Locale.US, setId, slot, ObjectCapturePlan.degrees(slot))
                runCatching { media.saveToAlbum(frame, setId, name, comment) }
                    .onSuccess { uri ->
                        saved++
                        lastUri = uri
                        _uiState.update { it.copy(lastCaptureUri = uri) }
                    }
                    .onFailure { DiagnosticLog.record(TAG, "Couldn't save object photo $name", it) }
            }
        }
        _uiState.update { it.copy(photosSaving = it.photosSaving + 1) }
        try {
            camera.lockExposure(true)
            var last = awaitHeading { rotation.cameraYaw(front) }
            if (last == null) {
                DiagnosticLog.info(TAG, "The rotation sensor didn't report")
                objectStop = true
            }
            var around = 0f
            var rate = 0f
            var lastTime = SystemClock.elapsedRealtime()
            while (!objectStop && !ObjectCapturePlan.complete(taken)) {
                val slot = ObjectCapturePlan.due(around, taken)
                if (slot != null && rate <= ObjectCapturePlan.MAX_TURN_RATE) {
                    if (state.shutterSoundOn) _effects.tryEmit(CameraEffect.SHUTTER)
                    val frame = captureAndSave.captureFrame(deviceRotation)
                    taken += slot
                    val pitch = rotation.cameraPitch(front)?.let { Math.toDegrees(it.toDouble()).roundToInt() } ?: 0
                    queue.trySend(
                        ObjectShot(
                            frame,
                            slot,
                            "camoron-object set=$setId yaw=${ObjectCapturePlan.degrees(slot)} pitch=$pitch " +
                                "slot=%02d of=${ObjectCapturePlan.SHOTS}".format(Locale.US, slot),
                        ),
                    )
                    _uiState.update { s -> s.copy(objectGuide = s.objectGuide?.copy(taken = taken.toSet())) }
                }
                delay(OBJECT_POLL_MS)
                val now = rotation.cameraYaw(front) ?: continue
                val time = SystemClock.elapsedRealtime()
                val turn = PanoramaPlan.wrap(now - (last ?: now))
                // Eased, so one jittery reading doesn't hold a photo back.
                val seconds = ((time - lastTime).takeIf { it > 0 } ?: OBJECT_POLL_MS) / 1000f
                rate = rate * (1 - RATE_EASING) + abs(turn) / seconds * RATE_EASING
                around += turn
                last = now
                lastTime = time
                val tooFast = rate > ObjectCapturePlan.MAX_TURN_RATE
                _uiState.update { s -> s.copy(objectGuide = s.objectGuide?.copy(around = around, tooFast = tooFast)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Keep the photos taken so far: the camera may have gone mid-way round.
            DiagnosticLog.record(TAG, "Object capture photo failed", e)
        } finally {
            rotation.stop()
            runCatching { camera.lockExposure(false) }
            queue.close()
            _uiState.update { it.copy(objectGuide = null) }
        }
        saver.join()
        DiagnosticLog.info(TAG, "Object capture $setId: $saved of ${taken.size} photos saved in ${SystemClock.elapsedRealtime() - started} ms")
        val uri = lastUri
        _uiState.update {
            it.copy(
                photosSaving = (it.photosSaving - 1).coerceAtLeast(0),
                instantThumbnail = if (uri != null) null else it.instantThumbnail,
                event = if (uri != null) CameraEvent.ObjectCaptured(setId, saved, uri) else CameraEvent.CaptureFailed,
            )
        }
    }

    /** The first heading the sensor reports, or null if it says nothing for a while. */
    private suspend fun awaitHeading(read: () -> Float?): Float? = withTimeoutOrNull(SENSOR_WAIT_MS) {
        var heading = read()
        while (heading == null) {
            delay(PANORAMA_POLL_MS)
            heading = read()
        }
        heading
    }

    private fun toggleRecording() {
        val state = _uiState.value
        if (state.recording) {
            viewModelScope.launch { finishRecording() }
            return
        }
        if (state.isCapturing || state.cameraState !is CameraState.Previewing) return
        viewModelScope.launch { startRecording() }
    }

    private suspend fun startRecording() {
        _uiState.update { it.copy(isCapturing = true) }
        var video: PendingVideo? = null
        try {
            video = media.createVideo(System.currentTimeMillis())
            camera.startRecording(video.fileDescriptor, deviceRotation)
            pendingVideo = video
            if (_uiState.value.shutterSoundOn) _effects.tryEmit(CameraEffect.RECORDING_STARTED)
            _uiState.update { it.copy(isCapturing = false, recordingStartedNanos = System.nanoTime()) }
        } catch (e: CancellationException) {
            video?.finish(keep = false)
            throw e
        } catch (e: Exception) {
            DiagnosticLog.record(TAG, "Couldn't start recording", e)
            runCatching { video?.finish(keep = false) }
            _uiState.update { it.copy(isCapturing = false, event = CameraEvent.RecordingFailed) }
        }
    }

    /** Stops the recording in progress, if any, and saves it to the gallery. */
    private suspend fun finishRecording() {
        val video = pendingVideo ?: return
        pendingVideo = null
        _uiState.update { it.copy(recordingStartedNanos = null, isCapturing = true) }
        val recorded = runCatching { camera.stopRecording() }
            .onFailure { DiagnosticLog.record(TAG, "Couldn't stop recording", it) }
            .getOrDefault(false)
        val uri = runCatching { video.finish(keep = recorded) }
            .onFailure { DiagnosticLog.record(TAG, "Couldn't save the video", it) }
            .getOrNull()
        if (_uiState.value.shutterSoundOn) _effects.tryEmit(CameraEffect.RECORDING_STOPPED)
        _uiState.update {
            it.copy(
                isCapturing = false,
                lastCaptureUri = uri ?: it.lastCaptureUri,
                event = if (uri != null) CameraEvent.Saved(uri) else CameraEvent.RecordingFailed,
            )
        }
    }

    /** Returns true if a countdown was running. */
    private fun cancelTimer(): Boolean {
        val job = timerJob ?: return false
        job.cancel()
        timerJob = null
        _uiState.update { it.copy(countdown = null) }
        return true
    }

    private suspend fun takePhoto() {
        if (_uiState.value.isCapturing || _uiState.value.cameraState !is CameraState.Previewing) return
        _uiState.update { it.copy(isCapturing = true) }
        val state = _uiState.value
        val night = state.nightActive
        val frames = state.burstFrames
        val detailFrames = state.detailFrames
        if (night || detailFrames > 0) _uiState.update { it.copy(nightCapturing = true) }
        if (!night && detailFrames == 0 && needsScreenFlash(state)) {
            // Light the screen first so auto exposure has time to adapt to it.
            _uiState.update { it.copy(screenFlash = true) }
            delay(SCREEN_FLASH_LEAD_MS)
        }
        if (state.shutterSoundOn) _effects.tryEmit(CameraEffect.SHUTTER)
        // The shutter is free again as soon as the frames are in; processing and saving carry on.
        val started = SystemClock.elapsedRealtime()
        var captured = false
        val adjustments = adjustmentsFor(state)
        val ready = { photo: CapturedImage ->
            captured = true
            DiagnosticLog.info(TAG, "Photo in after ${SystemClock.elapsedRealtime() - started} ms")
            _uiState.update {
                it.copy(isCapturing = false, screenFlash = false, nightCapturing = false, photosSaving = it.photosSaving + 1)
            }
            showInstantThumbnail(photo, adjustments.mirror)
        }
        val uri = runCatching {
            val inset: (suspend () -> CapturedImage?)? = if (state.mode == CaptureMode.DUAL && state.dualOpen) {
                { camera.captureCompanion(deviceRotation) }
            } else {
                null
            }
            captureAndSave(deviceRotation, state.rawActive, adjustments, frames, detailFrames, onCaptured = ready, inset = inset)
        }.onFailure { DiagnosticLog.record(TAG, "Couldn't take the photo", it) }.getOrNull()
        if (uri != null) {
            DiagnosticLog.info(
                TAG,
                "Photo saved ${SystemClock.elapsedRealtime() - started} ms after the shutter " +
                    "(${state.cameraSettings.aspectRatio}, preview ${state.previewSize}, screen %.3f, crop ${adjustments.cropAspect}, ".format(displayAspect) +
                    "enhance ${adjustments.enhance}, zoom ${adjustments.zoom}, frames $frames, RAW frames $detailFrames, maker mode ${state.activeExtension ?: "none"})",
            )
        }
        _uiState.update {
            it.copy(
                isCapturing = false,
                screenFlash = false,
                nightCapturing = false,
                photosSaving = if (captured) (it.photosSaving - 1).coerceAtLeast(0) else it.photosSaving,
                lastCaptureUri = uri ?: it.lastCaptureUri,
                instantThumbnailUri = if (uri != null && it.instantThumbnail != null) uri else it.instantThumbnailUri,
                event = if (uri != null) CameraEvent.Saved(uri) else CameraEvent.CaptureFailed,
            )
        }
    }

    /** Saves pages from the document scanner to the gallery, the newest shown in the thumbnail. */
    fun saveScannedPages(pages: List<ScannedPage>) {
        viewModelScope.launch {
            var last: String? = null
            for (page in pages) {
                val image = CapturedImage(page.jpeg, com.camoron.domain.model.ImageFormat.JPEG, PixelSize(page.width, page.height), System.currentTimeMillis())
                runCatching { media.save(image) }
                    .onSuccess { last = it }
                    .onFailure { DiagnosticLog.record(TAG, "Couldn't save a scanned page", it) }
            }
            last?.let { uri -> _uiState.update { it.copy(lastCaptureUri = uri, event = CameraEvent.Saved(uri)) } }
        }
    }

    /** Adds a small copy of a panorama frame to the guide's strip. */
    private fun addPanoramaThumbnail(frame: CapturedImage, mirror: Boolean) {
        viewModelScope.launch(Dispatchers.Default) {
            val image = runCatching { InstantThumbnail.from(frame, mirror) }.getOrNull() ?: return@launch
            _uiState.update { s ->
                if (s.panoramaFrames == null) return@update s
                val guide = s.panoramaGuide ?: PanoramaGuide()
                s.copy(panoramaGuide = guide.copy(thumbnails = guide.thumbnails + image))
            }
        }
    }

    /** Shows the shot in the thumbnail straight away, upright, while it is being optimised. */
    private fun showInstantThumbnail(photo: CapturedImage, mirror: Boolean) {
        viewModelScope.launch(Dispatchers.Default) {
            val image = runCatching { InstantThumbnail.from(photo, mirror) }
                .onFailure { DiagnosticLog.record(TAG, "Couldn't show the instant thumbnail", it) }
                .getOrNull() ?: return@launch
            _uiState.update { it.copy(instantThumbnail = image, instantThumbnailUri = null) }
        }
    }

    /** Front cameras without a flash unit use the screen instead. Auto fires it in low light. */
    private fun needsScreenFlash(state: CameraUiState): Boolean {
        val selected = state.selectedCamera ?: return false
        if (selected.lensFacing != LensFacing.FRONT || selected.hasFlash) return false
        return when (state.cameraSettings.flash) {
            FlashMode.OFF -> false
            FlashMode.ON -> true
            FlashMode.AUTO -> {
                val iso = (state.cameraState as? CameraState.Previewing)?.liveExposure?.iso ?: return false
                iso >= LOW_LIGHT_ISO
            }
        }
    }

    /** Makes the saved photo match the preview's shape, and mirror it for selfies when asked. */
    private fun adjustmentsFor(state: CameraUiState): PhotoAdjustments {
        if (state.highResActive) {
            // Saved as the camera took it: decoding a 50 MP picture to touch it up doesn't fit in memory.
            return PhotoAdjustments(
                cropAspect = null,
                location = if (state.cameraSettings.geotag) geoFix(state) else null,
            )
        }
        return normalAdjustments(state)
    }

    private fun normalAdjustments(state: CameraUiState) = PhotoAdjustments(
        cropAspect = when (state.cameraSettings.aspectRatio) {
            AspectRatioSetting.RATIO_3_4 -> 3f / 4
            AspectRatioSetting.RATIO_9_16 -> 9f / 16
            AspectRatioSetting.FULL_SCREEN -> displayAspect
        },
        mirror = state.selectedCamera?.lensFacing == LensFacing.FRONT && state.cameraSettings.selfieMirror,
        look = state.cameraSettings.look,
        enhance = state.cameraSettings.enhance,
        zoom = digitalZoom(state),
        portrait = state.mode == CaptureMode.PORTRAIT,
        portraitAperture = portraitBlur.aperture,
        // The front camera's preview is a mirror image of the photo it takes.
        portraitFocus = state.portraitFocus?.takeIf { state.mode == CaptureMode.PORTRAIT }?.let { tap ->
            if (state.selectedCamera?.lensFacing == LensFacing.FRONT) ImagePoint(1f - tap.x, tap.y) else tap
        },
        location = if (state.cameraSettings.geotag || state.mode == CaptureMode.GEOTAG) geoFix(state) else null,
        stamp = if (state.mode == CaptureMode.GEOTAG) geoStamp(state) else null,
        insetMirror = state.mode == CaptureMode.DUAL && companionFor(state)?.lensFacing == LensFacing.FRONT &&
            state.cameraSettings.selfieMirror,
    )

    /**
     * How far the photo is enlarged digitally: the zoom beyond the longest lens it is taken
     * through. At 3× on a phone with a 3× lens nothing is enlarged, so no zoom sharpening applies.
     */
    private fun digitalZoom(state: CameraUiState): Float {
        val zoom = state.zoomRatio
        if (zoom <= 1f) return zoom
        val lens = state.selectedCamera?.opticalZoomRatios.orEmpty().filter { it <= zoom * 1.01f }.maxOrNull() ?: 1f
        return (zoom / lens).coerceAtLeast(1f)
    }

    /** Save location wants a recent fix; Geo Tag settles for the last known one rather than none. */
    private fun geoFix(state: CameraUiState): GeoPoint? =
        location.current() ?: if (state.mode == CaptureMode.GEOTAG) location.approximate() ?: state.geoPoint else null

    /** The card Geo Tag prints: the fix, the place's name if it was looked up nearby, and now. */
    private fun geoStamp(state: CameraUiState): GeoStamp? {
        val point = geoFix(state) ?: return null
        val place = state.geoPlace?.takeIf { state.geoPlacePoint?.let { distanceMetres(it, point) <= PLACE_REFRESH_METRES * 2 } == true }
        return GeoStamp(point, place, System.currentTimeMillis())
    }

    /**
     * Top-bar taps take effect at once: the screen and camera follow the new setting straight away,
     * and it is saved behind them, instead of every icon waiting for the save to finish.
     */
    private fun updateCameraSettings(transform: (CameraSettings) -> CameraSettings) {
        pendingSettingsWrites++
        viewModelScope.launch {
            try {
                onSettingsChanged(transform(_uiState.value.cameraSettings))
                settingsRepository.update(transform)
            } finally {
                pendingSettingsWrites--
            }
        }
    }

    /** Settings changes made here that are still being saved. Touched only on the main thread. */
    private var pendingSettingsWrites = 0

    private suspend fun onSettingsChanged(next: CameraSettings, initial: Boolean = false) {
        val previous = _uiState.value.cameraSettings
        if (!initial && next == previous) return
        _uiState.update { it.copy(cameraSettings = next) }
        if (initial || next.geotag != previous.geotag) syncLocation()
        if (initial || next.flash != previous.flash) camera.setFlashMode(next.flash)
        val videoChanged = next.videoResolution != previous.videoResolution || next.timelapseSpeed != previous.timelapseSpeed
        if (!initial && _uiState.value.mode.isVideo && videoChanged) {
            _uiState.value.selectedCamera?.let { select(it, zoom = _uiState.value.zoomRatio) }
        } else if (!initial && !_uiState.value.mode.isVideo && next.aspectRatio.stillAspect != previous.aspectRatio.stillAspect) {
            // A different sensor output shape needs a new preview size and session.
            _uiState.value.selectedCamera?.let { select(it) }
        } else if (!initial) {
            syncExtensionSession()
        }
    }

    private fun setZoom(ratio: Float) {
        // High-Res photos are the whole sensor, so the preview stays at 1x to match.
        if (_uiState.value.highResActive) return
        _uiState.update { it.copy(zoomRatio = ratio) }
        viewModelScope.launch { camera.setZoom(ratio) }
    }

    /**
     * The camera on [current]'s side that focuses closest, preferring the open one when it
     * qualifies, then one with a hidden macro lens.
     */
    private fun macroCamera(current: CameraCapabilities): CameraCapabilities? {
        if (current.supportsMacro) return current
        val sameSide = profile.cameras.filter { it.lensFacing == current.lensFacing }
        return sameSide.filter { it.supportsMacro }.maxByOrNull { it.minFocusDistanceDiopters }
            ?: current.takeIf { it.macroLensZoom != null }
            ?: sameSide.firstOrNull { it.macroLensZoom != null }
    }

    private suspend fun select(capabilities: CameraCapabilities, zoom: Float = 1f) {
        cancelTimer()
        // A tap on the other camera's picture says nothing about this one.
        if (capabilities.cameraId != _uiState.value.selectedCamera?.cameraId) _uiState.update { it.copy(portraitFocus = null) }
        val aspect = _uiState.value.copy(selectedCamera = capabilities).photoAspect.stillAspect
        val extension = _uiState.value.copy(selectedCamera = capabilities).wantedExtension
        val video = _uiState.value.videoSpec
        val size = runCatching {
            if (video != null) {
                camera.videoPreviewSize(capabilities.cameraId, video)
            } else {
                camera.previewSize(capabilities.cameraId, aspect, extension)
            }
        }.getOrNull()
        val main = profile.bestCamera(capabilities.lensFacing) ?: capabilities
        val sameSide = profile.cameras.filter { it.lensFacing == capabilities.lensFacing }
        val presets = planZoomPresets(main, sameSide)
        // A separate lens's 1x is its button's label, e.g. 0.5 for an ultra-wide.
        val base = if (capabilities.cameraId == main.cameraId) {
            1f
        } else {
            presets.firstOrNull { it.cameraId == capabilities.cameraId }?.label ?: 1f
        }
        _uiState.update {
            // Manual values are per-sensor, so start each camera from automatic.
            it.copy(
                selectedCamera = capabilities,
                previewSize = size,
                settings = ManualSettings.AUTO,
                zoomPresets = presets,
                zoomRatio = zoom,
                lensBase = base,
                macroAvailable = capabilities.lensFacing == LensFacing.BACK && sameSide.any { camera -> camera.offersMacro },
                availableModes = modesFor(capabilities),
                activeExtension = extension,
            )
        }
        // If the surface is already the right size the UI will not resize it, so open directly.
        openIfReady()
    }

    private fun motionSensors() = MotionSensors(rotation = rotation.hasRotation, compass = rotation.hasCompass)

    /** The modes [camera]'s side offers, less Slow motion where the phone turned high speed down. */
    private fun modesFor(camera: CameraCapabilities): Set<CaptureMode> {
        val modes = availableModes(profile, camera, motionSensors())
        val main = profile.bestCamera(camera.lensFacing) ?: camera
        return if (main.cameraId in highSpeedRefused) modes - CaptureMode.SLOW_MOTION else modes
    }

    /**
     * Some phones list high-speed video but keep it for their own camera app. The camera then
     * reports it as unsupported once the session opens, and Slow motion is hidden from then on.
     */
    private fun onPreviewCapabilities(shown: CameraCapabilities) {
        if (shown.supportsHighSpeedVideo) return
        val main = profile.bestCamera(shown.lensFacing) ?: return
        if (main.cameraId != shown.cameraId || !main.supportsHighSpeedVideo || !highSpeedRefused.add(main.cameraId)) return
        val modes = modesFor(main)
        _uiState.update { it.copy(availableModes = modes) }
        if (_uiState.value.mode == CaptureMode.SLOW_MOTION) setModeUnchecked(CaptureMode.VIDEO)
    }

    private fun openIfReady() {
        val state = _uiState.value
        if (!foreground) return
        val target = surface ?: return
        val selected = state.selectedCamera ?: return
        val size = state.previewSize ?: return
        if (target.width != size.width || target.height != size.height) return
        val key = OpenKey(
            selected.cameraId,
            target,
            raw = state.rawStream,
            aspect = state.photoAspect.stillAspect,
            extension = state.activeExtension,
            video = state.videoSpec,
            highRes = state.mode == CaptureMode.HIGHRES && selected.highResJpegSize != null,
        )
        // Several events (surface sized, camera selected, app resumed) can ask for the same session.
        if (key == openKey) return
        openKey = key
        viewModelScope.launch {
            val video = key.video
            if (video != null) {
                camera.openVideo(key.cameraId, target, video)
            } else {
                camera.open(
                    key.cameraId,
                    target,
                    rawEnabled = key.raw,
                    aspect = key.aspect,
                    extension = key.extension,
                    highRes = key.highRes,
                )
            }
            val settings = _uiState.value.modeSettings
            if (state.mode == CaptureMode.PRO || settings != ManualSettings.AUTO) camera.applySettings(settings)
            val zoom = _uiState.value.zoomRatio
            if (zoom != 1f) camera.setZoom(zoom)
            // Reopening the main camera closes Dual capture's second one; bring it back.
            if (_uiState.value.mode == CaptureMode.DUAL) {
                _uiState.update { it.copy(dualOpen = false) }
                syncCompanion()
            }
        }
    }

    /**
     * Reopens the camera when the maker's mode it should run changed (its Night or HDR mode turned
     * on or off). Returns true if it did.
     */
    private fun syncExtensionSession(): Boolean {
        val state = _uiState.value
        val selected = state.selectedCamera ?: return false
        val wanted = state.wantedExtension
        if (wanted == state.activeExtension) return false
        viewModelScope.launch {
            val aspect = state.photoAspect.stillAspect
            val size = runCatching { camera.previewSize(selected.cameraId, aspect, wanted) }.getOrNull()
            _uiState.update { it.copy(previewSize = size, activeExtension = wanted) }
            openIfReady()
        }
        return true
    }

    private fun applySettings(settings: ManualSettings) {
        viewModelScope.launch { camera.applySettings(settings) }
    }

    private companion object {
        const val DEFAULT_DISPLAY_ASPECT = 9f / 20
        const val SCREEN_FLASH_LEAD_MS = 600L
        const val LOW_LIGHT_ISO = 800
        const val ENHANCE_EASING = 0.35f
        const val MAX_RETRIES = 3
        const val RETRY_DELAY_MS = 800L
        const val TAG = "Camera"
        const val PANORAMA_POLL_MS = 40L
        const val OBJECT_POLL_MS = 40L
        /** How much each new reading moves the eased turning speed. */
        const val RATE_EASING = 0.4f
        const val OBJECT_SET_PREFIX = "OBJ_"
        const val OBJECT_SET_TIME = "yyyyMMdd_HHmmss"
        const val SENSOR_WAIT_MS = 1_000L
        /** Geo Tag looks the place's name up again once the phone is this far from the last lookup. */
        const val PLACE_REFRESH_METRES = 50.0
        const val GEO_REFRESH_MS = 5_000L
        const val GEO_RETRY_MS = 1_000L
        /**
         * Pauses between the models' looks for Portrait's live subject, so they don't keep every
         * core busy, slow the shot or warm the phone. In between, the GPU snaps the last mask to
         * the edges of each new frame, which keeps up with small moves.
         */
        const val PORTRAIT_FIND_GAP_MOVING_MS = 60L
        const val PORTRAIT_FIND_GAP_STILL_MS = 300L
        const val PORTRAIT_FIND_GAP_CAPTURING_MS = 250L
        /** How far the subject's middle moves between two looks (share of the frame) to count as moving. */
        const val PORTRAIT_MOVING_SHARE = 0.012f
        const val PORTRAIT_MISSES_TO_CLEAR = 2
    }
}

/** Distance between two nearby points, close enough for deciding when to look a place up again. */
internal fun distanceMetres(a: GeoPoint, b: GeoPoint): Double {
    val metresPerDegree = 111_320.0
    val dy = (a.latitude - b.latitude) * metresPerDegree
    val dx = (a.longitude - b.longitude) * metresPerDegree * cos(Math.toRadians((a.latitude + b.latitude) / 2))
    return sqrt(dx * dx + dy * dy)
}

private const val ZOOM_EPSILON = 0.01f

/** A page from the document scanner: its JPEG and size. */
class ScannedPage(val jpeg: ByteArray, val width: Int, val height: Int)

/** One object capture photo waiting to be saved, with its slot and the EXIF comment naming its angle. */
private data class ObjectShot(val frame: CapturedImage, val slot: Int, val comment: String)

/**
 * The AR object capture ring: the angles (slots of [ObjectCapturePlan]) photographed so far, how far
 * (radians) the phone has gone round since the first photo, and whether it is turning too fast.
 */
data class ObjectCaptureGuide(
    val taken: Set<Int> = emptySet(),
    val around: Float = 0f,
    val tooFast: Boolean = false,
)

/**
 * The panorama guide: which way the sweep goes (+1 or −1, 0 until the user has turned far enough to
 * choose), the way the phone is leaning before then, how far it has turned towards the next frame
 * (0 to 1), and small copies of the frames taken so far.
 */
data class PanoramaGuide(
    /** The sweep goes up (+1) or down (−1) rather than right or left. */
    val vertical: Boolean = false,
    val direction: Float = 0f,
    val leaning: Float = 0f,
    val progress: Float = 0f,
    val thumbnails: List<ImageBitmap> = emptyList(),
)

/**
 * ISO times shutter seconds at which Night on Auto kicks in, e.g. ISO 400 at 1/33 s or ISO 800 at
 * 1/66 s: ordinary indoor light, where a single frame is already visibly grainy.
 */
private const val LOW_LIGHT_EXPOSURE = 12.0

/** ISO times seconds from which a photo counts as indoors, e.g. ISO 100 at 1/60 s; daylight is far below. */
private const val INDOOR_EXPOSURE = 1.5

internal const val NIGHT_FRAMES = 8
internal const val INDOOR_FRAMES = 4
internal const val DETAIL_FRAMES = 4
internal const val DETAIL_LOW_LIGHT_FRAMES = 6
