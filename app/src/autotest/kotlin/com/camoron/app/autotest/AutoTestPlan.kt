package com.camoron.app.autotest

import com.camoron.domain.model.AspectRatioSetting
import com.camoron.domain.model.CameraCapabilities
import com.camoron.domain.model.FlashMode
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.ManualControl
import com.camoron.domain.model.NightSetting
import com.camoron.domain.model.ProPreset
import com.camoron.domain.model.ShotLook
import com.camoron.domain.model.TimelapseSpeed
import com.camoron.domain.model.VideoResolution
import com.camoron.domain.model.ZoomPreset
import com.camoron.feature.camera.CaptureMode
import com.camoron.feature.camera.DialScales
import com.camoron.feature.camera.MoreWheel
import kotlin.math.roundToInt

/**
 * What a test step does once its mode and settings are in place. MODE_WHEEL turns the More wheel
 * to each of its modes and opens it, as a finger on the wheel would.
 */
enum class TestAction {
    PHOTO,
    VIDEO,
    PANORAMA,
    OBJECT,
    MODE_WHEEL,
    /** Watches Portrait's live blur for a few seconds and reports its speed and whether it found a subject. */
    PORTRAIT_LIVE,
    /** Runs Portrait's moving-subject check (a simulated subject crossing the frame) on this phone. */
    PORTRAIT_MOTION,

    /** 3D Scanner: takes [AutoTestPlan.MODEL_SHOTS] photos and builds a 3D model from them. */
    MODEL_3D,
}

/** One thing set up before a step's capture, and undone after it. */
sealed interface StepSetup {
    data class Flash(val mode: FlashMode) : StepSetup
    data class Night(val setting: NightSetting) : StepSetup
    data class Aspect(val ratio: AspectRatioSetting) : StepSetup
    data class Look(val look: ShotLook) : StepSetup
    data object EnhanceOff : StepSetup
    data object Timer3s : StepSetup
    data class Zoom(val preset: ZoomPreset) : StepSetup
    data object Macro : StepSetup
    data class Pro(val preset: ProPreset) : StepSetup
    data object Raw : StepSetup

    /** Pro dials set by hand to these clicks (null leaves a dial on Auto), as a user turning them would. */
    data class Dials(
        val iso: Int? = null,
        val shutterNs: Long? = null,
        val evSteps: Int = 0,
        val kelvin: Int? = null,
    ) : StepSetup

    /** Turns the ISO and shutter dials end to end at finger speed, then settles; checks the camera keeps up. */
    data class DialSweep(val isoStops: List<Int>, val shutterStops: List<Long>, val settleIso: Int, val settleShutterNs: Long) : StepSetup
    data class Aperture(val fNumber: Float) : StepSetup
    data object Uhd : StepSetup
    data class Timelapse(val speed: TimelapseSpeed) : StepSetup
}

data class TestStep(
    /** Short and file-name safe, e.g. "back-photo-flash-on"; names the step's photo in the report. */
    val id: String,
    val title: String,
    val facing: LensFacing,
    val mode: CaptureMode,
    val action: TestAction,
    val setup: StepSetup? = null,
    /** How long a video step records. */
    val recordSeconds: Int = 0,
)

/**
 * Builds the steps for one side (back or front) of the phone: every mode Camoron offers there
 * ([available], which already leaves out what this phone can't do), each with the settings worth
 * checking on this camera. Modes not in [available] get no step; the report lists them as hidden.
 */
object AutoTestPlan {

    /** Order the modes are tested in: quick photos first, slow multi-frame and video last. */
    val ORDER = listOf(
        CaptureMode.PHOTO,
        CaptureMode.PORTRAIT,
        CaptureMode.GEOTAG,
        CaptureMode.PRO,
        CaptureMode.HIGHRES,
        CaptureMode.DETAIL,
        CaptureMode.DUAL,
        CaptureMode.SKY,
        CaptureMode.PANORAMA,
        CaptureMode.OBJECT,
        CaptureMode.VIDEO,
        CaptureMode.CINEMATIC,
        CaptureMode.SLOW_MOTION,
        CaptureMode.TIMELAPSE,
    )

    const val VIDEO_SECONDS = 5

    /** Photos the 3D Scanner step builds its model from. */
    const val MODEL_SHOTS = 6
    const val TIMELAPSE_SECONDS = 10

    fun stepsFor(
        facing: LensFacing,
        available: Set<CaptureMode>,
        camera: CameraCapabilities?,
        zoomPresets: List<ZoomPreset>,
        /** The 3D Scanner is offered on this phone (it is hidden where it isn't). */
        scan3d: Boolean = false,
    ): List<TestStep> {
        val side = facing.name.lowercase()
        val back = facing == LensFacing.BACK
        val steps = mutableListOf<TestStep>()
        fun add(mode: CaptureMode, suffix: String, title: String, action: TestAction = TestAction.PHOTO, setup: StepSetup? = null, seconds: Int = 0) {
            steps += TestStep("$side-${mode.name.lowercase().replace('_', '-')}$suffix", title, facing, mode, action, setup, seconds)
        }
        // First, More's wheel: every More mode on this side can be turned to and opens.
        if (MoreWheel.modes(available).isNotEmpty()) {
            steps += TestStep("$side-more-wheel", "More wheel: turn to each mode and open it", facing, CaptureMode.PHOTO, TestAction.MODE_WHEEL)
        }
        for (mode in ORDER) {
            if (mode !in available) continue
            val name = modeName(mode)
            when (mode) {
                CaptureMode.PHOTO -> {
                    add(mode, "", "$name (default settings)")
                    add(mode, "-night-off", "$name, Night off", setup = StepSetup.Night(NightSetting.OFF))
                    add(mode, "-night-on", "$name, Night on", setup = StepSetup.Night(NightSetting.ON))
                    add(mode, "-enhance-off", "$name, AI enhance off", setup = StepSetup.EnhanceOff)
                    if (camera?.supportsFlashControl == true) {
                        add(mode, "-flash-on", "$name, flash on" + if (back) "" else " (screen flash)", setup = StepSetup.Flash(FlashMode.ON))
                    }
                    if (back) {
                        add(mode, "-ratio-3x4", "$name, 3:4", setup = StepSetup.Aspect(AspectRatioSetting.RATIO_3_4))
                        add(mode, "-ratio-9x16", "$name, 9:16", setup = StepSetup.Aspect(AspectRatioSetting.RATIO_9_16))
                        add(mode, "-look-vivid", "$name, Vivid look", setup = StepSetup.Look(ShotLook.VIVID))
                        add(mode, "-look-bw", "$name, Black & white look", setup = StepSetup.Look(ShotLook.BLACK_AND_WHITE))
                        add(mode, "-timer", "$name, 3 s self-timer", setup = StepSetup.Timer3s)
                    }
                    // Every zoom button but the one the camera opens on.
                    zoomPresets.filter { it.label != 1f }.distinctBy { it.label }.forEach { preset ->
                        add(mode, "-zoom-${zoomLabel(preset.label).replace('.', '_')}", "$name at ${zoomLabel(preset.label)}", setup = StepSetup.Zoom(preset))
                    }
                    if (back && camera?.offersMacro == true) add(mode, "-macro", "$name, Macro", setup = StepSetup.Macro)
                }
                CaptureMode.PORTRAIT -> {
                    add(mode, "", "$name (f/1.8)")
                    add(mode, "-f1", "$name, strongest blur (f/1.0)", setup = StepSetup.Aperture(1.0f))
                    add(mode, "-live", "$name live blur speed", TestAction.PORTRAIT_LIVE)
                    // The same on either camera: once is enough.
                    if (back) add(mode, "-motion", "$name blur on a moving subject (simulated)", TestAction.PORTRAIT_MOTION)
                }
                CaptureMode.PRO -> {
                    add(mode, "", "$name, Auto")
                    if (back) {
                        add(mode, "-landscape", "$name, Landscape preset", setup = StepSetup.Pro(ProPreset.LANDSCAPE))
                        add(mode, "-sports", "$name, Sports preset", setup = StepSetup.Pro(ProPreset.SPORTS))
                        add(mode, "-night", "$name, Night preset", setup = StepSetup.Pro(ProPreset.NIGHT))
                    }
                    if (camera?.supportsRaw == true) add(mode, "-raw", "$name with RAW (DNG)", setup = StepSetup.Raw)
                    if (camera != null) proDialSteps(camera).forEach { (suffix, title, setup) -> add(mode, suffix, "$name, $title", setup = setup) }
                }
                CaptureMode.PANORAMA -> add(mode, "", "$name (start and stop; a tripod can't sweep)", TestAction.PANORAMA)
                CaptureMode.OBJECT -> add(mode, "", "$name (start, first angle saved, stop; a tripod can't walk round)", TestAction.OBJECT)
                CaptureMode.VIDEO -> {
                    add(mode, "", "$name, 1080p, ${VIDEO_SECONDS}s", TestAction.VIDEO, seconds = VIDEO_SECONDS)
                    if (camera?.videoResolutions?.contains(VideoResolution.UHD) == true) {
                        add(mode, "-4k", "$name, 4K, ${VIDEO_SECONDS}s", TestAction.VIDEO, StepSetup.Uhd, VIDEO_SECONDS)
                    }
                }
                CaptureMode.CINEMATIC -> add(mode, "", "$name, ${VIDEO_SECONDS}s", TestAction.VIDEO, seconds = VIDEO_SECONDS)
                // Only offered where the camera films at high speed itself, so this checks that session opens.
                CaptureMode.SLOW_MOTION -> add(mode, "", "$name (high-speed camera), ${VIDEO_SECONDS}s", TestAction.VIDEO, seconds = VIDEO_SECONDS)
                CaptureMode.TIMELAPSE ->
                    add(mode, "", "$name, 5x, ${TIMELAPSE_SECONDS}s", TestAction.VIDEO, StepSetup.Timelapse(TimelapseSpeed.X5), TIMELAPSE_SECONDS)
                else -> add(mode, "", name)
            }
            // The 3D Scanner builds from back-camera photos, so it is checked once, after Photo.
            if (mode == CaptureMode.PHOTO && back && scan3d) {
                steps += TestStep(
                    id = "$side-3d-scanner",
                    title = "3D Scanner, model from $MODEL_SHOTS photos (a tripod can't walk round, so this checks the build runs)",
                    facing = facing,
                    mode = CaptureMode.PHOTO,
                    action = TestAction.MODEL_3D,
                )
            }
        }
        return steps
    }

    /**
     * The Pro dials, each turned to a real click of its scale ([DialScales], the same clicks the
     * screen offers), only where this camera has that dial.
     */
    fun proDialSteps(camera: CameraCapabilities): List<Triple<String, String, StepSetup>> {
        val out = mutableListOf<Triple<String, String, StepSetup>>()
        val isoRange = camera.isoRange?.takeIf { camera.supports(ManualControl.ISO) }
        val shutterRange = camera.exposureTimeRangeNs?.takeIf { camera.supports(ManualControl.SHUTTER_SPEED) }
        val iso = isoRange?.let { DialScales.iso(it) }
        val shutter = shutterRange?.let { DialScales.shutter(it) }
        if (iso != null) {
            val click = iso[iso.indexOf(MANUAL_ISO)]
            out += Triple("-dial-iso", "ISO dial at ${click.label}", StepSetup.Dials(iso = click.value.toInt()))
        }
        if (shutter != null) {
            val click = shutter[shutter.indexOf(MANUAL_SHUTTER_NS)]
            out += Triple("-dial-shutter", "shutter dial at ${click.label}", StepSetup.Dials(shutterNs = click.value))
        }
        if (iso != null && shutter != null) {
            val isoClick = iso[iso.indexOf(MANUAL_ISO)]
            val shutterClick = shutter[shutter.indexOf(MANUAL_SHUTTER_NS)]
            out += Triple(
                "-dial-manual",
                "full manual, ISO ${isoClick.label} at ${shutterClick.label}",
                StepSetup.Dials(iso = isoClick.value.toInt(), shutterNs = shutterClick.value),
            )
            out += Triple(
                "-dial-sweep",
                "ISO and shutter dials turned end to end, then settled",
                StepSetup.DialSweep(
                    isoStops = iso.stops.map { it.value.toInt() },
                    // Long exposures would slow the preview to a crawl; a finger sweep stays in hand-held speeds.
                    shutterStops = shutter.stops.map { it.value }.filter { it <= SWEEP_SLOWEST_NS },
                    settleIso = isoClick.value.toInt(),
                    settleShutterNs = shutterClick.value,
                ),
            )
        }
        val evRange = camera.exposureCompensationRange?.takeIf { camera.supports(ManualControl.EXPOSURE_COMPENSATION) }
        if (evRange != null && camera.exposureCompensationStep > 0f) {
            val ev = DialScales.ev(evRange, camera.exposureCompensationStep)
            val oneStop = (1f / camera.exposureCompensationStep).roundToInt().coerceAtLeast(1)
            val plus = ev[ev.indexOf(oneStop.toLong().coerceAtMost(evRange.last.toLong()))]
            val minus = ev[ev.indexOf((-oneStop).toLong().coerceAtLeast(evRange.first.toLong()))]
            if (plus.value != 0L) out += Triple("-dial-ev-plus", "EV dial at ${plus.label}", StepSetup.Dials(evSteps = plus.value.toInt()))
            if (minus.value != 0L) out += Triple("-dial-ev-minus", "EV dial at ${minus.label}", StepSetup.Dials(evSteps = minus.value.toInt()))
        }
        if (camera.supports(ManualControl.WHITE_BALANCE) && camera.supportsManualWhiteBalance) {
            out += Triple("-dial-kelvin", "white balance dial at ${MANUAL_KELVIN} K", StepSetup.Dials(kelvin = MANUAL_KELVIN))
        }
        return out
    }

    private const val MANUAL_ISO = 400L
    private const val MANUAL_SHUTTER_NS = 8_000_000L // 1/125
    private const val SWEEP_SLOWEST_NS = 33_333_333L // 1/30
    private const val MANUAL_KELVIN = 3200

    fun modeName(mode: CaptureMode): String = when (mode) {
        CaptureMode.SLOW_MOTION -> "Slow motion"
        CaptureMode.TIMELAPSE -> "Timelapse"
        CaptureMode.CINEMATIC -> "Cinematic"
        CaptureMode.VIDEO -> "Video"
        CaptureMode.PHOTO -> "Photo"
        CaptureMode.PORTRAIT -> "Portrait"
        CaptureMode.DETAIL -> "Detail"
        CaptureMode.HIGHRES -> "High-Res"
        CaptureMode.DUAL -> "Dual"
        CaptureMode.GEOTAG -> "Geo Tag"
        CaptureMode.PRO -> "Pro"
        CaptureMode.PANORAMA -> "Panorama"
        CaptureMode.OBJECT -> "AR Object"
        CaptureMode.SKY -> "Sky view"
    }

    fun zoomLabel(label: Float): String =
        if (label == label.toInt().toFloat()) "${label.toInt()}x" else "${"%.1f".format(java.util.Locale.US, label)}x"
}
