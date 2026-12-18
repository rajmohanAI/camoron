package com.camoron.feature.camera

import com.camoron.domain.model.CameraCapabilities
import com.camoron.domain.model.DeviceProfile
import com.camoron.domain.model.HardwareLevel
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.PixelSize
import com.camoron.domain.model.WhiteBalancePreset
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ModeAvailabilityTest {

    private val allSensors = MotionSensors(rotation = true, compass = true)

    private val back = camera("0", LensFacing.BACK).copy(highResJpegSize = PixelSize(8160, 6144), supportsHighSpeedVideo = true)

    /** A basic selfie camera: no manual controls, no RAW, nothing bigger than its usual photo. */
    private val front = camera("1", LensFacing.FRONT).copy(
        isoRange = null,
        exposureTimeRangeNs = null,
        exposureCompensationRange = 0..0,
        whiteBalancePresets = setOf(WhiteBalancePreset.AUTO),
        supportsManualWhiteBalance = false,
        supportsRaw = false,
    )

    @Test
    fun `a capable back camera offers every mode`() {
        val profile = DeviceProfile(listOf(back, front), supportsConcurrentFrontBack = true)
        assertThat(availableModes(profile, back, allSensors)).containsExactlyElementsIn(CaptureMode.entries)
    }

    @Test
    fun `a basic front camera hides pro, detail and high res`() {
        val profile = DeviceProfile(listOf(back, front), supportsConcurrentFrontBack = true)
        val modes = availableModes(profile, front, allSensors)
        assertThat(modes).containsNoneOf(CaptureMode.PRO, CaptureMode.DETAIL, CaptureMode.HIGHRES)
        assertThat(modes).containsAtLeast(CaptureMode.PHOTO, CaptureMode.PORTRAIT, CaptureMode.VIDEO, CaptureMode.DUAL)
    }

    @Test
    fun `dual needs both cameras running together`() {
        assertThat(availableModes(DeviceProfile(listOf(back, front)), back, allSensors)).doesNotContain(CaptureMode.DUAL)
        assertThat(availableModes(DeviceProfile(listOf(back), supportsConcurrentFrontBack = true), back, allSensors))
            .doesNotContain(CaptureMode.DUAL)
    }

    @Test
    fun `panorama needs a rotation sensor and sky a compass`() {
        val profile = DeviceProfile(listOf(back, front))
        val noCompass = availableModes(profile, back, MotionSensors(rotation = true, compass = false))
        assertThat(noCompass).contains(CaptureMode.PANORAMA)
        assertThat(noCompass).doesNotContain(CaptureMode.SKY)
        val none = availableModes(profile, back, MotionSensors(rotation = false, compass = false))
        assertThat(none).containsNoneOf(CaptureMode.PANORAMA, CaptureMode.SKY)
    }

    @Test
    fun `object capture needs a rotation sensor and the back camera`() {
        val profile = DeviceProfile(listOf(back, front), supportsConcurrentFrontBack = true)
        assertThat(availableModes(profile, back, allSensors)).contains(CaptureMode.OBJECT)
        assertThat(availableModes(profile, front, allSensors)).doesNotContain(CaptureMode.OBJECT)
        assertThat(availableModes(profile, back, MotionSensors(rotation = false, compass = false)))
            .doesNotContain(CaptureMode.OBJECT)
    }

    @Test
    fun `slow motion needs the camera's own high-speed video`() {
        val profile = DeviceProfile(listOf(back, front), supportsConcurrentFrontBack = true)
        assertThat(availableModes(profile, back, allSensors)).contains(CaptureMode.SLOW_MOTION)
        assertThat(availableModes(profile, front, allSensors)).doesNotContain(CaptureMode.SLOW_MOTION)
        val noHighSpeed = back.copy(supportsHighSpeedVideo = false)
        assertThat(availableModes(DeviceProfile(listOf(noHighSpeed, front)), noHighSpeed, allSensors))
            .doesNotContain(CaptureMode.SLOW_MOTION)
    }

    @Test
    fun `lenses on one side share the main camera's modes`() {
        val wide = camera("2", LensFacing.BACK).copy(sensorSize = PixelSize(2000, 1500), supportsRaw = false)
        val profile = DeviceProfile(listOf(back, wide, front))
        assertThat(availableModes(profile, wide, allSensors)).contains(CaptureMode.DETAIL)
    }

    @Test
    fun `hidden modes leave the row and the more sheet`() {
        val available = CaptureMode.entries.toSet() - CaptureMode.PRO - CaptureMode.HIGHRES
        assertThat(modeRowEntries(CaptureMode.PHOTO, available))
            .containsExactly(CaptureMode.VIDEO, CaptureMode.PHOTO, CaptureMode.PORTRAIT, null).inOrder()
        assertThat(moreModes(available)).doesNotContain(CaptureMode.HIGHRES)
    }

    @Test
    fun `swiping moves along the mode row and stops at its ends`() {
        val all = CaptureMode.entries.toSet()
        assertThat(swipedMode(CaptureMode.PHOTO, all, 1)).isEqualTo(CaptureMode.PORTRAIT)
        assertThat(swipedMode(CaptureMode.PHOTO, all, -1)).isEqualTo(CaptureMode.VIDEO)
        assertThat(swipedMode(CaptureMode.VIDEO, all, -1)).isNull()
        assertThat(swipedMode(CaptureMode.PRO, all, 1)).isNull()
        // A hidden mode is skipped.
        assertThat(swipedMode(CaptureMode.PORTRAIT, all - CaptureMode.PRO, 1)).isNull()
    }

    @Test
    fun `before the cameras are scanned nothing is hidden`() {
        assertThat(availableModes(DeviceProfile(emptyList()), null, allSensors)).containsExactlyElementsIn(CaptureMode.entries)
    }

    private fun camera(id: String, facing: LensFacing) = CameraCapabilities(
        cameraId = id,
        lensFacing = facing,
        hardwareLevel = HardwareLevel.FULL,
        sensorSize = PixelSize(4000, 3000),
        maxJpegSize = PixelSize(4000, 3000),
        isoRange = 100..3200,
        exposureTimeRangeNs = 100_000L..1_000_000_000L,
        exposureCompensationRange = -6..6,
        exposureCompensationStep = 1f / 3,
        whiteBalancePresets = WhiteBalancePreset.entries.toSet(),
        supportsManualWhiteBalance = true,
        supportsRaw = true,
        supportsTapToFocus = true,
        hasLensDistortionCalibration = false,
    )
}
