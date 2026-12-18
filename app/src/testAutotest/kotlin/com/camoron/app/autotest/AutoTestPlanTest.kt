package com.camoron.app.autotest

import com.camoron.domain.model.CameraCapabilities
import com.camoron.domain.model.HardwareLevel
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.PixelSize
import com.camoron.domain.model.VideoResolution
import com.camoron.domain.model.ZoomPreset
import com.camoron.feature.camera.CaptureMode
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AutoTestPlanTest {

    private fun camera(facing: LensFacing, raw: Boolean = false, flash: Boolean = false, uhd: Boolean = false) = CameraCapabilities(
        cameraId = if (facing == LensFacing.BACK) "0" else "1",
        lensFacing = facing,
        hardwareLevel = HardwareLevel.FULL,
        sensorSize = PixelSize(4000, 3000),
        maxJpegSize = PixelSize(4000, 3000),
        isoRange = null,
        exposureTimeRangeNs = null,
        exposureCompensationRange = null,
        exposureCompensationStep = 0f,
        whiteBalancePresets = emptySet(),
        supportsManualWhiteBalance = false,
        supportsRaw = raw,
        supportsTapToFocus = true,
        hasLensDistortionCalibration = false,
        hasFlash = flash,
        videoResolutions = if (uhd) setOf(VideoResolution.FHD, VideoResolution.UHD) else setOf(VideoResolution.FHD),
    )

    @Test
    fun `hidden modes get no steps`() {
        val available = setOf(CaptureMode.PHOTO, CaptureMode.VIDEO)
        val steps = AutoTestPlan.stepsFor(LensFacing.BACK, available, camera(LensFacing.BACK), emptyList())
        assertThat(steps.map { it.mode }.toSet()).isEqualTo(available)
    }

    @Test
    fun `every offered mode is tested`() {
        val all = CaptureMode.entries.toSet()
        val steps = AutoTestPlan.stepsFor(LensFacing.BACK, all, camera(LensFacing.BACK, raw = true, flash = true, uhd = true), emptyList())
        assertThat(steps.map { it.mode }.toSet()).isEqualTo(all)
        assertThat(AutoTestPlan.ORDER.toSet()).isEqualTo(all)
    }

    @Test
    fun `step ids are unique and file-name safe`() {
        val presets = listOf(ZoomPreset(0.5f, "2", 1f), ZoomPreset(1f, "0", 1f), ZoomPreset(2f, "0", 2f))
        val steps = AutoTestPlan.stepsFor(LensFacing.BACK, CaptureMode.entries.toSet(), camera(LensFacing.BACK, raw = true, flash = true, uhd = true), presets)
        assertThat(steps.map { it.id }).containsNoDuplicates()
        steps.forEach { assertThat(it.id).matches("[a-z0-9_-]+") }
    }

    @Test
    fun `zoom buttons other than 1x each get a photo`() {
        val presets = listOf(ZoomPreset(0.5f, "2", 1f), ZoomPreset(1f, "0", 1f), ZoomPreset(2f, "0", 2f))
        val steps = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.PHOTO), camera(LensFacing.BACK), presets)
        val zooms = steps.mapNotNull { (it.setup as? StepSetup.Zoom)?.preset?.label }
        assertThat(zooms).containsExactly(0.5f, 2f)
    }

    @Test
    fun `4K and RAW only where the camera has them`() {
        val modes = setOf(CaptureMode.VIDEO, CaptureMode.PRO)
        val plain = AutoTestPlan.stepsFor(LensFacing.BACK, modes, camera(LensFacing.BACK), emptyList())
        assertThat(plain.map { it.setup }).containsNoneOf(StepSetup.Uhd, StepSetup.Raw)
        val rich = AutoTestPlan.stepsFor(LensFacing.BACK, modes, camera(LensFacing.BACK, raw = true, uhd = true), emptyList())
        assertThat(rich.map { it.setup }).containsAtLeast(StepSetup.Uhd, StepSetup.Raw)
    }

    @Test
    fun `front camera gets screen flash but no back-only extras`() {
        val steps = AutoTestPlan.stepsFor(LensFacing.FRONT, setOf(CaptureMode.PHOTO), camera(LensFacing.FRONT), emptyList())
        assertThat(steps.any { it.setup is StepSetup.Flash }).isTrue()
        assertThat(steps.none { it.setup is StepSetup.Aspect || it.setup == StepSetup.Timer3s || it.setup == StepSetup.Macro }).isTrue()
        assertThat(steps.all { it.id.startsWith("front-") }).isTrue()
    }

    @Test
    fun `video steps record for a set time`() {
        val steps = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.VIDEO, CaptureMode.TIMELAPSE), camera(LensFacing.BACK), emptyList())
        assertThat(steps.filter { it.action != TestAction.MODE_WHEEL }.all { it.action == TestAction.VIDEO && it.recordSeconds > 0 }).isTrue()
    }

    @Test
    fun `the More wheel is checked first on each side that has More modes`() {
        val withMore = AutoTestPlan.stepsFor(LensFacing.FRONT, setOf(CaptureMode.PHOTO, CaptureMode.TIMELAPSE), camera(LensFacing.FRONT), emptyList())
        assertThat(withMore.first().action).isEqualTo(TestAction.MODE_WHEEL)
        assertThat(withMore.first().id).isEqualTo("front-more-wheel")
        assertThat(withMore.count { it.action == TestAction.MODE_WHEEL }).isEqualTo(1)
        val noMore = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.PHOTO, CaptureMode.VIDEO), camera(LensFacing.BACK), emptyList())
        assertThat(noMore.none { it.action == TestAction.MODE_WHEEL }).isTrue()
    }

    @Test
    fun `3D Scanner is tested once, on the back, only where it is offered`() {
        val back = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.PHOTO), camera(LensFacing.BACK), emptyList(), scan3d = true)
        assertThat(back.count { it.action == TestAction.MODEL_3D }).isEqualTo(1)
        val hidden = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.PHOTO), camera(LensFacing.BACK), emptyList(), scan3d = false)
        assertThat(hidden.none { it.action == TestAction.MODEL_3D }).isTrue()
        val front = AutoTestPlan.stepsFor(LensFacing.FRONT, setOf(CaptureMode.PHOTO), camera(LensFacing.FRONT), emptyList(), scan3d = true)
        assertThat(front.none { it.action == TestAction.MODEL_3D }).isTrue()
    }

    @Test
    fun `portrait checks its live blur on both cameras and a moving subject once`() {
        val back = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.PORTRAIT), camera(LensFacing.BACK), emptyList())
        val front = AutoTestPlan.stepsFor(LensFacing.FRONT, setOf(CaptureMode.PORTRAIT), camera(LensFacing.FRONT), emptyList())
        assertThat(back.map { it.action }).containsAtLeast(TestAction.PORTRAIT_LIVE, TestAction.PORTRAIT_MOTION)
        assertThat(front.map { it.action }).contains(TestAction.PORTRAIT_LIVE)
        assertThat(front.map { it.action }).doesNotContain(TestAction.PORTRAIT_MOTION)
    }

    @Test
    fun `pro dials are each tested at a real click, only where the camera has them`() {
        val manual = camera(LensFacing.BACK).copy(
            isoRange = 50..3200,
            exposureTimeRangeNs = 100_000L..500_000_000L,
            exposureCompensationRange = -6..6,
            exposureCompensationStep = 1f / 3,
            supportsManualWhiteBalance = true,
        )
        val steps = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.PRO), manual, emptyList())
        val dials = steps.mapNotNull { it.setup as? StepSetup.Dials }
        assertThat(dials).contains(StepSetup.Dials(iso = 400))
        assertThat(dials).contains(StepSetup.Dials(shutterNs = 8_000_000L))
        assertThat(dials).contains(StepSetup.Dials(evSteps = 3))
        assertThat(dials).contains(StepSetup.Dials(evSteps = -3))
        assertThat(dials).contains(StepSetup.Dials(kelvin = 3200))
        val sweep = steps.mapNotNull { it.setup as? StepSetup.DialSweep }.single()
        assertThat(sweep.isoStops.first()).isEqualTo(50)
        assertThat(sweep.isoStops.last()).isEqualTo(3200)
        assertThat(sweep.shutterStops.max()).isAtMost(33_333_333L)

        val plain = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.PRO), camera(LensFacing.BACK), emptyList())
        assertThat(plain.none { it.setup is StepSetup.Dials || it.setup is StepSetup.DialSweep }).isTrue()
    }

    @Test
    fun `ar object capture gets its own start-and-stop step`() {
        val steps = AutoTestPlan.stepsFor(LensFacing.BACK, setOf(CaptureMode.OBJECT), camera(LensFacing.BACK), emptyList())
            .filter { it.action != TestAction.MODE_WHEEL }
        assertThat(steps.single().action).isEqualTo(TestAction.OBJECT)
        assertThat(steps.single().id).isEqualTo("back-object")
    }
}
