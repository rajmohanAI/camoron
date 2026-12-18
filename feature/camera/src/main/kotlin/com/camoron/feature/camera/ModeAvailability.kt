package com.camoron.feature.camera

import com.camoron.domain.model.CameraCapabilities
import com.camoron.domain.model.DeviceProfile
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.ManualControl

/** The phone's motion sensors, as far as the camera modes care. */
internal data class MotionSensors(
    /** Something that follows the phone turning (gyroscope or rotation vector), for panoramas. */
    val rotation: Boolean,
    /** A rotation reading tied to north, for Sky view. */
    val compass: Boolean,
)

/**
 * The capture modes this phone can really do with [camera]'s side (front or back) open. A mode
 * the hardware can't support is left out, so the mode row and More wheel never offer something
 * that would only say "unavailable". Slow motion needs the camera's own high-speed recording
 * (120 fps or more), so it is only offered where that side's main camera has it. Modes Camoron
 * does in software (Portrait, Night, Timelapse, Geo Tag) work on every camera.
 *
 * Before the cameras have been scanned ([camera] null) every mode is listed, so the row doesn't
 * jump at startup.
 */
internal fun availableModes(profile: DeviceProfile, camera: CameraCapabilities?, sensors: MotionSensors): Set<CaptureMode> {
    if (camera == null) return CaptureMode.entries.toSet()
    // Lenses on one side share a mode list, judged by that side's main camera, so the list
    // doesn't change while zooming from the ultra-wide to the telephoto.
    val main = profile.bestCamera(camera.lensFacing) ?: camera
    val bothSides = profile.bestCamera(LensFacing.FRONT) != null && profile.bestCamera(LensFacing.BACK) != null
    return CaptureMode.entries.filterTo(mutableSetOf()) { mode ->
        when (mode) {
            CaptureMode.PRO -> main.hasProControls
            CaptureMode.DETAIL -> main.supportsRaw
            CaptureMode.HIGHRES -> main.highResJpegSize != null
            CaptureMode.DUAL -> profile.supportsConcurrentFrontBack && bothSides
            CaptureMode.PANORAMA -> sensors.rotation
            // Walking round an object is tracked by the phone turning, and is done with the back camera.
            CaptureMode.OBJECT -> sensors.rotation && main.lensFacing == LensFacing.BACK
            CaptureMode.SKY -> sensors.compass
            // Made-up in-between frames from a 30 fps camera aren't real slow motion, so it needs high-speed video.
            CaptureMode.SLOW_MOTION -> main.supportsHighSpeedVideo
            else -> true
        }
    }
}

/** Pro mode has at least one dial (or RAW) this camera lets the user set. */
internal val CameraCapabilities.hasProControls: Boolean
    get() = supportsRaw || ManualControl.entries.any { supports(it) }
