package com.camoron.domain.model

enum class FlashMode { OFF, AUTO, ON }

enum class TimerSetting(val seconds: Int) { OFF(0), THREE(3), FIVE(5) }

/** Shape of the photo as the user sees it in portrait. */
enum class AspectRatioSetting {
    RATIO_3_4,
    RATIO_9_16,
    FULL_SCREEN;

    /**
     * Sensor output to configure: always the full 4:3 frame. The taller shapes are centre crops of
     * it (a phone's native 16:9 output is the same crop), so switching shape never restarts the
     * camera.
     */
    val stillAspect: StillAspect
        get() = StillAspect.FOUR_THREE
}

/** User preferences for the camera screen, persisted on the device. */
data class CameraSettings(
    val flash: FlashMode = FlashMode.OFF,
    val timer: TimerSetting = TimerSetting.OFF,
    /** Full screen by default, as the phone's own camera opens: the picture fills the whole screen. */
    val aspectRatio: AspectRatioSetting = AspectRatioSetting.FULL_SCREEN,
    val selfieMirror: Boolean = true,
    val shutterSound: Boolean = true,
    val autoFocusTracking: Boolean = true,
    val grid: Boolean = false,
    val leveller: Boolean = false,
    /** Auto by default, so indoor and evening shots get a merged burst without anyone asking. */
    val night: NightSetting = NightSetting.AUTO,
    val look: ShotLook = ShotLook.NORMAL,
    /** Scene-adaptive tone, colour and detail, live on the preview and on the photo. */
    val enhance: Boolean = true,
    /**
     * Normal photos through the phone maker's own HDR mode, where the phone offers it to other
     * apps. Off by default while it is tried: that mode has no zoom, focus tap or Night Auto.
     */
    val phoneHdr: Boolean = false,
    /** Tag photos with where they were taken; off until the user turns it on and allows location. */
    val geotag: Boolean = false,
    /** Video and Cinematic recording size; 4K only where the camera and encoder support it. */
    val videoResolution: VideoResolution = VideoResolution.FHD,
    val timelapseSpeed: TimelapseSpeed = TimelapseSpeed.X15,
    /** How big Sky view draws the stars, sun, moon and planets. */
    val skyObjectSize: SkyObjectSize = SkyObjectSize.LARGE,
    /** The soft ambient music that plays while Sky view is open. */
    val skyMusic: Boolean = true,
)

/**
 * How big Sky view draws things. Planets and stars are points to the eye, so a true-to-size sky is
 * a scatter of dots; like planetarium apps, Sky view draws them larger than life so they can be
 * found and told apart. [scale] multiplies the normal size.
 */
enum class SkyObjectSize(val scale: Float) { NORMAL(1f), LARGE(1.6f), HUGE(2.3f) }

/** How a saved JPEG should be adjusted so it matches the preview. */
data class PhotoAdjustments(
    /** Portrait width/height to centre-crop to, or null to keep the sensor's shape. */
    val cropAspect: Float? = null,
    /** Mirror horizontally, as the front-camera preview appears. */
    val mirror: Boolean = false,
    /** Colour look, the same one the preview shows. */
    val look: ShotLook = ShotLook.NORMAL,
    /** Scene-adaptive tone, colour and detail ([EnhanceMath]), plus sharpening the preview can't show. */
    val enhance: Boolean = false,
    /** Digital zoom the photo was taken at; zoomed photos get gentler sharpening. */
    val zoom: Float = 1f,
    /** Portrait: keep the people sharp and blur the background behind them. */
    val portrait: Boolean = false,
    /** Portrait's chosen lens opening: smaller f-numbers blur the background more. */
    val portraitAperture: Float = DEFAULT_APERTURE,
    /**
     * Portrait: where the user tapped, across the camera's whole upright frame (before any crop to
     * the photo's shape), to keep the subject there sharp. Null picks the main subject.
     */
    val portraitFocus: ImagePoint? = null,
    /** Where the photo was taken, written into its EXIF; null to leave it out. */
    val location: GeoPoint? = null,
    /** Geo Tag: the place and time printed on the photo; null for none. */
    val stamp: GeoStamp? = null,
    /** Dual capture: the other camera's photo, drawn in a corner of this one. */
    val inset: CapturedImage? = null,
    /** Mirror [inset], as a front camera's preview appears. */
    val insetMirror: Boolean = false,
) {
    val isIdentity: Boolean
        get() = cropAspect == null && !mirror && look == ShotLook.NORMAL && !enhance && !portrait && location == null &&
            stamp == null && inset == null

    companion object {
        val NONE = PhotoAdjustments()

        /** The blur Portrait has always had, about an f/1.8 lens. */
        const val DEFAULT_APERTURE = 1.8f

        /** The f-numbers Portrait's slider offers, from the strongest blur to the lightest. */
        val APERTURES = listOf(1.0f, 1.4f, 1.8f, 2.8f, 4f, 5.6f, 8f)
    }
}
