package com.camoron.feature.camera

import com.camoron.domain.model.AspectRatioSetting
import com.camoron.domain.model.CameraCapabilities
import com.camoron.domain.model.CameraError
import com.camoron.domain.model.CameraExtension
import com.camoron.domain.model.CameraSettings
import com.camoron.domain.model.DeviceProfile
import com.camoron.domain.model.EnhanceParams
import com.camoron.domain.model.FlashMode
import com.camoron.domain.model.FocusTarget
import com.camoron.domain.model.ZoomPreset
import com.camoron.domain.model.GeoPoint
import com.camoron.domain.model.LiveExposure
import com.camoron.domain.model.PhotoAdjustments
import com.camoron.domain.model.StillAspect
import com.camoron.domain.model.TimerSetting
import com.camoron.domain.model.CameraState
import com.camoron.domain.model.CaptureBundle
import com.camoron.domain.model.Histogram
import com.camoron.domain.model.CapturedImage
import com.camoron.domain.model.HardwareLevel
import com.camoron.domain.model.ImageFormat
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.LookMatrix
import com.camoron.domain.model.ManualSettings
import com.camoron.domain.model.NightSetting
import com.camoron.domain.model.ShotLook
import com.camoron.domain.model.Entitlement
import com.camoron.domain.model.TrialStatus
import com.camoron.domain.repository.TrialRepository
import com.camoron.domain.usecase.ObserveTrial
import com.camoron.domain.model.PixelSize
import com.camoron.domain.model.RawBurst
import com.camoron.domain.model.RawColour
import com.camoron.domain.model.VideoKind
import com.camoron.domain.model.VideoResolution
import com.camoron.domain.model.VideoSpec
import com.camoron.domain.repository.CameraController
import com.camoron.domain.repository.LocationProvider
import com.camoron.domain.model.GeoPlace
import com.camoron.domain.repository.MediaRepository
import com.camoron.domain.repository.PendingVideo
import com.camoron.domain.repository.PhotoProcessor
import com.camoron.domain.repository.SettingsRepository
import com.camoron.domain.repository.PreviewTarget
import com.camoron.domain.repository.RotationSensor
import com.camoron.domain.repository.SkyCatalogueSource
import com.camoron.domain.model.SkyCatalogue
import com.camoron.domain.usecase.CaptureAndSavePhoto
import com.camoron.domain.usecase.PlanZoomPresets
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.FileDescriptor

@OptIn(ExperimentalCoroutinesApi::class)
class CameraViewModelTest {

    private val back = camera("0", LensFacing.BACK, PixelSize(4000, 3000))
    private val backWide = camera("2", LensFacing.BACK, PixelSize(2000, 1500))
    private val front = camera("1", LensFacing.FRONT, PixelSize(3264, 2448))
    private val controller = FakeCameraController(listOf(backWide, back, front))
    private val media = object : MediaRepository {
        var saved = 0
        val finishedVideos = mutableListOf<Boolean>()
        override suspend fun save(image: CapturedImage): String = "content://saved/${++saved}"
        val albumSaves = mutableListOf<Triple<String, String, String?>>()
        override suspend fun saveToAlbum(image: CapturedImage, album: String, name: String, comment: String?): String {
            albumSaves += Triple(album, name, comment)
            return "content://object/${albumSaves.size}"
        }
        override suspend fun createVideo(timestampMillis: Long) = object : PendingVideo {
            override val fileDescriptor = FileDescriptor()
            override suspend fun finish(keep: Boolean): String? {
                finishedVideos += keep
                return if (keep) "content://video/${finishedVideos.size}" else null
            }
        }
        override suspend fun latestCapture(): String? = "content://saved/earlier"
    }
    private val processor = object : PhotoProcessor {
        val applied = mutableListOf<PhotoAdjustments>()
        val merged = mutableListOf<Int>()
        override suspend fun apply(image: CapturedImage, adjustments: PhotoAdjustments): CapturedImage {
            applied += adjustments
            return image
        }
        override suspend fun mergeNight(frames: List<CapturedImage>, cropAspect: Float?): CapturedImage {
            merged += frames.size
            return frames.first()
        }
        val subjectFocus = mutableListOf<com.camoron.domain.model.ImagePoint?>()
        val previewStrengths = mutableListOf<Float>()
        var nobodyInView = false
        override suspend fun portraitFrame(pixels: IntArray, width: Int, height: Int, focus: com.camoron.domain.model.ImagePoint?, strength: Float): com.camoron.domain.portrait.PortraitFrame? {
            subjectFocus += focus
            previewStrengths += strength
            if (nobodyInView) return null
            // The left half of the frame is the subject; the "blurred" frame is the input inverted.
            return com.camoron.domain.portrait.PortraitFrame(IntArray(width * height) { pixels[it].inv() }, 0.5f)
        }
        val developed = mutableListOf<Int>()
        override suspend fun developRaw(burst: RawBurst): CapturedImage {
            developed += burst.frames.size
            return burst.preview
        }
        val stitched = mutableListOf<List<Float>>()
        override suspend fun stitchPanorama(frames: List<CapturedImage>, yaws: List<Float>, focalLength35mm: Float?, vertical: Boolean): CapturedImage {
            stitched += yaws
            return frames.first()
        }
    }
    private val settings = FakeSettingsRepository()
    private val location = object : LocationProvider {
        var following = false
        var fix: GeoPoint? = GeoPoint(51.5, -0.12, 20.0)
        override fun start() {
            following = true
        }
        override fun stop() {
            following = false
        }
        override fun current() = fix
        override fun approximate() = fix
        override suspend fun place(point: GeoPoint) = GeoPlace("Westminster, England, United Kingdom", "1 Example Street, London")
    }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() =
        CameraViewModel(controller, CaptureAndSavePhoto(controller, media, processor), settings, media, PlanZoomPresets(), location, rotation, skyCatalogues, trial)

    /** The free trial, driven by hand: in the trial unless a test ends it. */
    private val trialStatus = MutableStateFlow(TrialStatus.at(TRIAL_START, TRIAL_START))
    private val trial = object : ObserveTrial(
        object : TrialRepository {
            override val trialStartedAtMillis = flowOf(TRIAL_START)
        },
        now = { TRIAL_START },
    ) {
        override fun invoke() = trialStatus
    }

    private fun endTrial() {
        trialStatus.value = TrialStatus.at(TRIAL_START, TRIAL_START + TrialStatus.TRIAL_DAYS * TrialStatus.DAY_MILLIS)
    }

    @Test
    fun `during the trial every mode and look can be picked`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.PORTRAIT)
        vm.setLook(ShotLook.VIVID)
        assertThat(vm.uiState.value.mode).isEqualTo(CaptureMode.PORTRAIT)
        assertThat(vm.uiState.value.cameraSettings.look).isEqualTo(ShotLook.VIVID)
        assertThat(vm.uiState.value.plusPrompt).isFalse()
    }

    @Test
    fun `when the trial ends the camera steps back to free photo settings`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.PORTRAIT)
        vm.setLook(ShotLook.VIVID)

        endTrial()

        val state = vm.uiState.value
        assertThat(state.entitlement).isEqualTo(Entitlement.Free)
        assertThat(state.mode).isEqualTo(CaptureMode.PHOTO)
        assertThat(state.cameraSettings.look).isEqualTo(ShotLook.NORMAL)
        assertThat(state.cameraSettings.enhance).isFalse()
        assertThat(settings.state.value.look).isEqualTo(ShotLook.NORMAL)
    }

    @Test
    fun `after the trial a plus mode or look explains plus instead of opening`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        endTrial()

        vm.setMode(CaptureMode.PRO)
        assertThat(vm.uiState.value.mode).isEqualTo(CaptureMode.PHOTO)
        assertThat(vm.uiState.value.plusPrompt).isTrue()
        vm.dismissPlusPrompt()

        vm.setLook(ShotLook.STUDIO)
        assertThat(vm.uiState.value.cameraSettings.look).isEqualTo(ShotLook.NORMAL)
        assertThat(vm.uiState.value.plusPrompt).isTrue()
        vm.dismissPlusPrompt()

        // Free modes and looks still work.
        vm.setLook(ShotLook.BLACK_AND_WHITE)
        vm.setMode(CaptureMode.VIDEO)
        assertThat(vm.uiState.value.cameraSettings.look).isEqualTo(ShotLook.BLACK_AND_WHITE)
        assertThat(vm.uiState.value.mode).isEqualTo(CaptureMode.VIDEO)
        assertThat(vm.uiState.value.plusPrompt).isFalse()
    }

    private val rotation = object : RotationSensor {
        var yaw: Float? = 0f
        var listening = false
        var compass = false
        override fun start(compass: Boolean): Boolean {
            listening = true
            this.compass = compass
            return true
        }
        override fun orientation(): FloatArray? = null
        override fun compassUnreliable() = false
        override fun declinationDegrees(point: GeoPoint, epochMillis: Long) = 0f
        override fun stop() {
            listening = false
        }
        override fun cameraYaw(front: Boolean) = yaw
    }

    private val skyCatalogues = object : SkyCatalogueSource {
        var loads = 0
        override suspend fun load(): SkyCatalogue {
            loads++
            return SkyCatalogue(emptyList(), emptyList())
        }
    }

    @Test
    fun `sky view turns on the compass and the location, and off again when left`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(location.following).isFalse()

        vm.setMode(CaptureMode.SKY)
        assertThat(rotation.listening).isTrue()
        assertThat(rotation.compass).isTrue()
        assertThat(location.following).isTrue()
        assertThat(vm.uiState.value.skyCatalogue).isNotNull()
        assertThat(vm.skyLocation()).isEqualTo(GeoPoint(51.5, -0.12, 20.0))
        assertThat(vm.uiState.value.showFlashControl).isFalse()

        vm.onForegroundChanged(false)
        assertThat(rotation.listening).isFalse()
        vm.onForegroundChanged(true)
        assertThat(rotation.listening).isTrue()

        vm.setMode(CaptureMode.PHOTO)
        assertThat(rotation.listening).isFalse()
        assertThat(location.following).isFalse()
        vm.setMode(CaptureMode.SKY)
        assertThat(skyCatalogues.loads).isEqualTo(1)
    }

    @Test
    fun `a panorama takes a frame each time the phone has turned far enough, then stitches them`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.PANORAMA)
        assertThat(vm.uiState.value.showFlashControl).isFalse()

        vm.onShutter()
        assertThat(vm.uiState.value.panoramaFrames).isEqualTo(1)
        assertThat(controller.exposureLocks).containsExactly(true)
        rotation.yaw = 0.2f
        advanceTimeBy(200)
        assertThat(vm.uiState.value.panoramaFrames).isEqualTo(1)
        rotation.yaw = 0.5f
        advanceTimeBy(200)
        assertThat(vm.uiState.value.panoramaFrames).isEqualTo(2)

        vm.onShutter()
        advanceTimeBy(200)
        runCurrent()
        assertThat(processor.stitched.single()).containsExactly(0f, 0.5f).inOrder()
        assertThat(controller.exposureLocks).containsExactly(true, false).inOrder()
        assertThat(rotation.listening).isFalse()
        assertThat(vm.uiState.value.panoramaSweeping).isFalse()
        assertThat(vm.uiState.value.event).isInstanceOf(CameraEvent.Saved::class.java)
    }

    @Test
    fun `a panorama follows the turn across the wrap of the heading`() = runTest {
        rotation.yaw = 3.0f
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.PANORAMA)
        vm.onShutter()
        rotation.yaw = -2.8f
        advanceTimeBy(200)
        vm.onShutter()
        advanceTimeBy(200)
        runCurrent()
        val yaws = processor.stitched.single()
        assertThat(yaws[1]).isWithin(1e-3f).of((2 * Math.PI).toFloat() - 5.8f)
    }

    @Test
    fun `an object capture takes a photo every 15 degrees walked round and saves them as one set`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.OBJECT)
        assertThat(vm.uiState.value.showFlashControl).isFalse()
        vm.onShutter()
        runCurrent()
        assertThat(vm.uiState.value.objectCapturing).isTrue()
        assertThat(vm.uiState.value.objectGuide?.taken).containsExactly(0)
        assertThat(controller.exposureLocks).containsExactly(true)
        // Mode and camera stay put while walking round.
        vm.setMode(CaptureMode.PHOTO)
        assertThat(vm.uiState.value.mode).isEqualTo(CaptureMode.OBJECT)

        // Walk slowly round to 50°: photos at 15°, 30° and 45°.
        for (i in 1..50) {
            rotation.yaw = Math.toRadians(i.toDouble()).toFloat()
            advanceTimeBy(80)
        }
        assertThat(vm.uiState.value.objectGuide?.taken).containsExactly(0, 1, 2, 3)

        vm.onShutter()
        advanceTimeBy(200)
        runCurrent()
        assertThat(vm.uiState.value.objectCapturing).isFalse()
        assertThat(rotation.listening).isFalse()
        assertThat(controller.exposureLocks).containsExactly(true, false).inOrder()
        val saves = media.albumSaves
        assertThat(saves).hasSize(4)
        assertThat(saves.map { it.first }.toSet()).hasSize(1)
        val set = saves.first().first
        assertThat(saves[1].second).isEqualTo("${set}_01_015")
        assertThat(saves[3].third).isEqualTo("camoron-object set=$set yaw=45 pitch=0 slot=03 of=24")
        assertThat(vm.uiState.value.event).isEqualTo(CameraEvent.ObjectCaptured(set, 4, "content://object/4"))
        assertThat(vm.uiState.value.photosSaving).isEqualTo(0)
    }

    @Test
    fun `an object capture waits while the phone turns too fast`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.OBJECT)
        vm.onShutter()
        runCurrent()
        // A sudden swing straight to 15°: too fast for a sharp photo.
        rotation.yaw = Math.toRadians(15.0).toFloat()
        advanceTimeBy(50)
        assertThat(vm.uiState.value.objectGuide?.tooFast).isTrue()
        assertThat(vm.uiState.value.objectGuide?.taken).containsExactly(0)
        // Held there, it settles and the photo is taken.
        advanceTimeBy(1_000)
        assertThat(vm.uiState.value.objectGuide?.taken).containsExactly(0, 1)
        assertThat(vm.uiState.value.objectGuide?.tooFast).isFalse()
        vm.onShutter()
        advanceTimeBy(200)
    }

    @Test
    fun `a panorama without turning saves nothing and says why`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.PANORAMA)
        vm.onShutter()
        advanceTimeBy(200)
        vm.onShutter()
        advanceTimeBy(200)
        runCurrent()
        assertThat(processor.stitched).isEmpty()
        assertThat(vm.uiState.value.event).isEqualTo(CameraEvent.PanoramaTooShort)
        assertThat(controller.exposureLocks).containsExactly(true, false).inOrder()
    }

    @Test
    fun `photos carry the location only with save location on, followed only on screen`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(location.following).isFalse()
        vm.onShutter()
        assertThat(processor.applied.last().location).isNull()

        settings.state.update { it.copy(geotag = true) }
        assertThat(location.following).isTrue()
        vm.onShutter()
        assertThat(processor.applied.last().location).isEqualTo(GeoPoint(51.5, -0.12, 20.0))

        vm.onForegroundChanged(false)
        assertThat(location.following).isFalse()
        vm.onForegroundChanged(true)
        assertThat(location.following).isTrue()
    }

    @Test
    fun `portrait mode asks for the background blur and keeps the camera automatic`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.onShutter()
        assertThat(processor.applied.last().portrait).isFalse()

        vm.setMode(CaptureMode.PORTRAIT)
        assertThat(controller.applied.last()).isEqualTo(ManualSettings.AUTO)
        assertThat(vm.uiState.value.showNightControl).isFalse()
        vm.onShutter()
        assertThat(processor.applied.last().portrait).isTrue()
        assertThat(controller.bursts).isEmpty()
    }

    @Test
    fun `a tap in portrait chooses what stays sharp, in the preview and the photo`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.PORTRAIT)
        vm.onShutter()
        assertThat(processor.applied.last().portraitFocus).isNull()

        vm.focusAt(0.25f, 0.6f)
        vm.onShutter()
        assertThat(processor.applied.last().portraitFocus).isEqualTo(com.camoron.domain.model.ImagePoint(0.25f, 0.6f))

        // A new mode starts without a chosen subject.
        vm.setMode(CaptureMode.PHOTO)
        vm.setMode(CaptureMode.PORTRAIT)
        vm.onShutter()
        assertThat(processor.applied.last().portraitFocus).isNull()
    }

    @Test
    fun `each live portrait frame is worked out from its own pixels`() = runTest {
        val vm = viewModel()
        vm.setMode(CaptureMode.PORTRAIT)
        val frame = IntArray(8 * 8) { it }
        val shown = vm.livePortrait.process(frame, 8, 8)
        assertThat(shown).isEqualTo(IntArray(64) { it.inv() })
        val next = IntArray(8 * 8) { it * 3 }
        assertThat(vm.livePortrait.process(next, 8, 8)).isEqualTo(IntArray(64) { (it * 3).inv() })
        val stats = vm.portraitStats()
        assertThat(stats.frames).isEqualTo(2)
        assertThat(stats.blurred).isEqualTo(2)
    }

    @Test
    fun `the tester can see the newest live portrait frame next to its camera frame`() = runTest {
        val vm = viewModel()
        vm.setMode(CaptureMode.PORTRAIT)
        assertThat(vm.portraitSample()).isNull()
        val frame = IntArray(4 * 2) { it }
        vm.livePortrait.process(frame, 4, 2)
        val sample = vm.portraitSample()!!
        assertThat(sample.width).isEqualTo(4)
        assertThat(sample.height).isEqualTo(2)
        assertThat(sample.original).isEqualTo(frame)
        assertThat(sample.shown).isEqualTo(IntArray(8) { it.inv() })
        assertThat(sample.coverage).isWithin(1e-6f).of(0.5f)
        vm.livePortrait.stop()
        assertThat(vm.portraitSample()).isNull()
    }

    @Test
    fun `the portrait preview starts at the usual blur and eases from there`() = runTest {
        val vm = viewModel()
        vm.setMode(CaptureMode.PORTRAIT)
        val frame = IntArray(8 * 8)
        repeat(4) { vm.livePortrait.process(frame, 8, 8) }
        // From the usual f/1.8 (strength 1) towards f/1.4 (the subject fills half the frame),
        // never past it and never back.
        val strengths = processor.previewStrengths
        assertThat(strengths.first()).isWithin(1e-4f).of(1f)
        assertThat(strengths).isInOrder()
        strengths.forEach { assertThat(it).isIn(com.google.common.collect.Range.closed(1f - 1e-4f, 1.8f / 1.4f + 1e-4f)) }
    }

    @Test
    fun `a tap in portrait picks the live subject`() = runTest {
        val vm = viewModel()
        vm.setMode(CaptureMode.PORTRAIT)
        vm.focusAt(0.7f, 0.5f)
        vm.livePortrait.process(IntArray(64), 8, 8)
        assertThat(processor.subjectFocus.last()).isEqualTo(com.camoron.domain.model.ImagePoint(0.7f, 0.5f))
    }

    @Test
    fun `one frame that finds nobody shows the last finished frame once more`() = runTest {
        val vm = viewModel()
        vm.setMode(CaptureMode.PORTRAIT)
        val frame = IntArray(8 * 8) { it }
        val first = vm.livePortrait.process(frame, 8, 8)
        processor.nobodyInView = true
        assertThat(vm.livePortrait.process(frame, 8, 8)).isSameInstanceAs(first)
        assertThat(vm.livePortrait.process(frame, 8, 8)).isNull()
    }

    @Test
    fun `leaving portrait forgets the last frame`() = runTest {
        val vm = viewModel()
        vm.setMode(CaptureMode.PORTRAIT)
        vm.livePortrait.process(IntArray(64), 8, 8)
        vm.livePortrait.stop()
        processor.nobodyInView = true
        assertThat(vm.livePortrait.process(IntArray(64), 8, 8)).isNull()
    }

    @Test
    fun `portrait uses the phone's own bokeh mode where it has one`() = runTest {
        controller.all = listOf(back.copy(extensions = setOf(CameraExtension.BOKEH)), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(controller.openedWithExtension.last()).isNull()
        vm.setMode(CaptureMode.PORTRAIT)
        assertThat(controller.openedWithExtension.last()).isEqualTo(CameraExtension.BOKEH)
        assertThat(vm.uiState.value.softwarePortrait).isFalse()
        vm.setMode(CaptureMode.PHOTO)
        assertThat(controller.openedWithExtension.last()).isNull()
    }

    @Test
    fun `portrait works the blur out itself on a phone without a bokeh mode`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.PORTRAIT)
        assertThat(controller.openedWithExtension.last()).isNull()
        assertThat(vm.uiState.value.softwarePortrait).isTrue()
    }

    @Test
    fun `slo-mo opens a silent slow-motion video session without the 4k choice`() = runTest {
        controller.all = listOf(back.copy(videoResolutions = setOf(VideoResolution.FHD, VideoResolution.UHD), supportsHighSpeedVideo = true), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(vm.uiState.value.availableModes).contains(CaptureMode.SLOW_MOTION)
        vm.setMode(CaptureMode.SLOW_MOTION)
        vm.onSurfaceReady(Target(1080, 1920))
        assertThat(controller.videoOpened.last().kind).isEqualTo(VideoKind.SLOW_MOTION)
        assertThat(VideoKind.SLOW_MOTION.recordsSound).isFalse()
        assertThat(vm.uiState.value.showResolutionControl).isFalse()
        vm.setMode(CaptureMode.VIDEO)
        assertThat(vm.uiState.value.showResolutionControl).isTrue()
    }

    @Test
    fun `starts on the highest resolution back camera`() = runTest {
        val vm = viewModel()
        assertThat(vm.uiState.value.selectedCamera).isEqualTo(back)
        assertThat(vm.uiState.value.canSwitchCamera).isTrue()
    }

    @Test
    fun `opens only once the surface matches the preview size`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(640, 480))
        assertThat(controller.opened).isEmpty()

        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(controller.opened).containsExactly("0")
    }

    @Test
    fun `switching camera with an already sized surface reopens directly`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.switchCamera()
        assertThat(controller.opened).containsExactly("0", "1").inOrder()
    }

    @Test
    fun `manual values only reach the camera in pro mode`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setIso(800)
        assertThat(controller.applied).isEmpty()

        vm.setMode(CaptureMode.PRO)
        assertThat(controller.applied.last().iso).isEqualTo(800)

        vm.setMode(CaptureMode.PHOTO)
        assertThat(controller.applied.last()).isEqualTo(ManualSettings.AUTO)
    }

    @Test
    fun `capture saves and reports the uri`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.onShutter()
        assertThat(vm.uiState.value.event).isEqualTo(CameraEvent.Saved("content://saved/1"))
        assertThat(vm.uiState.value.isCapturing).isFalse()
    }

    @Test
    fun `portrait has no slider, picks the blur itself and keeps the camera automatic`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.PORTRAIT)
        assertThat(vm.uiState.value.showLensExtras).isFalse()
        assertThat(vm.uiState.value.showExposureControl).isFalse()
        vm.onShutter()
        assertThat(processor.applied.last().portraitAperture).isEqualTo(PhotoAdjustments.DEFAULT_APERTURE)
        assertThat(controller.applied.last()).isEqualTo(ManualSettings.AUTO)

        vm.setMode(CaptureMode.PHOTO)
        assertThat(vm.uiState.value.showLensExtras).isTrue()
    }

    @Test
    fun `save location can be switched from the camera screen`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(vm.uiState.value.showGeotagControl).isTrue()
        vm.setGeotag(true)
        assertThat(settings.state.value.geotag).isTrue()
        assertThat(location.following).isTrue()
        vm.setGeotag(false)
        assertThat(settings.state.value.geotag).isFalse()
        assertThat(location.following).isFalse()

        vm.setMode(CaptureMode.VIDEO)
        assertThat(vm.uiState.value.showGeotagControl).isFalse()
    }

    @Test
    fun `geo tag mode prints the place and time and tags the location without save location`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.GEOTAG)
        assertThat(location.following).isTrue()
        assertThat(vm.uiState.value.showGeotagControl).isFalse()
        assertThat(vm.uiState.value.geoPlace?.title).isEqualTo("Westminster, England, United Kingdom")

        vm.onShutter()
        val adjustments = processor.applied.last()
        assertThat(adjustments.location).isEqualTo(GeoPoint(51.5, -0.12, 20.0))
        assertThat(adjustments.stamp?.point).isEqualTo(GeoPoint(51.5, -0.12, 20.0))
        assertThat(adjustments.stamp?.place?.address).isEqualTo("1 Example Street, London")

        vm.setMode(CaptureMode.PHOTO)
        assertThat(location.following).isFalse()
        vm.onShutter()
        assertThat(processor.applied.last().stamp).isNull()
    }

    @Test
    fun `detail mode merges a raw burst and saves no dng, and a zoomed shot is a normal photo`() = runTest {
        controller.all = listOf(back.copy(maxDigitalZoom = 4f), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.DETAIL)
        assertThat(controller.openedWithRaw).containsExactly(false, true).inOrder()
        assertThat(vm.uiState.value.showFlashControl).isFalse()

        vm.onShutter()
        assertThat(controller.rawBursts).containsExactly(DETAIL_FRAMES)
        assertThat(processor.developed).containsExactly(DETAIL_FRAMES)
        assertThat(controller.capturedWithRaw).isEmpty()
        assertThat(media.saved).isEqualTo(1)

        vm.onPinch(2f)
        vm.onShutter()
        assertThat(controller.rawBursts).hasSize(1)
        assertThat(controller.capturedWithRaw).containsExactly(false)

        vm.setMode(CaptureMode.PHOTO)
        assertThat(controller.openedWithRaw.last()).isFalse()
    }

    @Test
    fun `raw toggles the session only in pro mode on a raw capable camera`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setRawEnabled(true) // photo mode: no effect on the session
        assertThat(controller.openedWithRaw).containsExactly(false)

        vm.setMode(CaptureMode.PRO)
        assertThat(controller.openedWithRaw).containsExactly(false, true).inOrder()

        vm.onShutter()
        assertThat(controller.capturedWithRaw).containsExactly(true)
        assertThat(media.saved).isEqualTo(2) // JPEG and DNG

        vm.setMode(CaptureMode.PHOTO)
        assertThat(controller.openedWithRaw.last()).isFalse()
    }

    @Test
    fun `shows the last saved photo until a new one is taken`() = runTest {
        val vm = viewModel()
        assertThat(vm.uiState.value.lastCaptureUri).isEqualTo("content://saved/earlier")
        vm.onSurfaceReady(Target(1440, 1080))
        vm.onShutter()
        assertThat(vm.uiState.value.lastCaptureUri).isEqualTo("content://saved/1")
    }

    @Test
    fun `timer counts down before capturing and a second tap cancels`() = runTest {
        settings.state.update { it.copy(timer = TimerSetting.THREE) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))

        vm.onShutter()
        assertThat(vm.uiState.value.countdown).isEqualTo(3)
        advanceTimeBy(1_500)
        assertThat(vm.uiState.value.countdown).isEqualTo(2)
        vm.onShutter() // cancel
        assertThat(vm.uiState.value.countdown).isNull()
        advanceTimeBy(5_000)
        assertThat(controller.capturedWithRaw).isEmpty()

        vm.onShutter()
        advanceTimeBy(3_100)
        runCurrent()
        assertThat(controller.capturedWithRaw).hasSize(1)
        assertThat(vm.uiState.value.countdown).isNull()
    }

    @Test
    fun `flash setting reaches the camera`() = runTest {
        val vm = viewModel()
        assertThat(controller.flashModes).containsExactly(FlashMode.OFF)
        vm.cycleFlash()
        assertThat(controller.flashModes.last()).isEqualTo(FlashMode.AUTO)
    }

    @Test
    fun `changing the photo shape keeps the camera running`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(controller.openedWithAspect).containsExactly(StillAspect.FOUR_THREE)

        vm.cycleAspectRatio() // 9:16: a crop of the same 4:3 frame
        vm.cycleAspectRatio() // full screen
        assertThat(controller.openedWithAspect).containsExactly(StillAspect.FOUR_THREE)
    }

    @Test
    fun `full screen photos are cropped to the display shape`() = runTest {
        settings.state.update { it.copy(aspectRatio = AspectRatioSetting.FULL_SCREEN) }
        val vm = viewModel()
        vm.onDisplayAspect(0.45f)
        vm.onSurfaceReady(Target(1440, 1080))
        vm.onShutter()
        assertThat(processor.applied.single()).isEqualTo(PhotoAdjustments(cropAspect = 0.45f, mirror = false, enhance = true))
    }

    @Test
    fun `front camera photos are mirrored only when selfie mirror is on`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.switchCamera()
        vm.onShutter()
        assertThat(processor.applied.last().mirror).isTrue()

        settings.state.update { it.copy(selfieMirror = false) }
        vm.onShutter()
        assertThat(processor.applied.last().mirror).isFalse()
    }

    @Test
    fun `front camera without flash lights the screen in low light on auto`() = runTest {
        settings.state.update { it.copy(flash = FlashMode.AUTO) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.switchCamera()
        controller.state.update {
            (it as CameraState.Previewing).copy(liveExposure = LiveExposure(iso = 1600, exposureTimeNs = 33_000_000L))
        }
        vm.onShutter()
        assertThat(vm.uiState.value.screenFlash).isTrue()
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(vm.uiState.value.screenFlash).isFalse()
        assertThat(controller.capturedWithRaw).hasSize(1)
    }

    @Test
    fun `shutter sound is forced where the law requires it`() = runTest {
        controller.mustPlayShutterSound = true
        settings.state.update { it.copy(shutterSound = false) }
        val vm = viewModel()
        assertThat(vm.uiState.value.shutterSoundOn).isTrue()
    }

    @Test
    fun `ultra-wide button switches to the separate wide camera and back`() = runTest {
        controller.all = listOf(
            back.copy(equivalentFocalLengthMm = 26f, maxDigitalZoom = 4f),
            backWide.copy(equivalentFocalLengthMm = 13f),
            front,
        )
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        val presets = vm.uiState.value.zoomPresets
        assertThat(presets.map { it.label }).containsExactly(0.5f, 1f, 2f, 3f).inOrder()

        vm.selectZoomPreset(presets.first())
        assertThat(controller.opened.last()).isEqualTo("2")
        assertThat(vm.uiState.value.displayZoom).isEqualTo(0.5f)
        assertThat(vm.uiState.value.activePreset).isEqualTo(presets.first())

        vm.selectZoomPreset(presets[2])
        assertThat(controller.opened.last()).isEqualTo("0")
        assertThat(controller.zooms.last()).isEqualTo(2f)
        assertThat(vm.uiState.value.displayZoom).isEqualTo(2f)
    }

    @Test
    fun `pinch zoom stays inside the camera's range`() = runTest {
        controller.all = listOf(back.copy(maxDigitalZoom = 4f), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.onPinch(1.5f)
        assertThat(controller.zooms.last()).isEqualTo(1.5f)
        vm.onPinch(10f)
        assertThat(controller.zooms.last()).isEqualTo(4f)
        vm.onPinch(0.01f)
        assertThat(controller.zooms.last()).isEqualTo(1f)
    }

    @Test
    fun `macro uses the closest focusing camera and returns to the main one`() = runTest {
        controller.all = listOf(
            back,
            backWide.copy(minFocusDistanceDiopters = 33f, supportsMacroAf = true),
            front,
        )
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(vm.uiState.value.macroAvailable).isTrue()

        vm.toggleMacro()
        assertThat(controller.macros).containsExactly(true)
        assertThat(controller.opened.last()).isEqualTo("2")

        vm.toggleMacro()
        assertThat(controller.macros).containsExactly(true, false).inOrder()
        assertThat(controller.opened.last()).isEqualTo("0")
    }

    @Test
    fun `macro zooms to a close-focusing lens hidden behind the main camera`() = runTest {
        // Like Motorola: one back camera whose ultra-wide focuses at 3 cm but isn't listed on its own.
        controller.all = listOf(back.copy(zoomRatioRange = 0.5f..10f, macroLensZoom = 0.5f), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(vm.uiState.value.macroAvailable).isTrue()

        vm.toggleMacro()
        assertThat(vm.uiState.value.macro).isTrue()
        assertThat(controller.zooms.last()).isEqualTo(0.5f)
        assertThat(controller.opened).containsExactly("0")

        vm.toggleMacro()
        assertThat(vm.uiState.value.macro).isFalse()
        assertThat(controller.zooms.last()).isEqualTo(1f)
    }

    @Test
    fun `macro is for the back cameras only`() = runTest {
        controller.all = listOf(back, front.copy(minFocusDistanceDiopters = 33f, supportsMacroAf = true))
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.switchCamera()
        assertThat(vm.uiState.value.macroAvailable).isFalse()
        vm.toggleMacro()
        assertThat(vm.uiState.value.macro).isFalse()
    }

    @Test
    fun `tap tracks the subject only when the setting is on`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.focusAt(0.5f, 0.5f)
        settings.state.update { it.copy(autoFocusTracking = false) }
        vm.focusAt(0.5f, 0.5f)
        assertThat(controller.focused).containsExactly(true, false).inOrder()
    }

    @Test
    fun `the chosen look is applied to the saved photo`() = runTest {
        settings.state.update { it.copy(look = ShotLook.VIVID) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.onShutter()
        assertThat(processor.applied.last().look).isEqualTo(ShotLook.VIVID)

        vm.setLook(ShotLook.BLACK_AND_WHITE)
        vm.onShutter()
        assertThat(processor.applied.last().look).isEqualTo(ShotLook.BLACK_AND_WHITE)
    }

    @Test
    fun `night on merges a burst when the maker has no night mode`() = runTest {
        settings.state.update { it.copy(night = NightSetting.ON) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(vm.uiState.value.nightActive).isTrue()
        vm.onShutter()
        assertThat(controller.bursts).containsExactly(8)
        assertThat(processor.merged).containsExactly(8)
        assertThat(controller.capturedWithRaw).isEmpty()
        assertThat(vm.uiState.value.nightCapturing).isFalse()
    }

    @Test
    fun `night auto only kicks in when it is dark`() = runTest {
        settings.state.update { it.copy(night = NightSetting.AUTO) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        controller.state.update {
            (it as CameraState.Previewing).copy(liveExposure = LiveExposure(iso = 100, exposureTimeNs = 10_000_000L))
        }
        vm.onShutter()
        assertThat(controller.bursts).isEmpty()

        controller.state.update {
            (it as CameraState.Previewing).copy(liveExposure = LiveExposure(iso = 3200, exposureTimeNs = 66_000_000L))
        }
        vm.onShutter()
        assertThat(controller.bursts).containsExactly(8)
    }

    @Test
    fun `night is on auto by default and merges a burst in ordinary indoor light`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        controller.state.update {
            (it as CameraState.Previewing).copy(liveExposure = LiveExposure(iso = 640, exposureTimeNs = 33_000_000L))
        }
        assertThat(vm.uiState.value.nightActive).isTrue()
        vm.onShutter()
        assertThat(controller.bursts).containsExactly(8)
    }

    @Test
    fun `flash on auto keeps night auto out of the way`() = runTest {
        settings.state.update { it.copy(flash = FlashMode.AUTO) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        controller.state.update {
            (it as CameraState.Previewing).copy(liveExposure = LiveExposure(iso = 3200, exposureTimeNs = 66_000_000L))
        }
        assertThat(vm.uiState.value.nightActive).isFalse()
    }

    @Test
    fun `night is off in pro mode and when the flash is forced on`() = runTest {
        controller.all = listOf(back.copy(hasFlash = true), front)
        settings.state.update { it.copy(night = NightSetting.ON, flash = FlashMode.ON) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.onShutter()
        assertThat(controller.bursts).isEmpty()

        settings.state.update { it.copy(flash = FlashMode.OFF) }
        vm.setMode(CaptureMode.PRO)
        vm.onShutter()
        assertThat(controller.bursts).isEmpty()
    }

    @Test
    fun `high res opens the full sensor at 1x and goes back for photo`() = runTest {
        controller.all = listOf(back.copy(highResJpegSize = PixelSize(8160, 6144), highResNeedsMaximumResolution = true), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(controller.openedHighRes.last()).isFalse()

        vm.setMode(CaptureMode.HIGHRES)
        assertThat(controller.openedHighRes.last()).isTrue()
        assertThat(vm.uiState.value.highResActive).isTrue()
        assertThat(vm.uiState.value.showAspectControl).isFalse()
        vm.onPinch(2f)
        assertThat(vm.uiState.value.zoomRatio).isEqualTo(1f)

        vm.setMode(CaptureMode.PHOTO)
        assertThat(controller.openedHighRes.last()).isFalse()
        assertThat(vm.uiState.value.showAspectControl).isTrue()
    }

    @Test
    fun `slow motion is hidden where the camera has no high-speed video`() = runTest {
        controller.all = listOf(back.copy(supportsHighSpeedVideo = false), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(vm.uiState.value.availableModes).doesNotContain(CaptureMode.SLOW_MOTION)
        assertThat(vm.uiState.value.availableModes).contains(CaptureMode.VIDEO)
    }

    @Test
    fun `slow motion goes away when the phone refuses its high-speed session`() = runTest {
        val fast = back.copy(supportsHighSpeedVideo = true)
        controller.all = listOf(fast, front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.SLOW_MOTION)
        vm.onSurfaceReady(Target(1080, 1920))
        // The camera opened at the normal rate and now reports no high-speed video.
        controller.state.value = CameraState.Previewing(fast.copy(supportsHighSpeedVideo = false), ManualSettings.AUTO, null)
        assertThat(vm.uiState.value.availableModes).doesNotContain(CaptureMode.SLOW_MOTION)
        assertThat(vm.uiState.value.mode).isEqualTo(CaptureMode.VIDEO)
    }

    @Test
    fun `switching to a front camera that can't do the mode goes back to photo`() = runTest {
        val basicFront = front.copy(isoRange = null, exposureTimeRangeNs = null, exposureCompensationRange = 0..0, supportsRaw = false)
        controller.all = listOf(back, basicFront)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(vm.uiState.value.availableModes).contains(CaptureMode.PRO)
        vm.setMode(CaptureMode.PRO)

        vm.switchCamera()
        assertThat(vm.uiState.value.selectedCamera?.cameraId).isEqualTo(basicFront.cameraId)
        assertThat(vm.uiState.value.mode).isEqualTo(CaptureMode.PHOTO)
        assertThat(vm.uiState.value.availableModes).doesNotContain(CaptureMode.PRO)
        assertThat(controller.openedWithRaw.last()).isFalse()
    }

    @Test
    fun `dual says so where the phone won't run both cameras`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.DUAL)
        assertThat(vm.uiState.value.dualUnavailable).isTrue()
        assertThat(vm.uiState.value.dualOpen).isFalse()

        vm.setMode(CaptureMode.PHOTO)
        assertThat(vm.uiState.value.dualUnavailable).isFalse()
    }

    @Test
    fun `high res says so on a camera with nothing bigger`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.HIGHRES)
        assertThat(controller.openedHighRes.last()).isFalse()
        assertThat(vm.uiState.value.highResActive).isFalse()
        assertThat(vm.uiState.value.highResUnavailable).isTrue()
    }

    @Test
    fun `night on uses the maker's night mode where the camera has one`() = runTest {
        controller.all = listOf(back.copy(extensions = setOf(CameraExtension.NIGHT)), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(controller.openedWithExtension.last()).isNull()

        settings.state.update { it.copy(night = NightSetting.ON) }
        assertThat(controller.openedWithExtension.last()).isEqualTo(CameraExtension.NIGHT)
        assertThat(vm.uiState.value.showFlashControl).isFalse()
        vm.onShutter()
        assertThat(controller.bursts).isEmpty()
        assertThat(controller.capturedWithRaw).hasSize(1)

        settings.state.update { it.copy(night = NightSetting.OFF) }
        assertThat(controller.openedWithExtension.last()).isNull()
    }

    @Test
    fun `phone's hdr uses the maker's hdr mode for normal photos where offered`() = runTest {
        controller.all = listOf(back.copy(extensions = setOf(CameraExtension.AUTO, CameraExtension.HDR)), front)
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(controller.openedWithExtension.last()).isNull()

        settings.state.update { it.copy(phoneHdr = true) }
        assertThat(controller.openedWithExtension.last()).isEqualTo(CameraExtension.HDR)
        controller.state.update {
            (it as CameraState.Previewing).copy(liveExposure = LiveExposure(iso = 400, exposureTimeNs = 20_000_000L))
        }
        vm.onShutter()
        assertThat(controller.bursts).isEmpty()
        assertThat(controller.capturedWithRaw).hasSize(1)

        // Night on wins over HDR: this camera has no maker Night mode, so it is our own merge.
        settings.state.update { it.copy(night = NightSetting.ON) }
        assertThat(controller.openedWithExtension.last()).isNull()
        vm.setMode(CaptureMode.PRO)
        assertThat(vm.uiState.value.wantedExtension).isNull()
    }

    @Test
    fun `phone's hdr falls back to the maker's automatic mode and to the normal camera`() = runTest {
        controller.all = listOf(back.copy(extensions = setOf(CameraExtension.AUTO)), front)
        settings.state.update { it.copy(phoneHdr = true) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(controller.openedWithExtension.last()).isEqualTo(CameraExtension.AUTO)

        vm.switchCamera()
        assertThat(controller.openedWithExtension.last()).isNull()
    }

    @Test
    fun `indoor light merges a short burst and daylight takes a single frame`() = runTest {
        settings.state.update { it.copy(night = NightSetting.OFF) }
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        controller.state.update {
            (it as CameraState.Previewing).copy(liveExposure = LiveExposure(iso = 50, exposureTimeNs = 2_000_000L))
        }
        vm.onShutter()
        assertThat(controller.bursts).isEmpty()

        controller.state.update {
            (it as CameraState.Previewing).copy(liveExposure = LiveExposure(iso = 250, exposureTimeNs = 20_000_000L))
        }
        vm.onShutter()
        assertThat(controller.bursts).containsExactly(4)
        assertThat(vm.uiState.value.nightCapturing).isFalse()

        // Flash means a single lit frame.
        settings.state.update { it.copy(flash = FlashMode.AUTO) }
        assertThat(vm.uiState.value.burstFrames).isEqualTo(0)
    }

    @Test
    fun `enhance is on by default and can be turned off`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.onShutter()
        assertThat(processor.applied.last().enhance).isTrue()

        vm.toggleEnhance()
        vm.onShutter()
        assertThat(processor.applied.last().enhance).isFalse()
    }

    @Test
    fun `the camera closes in the background and reopens on return`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        val opens = controller.opened.size
        vm.onForegroundChanged(false)
        assertThat(controller.state.value).isEqualTo(CameraState.Closed)
        vm.onForegroundChanged(true)
        assertThat(controller.opened).hasSize(opens + 1)
    }

    @Test
    fun `the same surface reported twice opens the camera once`() = runTest {
        val vm = viewModel()
        val target = Target(1440, 1080)
        vm.onSurfaceReady(target)
        vm.onSurfaceReady(target)
        assertThat(controller.opened).hasSize(1)
    }

    @Test
    fun `video mode opens a video session with an upright preview`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        vm.setMode(CaptureMode.VIDEO)
        assertThat(vm.uiState.value.previewSize).isEqualTo(PixelSize(1080, 1920))
        assertThat(controller.videoOpened).isEmpty()

        vm.onSurfaceReady(Target(1080, 1920))
        assertThat(controller.videoOpened).containsExactly(VideoSpec(VideoKind.STANDARD))
    }

    @Test
    fun `each video mode gets its own session and photo mode goes back to stills`() = runTest {
        val vm = viewModel()
        vm.setMode(CaptureMode.VIDEO)
        vm.onSurfaceReady(Target(1080, 1920))
        vm.setMode(CaptureMode.CINEMATIC)
        vm.setMode(CaptureMode.TIMELAPSE)
        assertThat(controller.videoOpened.map { it.kind })
            .containsExactly(VideoKind.STANDARD, VideoKind.CINEMATIC, VideoKind.TIMELAPSE).inOrder()

        vm.setMode(CaptureMode.PHOTO)
        vm.onSurfaceReady(Target(1440, 1080))
        assertThat(controller.opened).hasSize(4)
        assertThat(controller.videoOpened).hasSize(3)
    }

    @Test
    fun `the shutter starts and stops a recording and saves it`() = runTest {
        val vm = recordingViewModel()
        assertThat(vm.uiState.value.recording).isTrue()
        assertThat(controller.recordingActive).isTrue()

        vm.onShutter()
        assertThat(vm.uiState.value.recording).isFalse()
        assertThat(controller.recordingActive).isFalse()
        assertThat(media.finishedVideos).containsExactly(true)
        assertThat(vm.uiState.value.event).isEqualTo(CameraEvent.Saved("content://video/1"))
        assertThat(vm.uiState.value.lastCaptureUri).isEqualTo("content://video/1")
    }

    @Test
    fun `a recording with nothing in it is discarded`() = runTest {
        val vm = recordingViewModel()
        controller.stopResult = false
        vm.onShutter()
        assertThat(media.finishedVideos).containsExactly(false)
        assertThat(vm.uiState.value.event).isEqualTo(CameraEvent.RecordingFailed)
    }

    @Test
    fun `a recording that fails to start leaves no file behind`() = runTest {
        controller.failRecording = true
        val vm = viewModel()
        vm.setMode(CaptureMode.VIDEO)
        vm.onSurfaceReady(Target(1080, 1920))
        vm.onShutter()
        assertThat(vm.uiState.value.recording).isFalse()
        assertThat(media.finishedVideos).containsExactly(false)
        assertThat(vm.uiState.value.event).isEqualTo(CameraEvent.RecordingFailed)
    }

    @Test
    fun `going to the background while recording saves the video first`() = runTest {
        val vm = recordingViewModel()
        vm.onForegroundChanged(false)
        assertThat(media.finishedVideos).containsExactly(true)
        assertThat(controller.state.value).isEqualTo(CameraState.Closed)
    }

    @Test
    fun `losing the camera while recording keeps what was filmed`() = runTest {
        val vm = recordingViewModel()
        controller.state.value = CameraState.Error(CameraError.CAMERA_IN_USE)
        assertThat(media.finishedVideos).containsExactly(true)
        assertThat(vm.uiState.value.recording).isFalse()
    }

    @Test
    fun `mode, camera and lens stay put while recording`() = runTest {
        controller.all = listOf(
            back.copy(equivalentFocalLengthMm = 26f, maxDigitalZoom = 4f),
            backWide.copy(equivalentFocalLengthMm = 13f),
            front,
        )
        val vm = recordingViewModel()
        val opens = controller.opened.size
        vm.setMode(CaptureMode.PHOTO)
        vm.switchCamera()
        vm.selectZoomPreset(vm.uiState.value.zoomPresets.first { it.cameraId == backWide.cameraId })
        assertThat(vm.uiState.value.mode).isEqualTo(CaptureMode.VIDEO)
        assertThat(controller.opened).hasSize(opens)
        assertThat(vm.uiState.value.recording).isTrue()
    }

    @Test
    fun `video frames get the chosen look and the live enhancement`() = runTest {
        val vm = viewModel()
        vm.setLook(ShotLook.VIVID)
        val (look, enhance) = controller.videoFilters.last()
        assertThat(look.toList()).isEqualTo(LookMatrix.forLook(ShotLook.VIVID).toList())
        assertThat(enhance).isNotNull()

        vm.toggleEnhance()
        assertThat(controller.videoFilters.last().second).isNull()
    }

    @Test
    fun `4k is offered only where supported and reopens the session`() = runTest {
        controller.all = listOf(backWide, back.copy(videoResolutions = setOf(VideoResolution.FHD, VideoResolution.UHD)), front)
        val vm = viewModel()
        vm.setMode(CaptureMode.VIDEO)
        vm.onSurfaceReady(Target(1080, 1920))
        assertThat(vm.uiState.value.showResolutionControl).isTrue()

        vm.toggleVideoResolution()
        assertThat(controller.videoOpened.last().resolution).isEqualTo(VideoResolution.UHD)

        vm.setMode(CaptureMode.PHOTO)
        assertThat(vm.uiState.value.showResolutionControl).isFalse()
    }

    @Test
    fun `in video the flash is a light that is on or off`() = runTest {
        controller.all = listOf(backWide, back.copy(hasFlash = true), front)
        val vm = viewModel()
        vm.setMode(CaptureMode.VIDEO)
        vm.cycleFlash()
        assertThat(vm.uiState.value.cameraSettings.flash).isEqualTo(FlashMode.ON)
        vm.cycleFlash()
        assertThat(vm.uiState.value.cameraSettings.flash).isEqualTo(FlashMode.OFF)
    }

    /** A view model in Video mode with a recording running. */
    private fun recordingViewModel(): CameraViewModel {
        val vm = viewModel()
        vm.setMode(CaptureMode.VIDEO)
        vm.onSurfaceReady(Target(1080, 1920))
        vm.onShutter()
        return vm
    }

    @Test
    fun `a camera taken away is reopened`() = runTest {
        val vm = viewModel()
        vm.onSurfaceReady(Target(1440, 1080))
        controller.state.value = CameraState.Error(CameraError.CAMERA_DISABLED)
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(controller.opened).hasSize(2)
        assertThat(vm.uiState.value.cameraState).isInstanceOf(CameraState.Previewing::class.java)
    }

    private class FakeSettingsRepository : SettingsRepository {
        val state = MutableStateFlow(CameraSettings())
        override val settings = state
        override suspend fun update(transform: (CameraSettings) -> CameraSettings) = state.update(transform)
        override suspend fun reset() {
            state.value = CameraSettings()
        }
    }

    private data class Target(override val width: Int, override val height: Int) : PreviewTarget

    private class FakeCameraController(var all: List<CameraCapabilities>) : CameraController {
        override val state = MutableStateFlow<CameraState>(CameraState.Closed)
        override val histogram = MutableStateFlow<Histogram?>(null)
        val opened = mutableListOf<String>()
        val openedWithRaw = mutableListOf<Boolean>()
        val capturedWithRaw = mutableListOf<Boolean>()
        val applied = mutableListOf<ManualSettings>()
        val flashModes = mutableListOf<FlashMode>()
        val previewAspects = mutableListOf<StillAspect>()
        val openedWithAspect = mutableListOf<StillAspect>()
        val openedHighRes = mutableListOf<Boolean>()
        var mustPlayShutterSound = false

        override suspend fun cameras() = all
        override suspend fun deviceProfile() = DeviceProfile(all, mustPlayShutterSound = mustPlayShutterSound)
        val openedWithExtension = mutableListOf<CameraExtension?>()
        val bursts = mutableListOf<Int>()
        override suspend fun previewSize(cameraId: String, aspect: StillAspect, extension: CameraExtension?): PixelSize {
            previewAspects += aspect
            return if (aspect == StillAspect.FOUR_THREE) PixelSize(1440, 1080) else PixelSize(1920, 1080)
        }
        override suspend fun open(
            cameraId: String,
            target: PreviewTarget,
            rawEnabled: Boolean,
            aspect: StillAspect,
            extension: CameraExtension?,
            highRes: Boolean,
        ) {
            opened += cameraId
            openedWithExtension += extension
            openedWithRaw += rawEnabled
            openedWithAspect += aspect
            openedHighRes += highRes
            state.value = CameraState.Previewing(all.first { it.cameraId == cameraId }, ManualSettings.AUTO, null)
        }
        override suspend fun setFlashMode(mode: FlashMode) {
            flashModes += mode
        }
        override suspend fun applySettings(settings: ManualSettings) {
            applied += settings
        }
        val focused = mutableListOf<Boolean>()
        val zooms = mutableListOf<Float>()
        val macros = mutableListOf<Boolean>()
        override val focusTarget = MutableStateFlow<FocusTarget?>(null)
        override suspend fun focusAt(x: Float, y: Float, track: Boolean) {
            focused += track
        }
        override suspend fun setZoom(ratio: Float) {
            zooms += ratio
        }
        override suspend fun setMacro(enabled: Boolean) {
            macros += enabled
        }
        val exposureLocks = mutableListOf<Boolean>()
        override suspend fun lockExposure(locked: Boolean) {
            exposureLocks += locked
        }
        override suspend fun capture(deviceRotationDegrees: Int, includeRaw: Boolean): CaptureBundle {
            capturedWithRaw += includeRaw
            val jpeg = CapturedImage(ByteArray(1), ImageFormat.JPEG, PixelSize(4000, 3000), 0L)
            val raw = CapturedImage(ByteArray(1), ImageFormat.DNG, PixelSize(4000, 3000), 0L).takeIf { includeRaw }
            return CaptureBundle(jpeg, raw)
        }
        override suspend fun captureBurst(deviceRotationDegrees: Int, frames: Int): List<CapturedImage> {
            bursts += frames
            return List(frames) { CapturedImage(ByteArray(1), ImageFormat.JPEG, PixelSize(4000, 3000), 0L) }
        }
        val rawBursts = mutableListOf<Int>()
        override suspend fun captureRawBurst(deviceRotationDegrees: Int, frames: Int): RawBurst {
            rawBursts += frames
            return RawBurst(
                frames = List(frames) { ShortArray(4) },
                width = 2,
                height = 2,
                pattern = listOf(RawColour.RED, RawColour.GREEN, RawColour.GREEN, RawColour.BLUE),
                blackLevel = FloatArray(4),
                whiteLevel = 1023,
                whiteBalance = floatArrayOf(1f, 1f, 1f),
                colourMatrix = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
                noiseScale = null,
                noiseOffset = null,
                shading = null,
                rotationDegrees = 90,
                preview = CapturedImage(ByteArray(1), ImageFormat.JPEG, PixelSize(4000, 3000), 0L),
            )
        }
        val videoOpened = mutableListOf<VideoSpec>()
        val videoFilters = mutableListOf<Pair<FloatArray, EnhanceParams?>>()
        var recordingActive = false
        var stopResult = true
        var failRecording = false
        override suspend fun videoPreviewSize(cameraId: String, spec: VideoSpec) = PixelSize(1080, 1920)
        override suspend fun openVideo(cameraId: String, target: PreviewTarget, spec: VideoSpec) {
            opened += cameraId
            videoOpened += spec
            state.value = CameraState.Previewing(all.first { it.cameraId == cameraId }, ManualSettings.AUTO, null)
        }
        override fun setVideoFilter(look: FloatArray, enhance: EnhanceParams?) {
            videoFilters += look to enhance
        }
        override suspend fun startRecording(output: FileDescriptor, deviceRotationDegrees: Int) {
            if (failRecording) error("Recorder didn't start")
            recordingActive = true
        }
        override suspend fun stopRecording(): Boolean {
            recordingActive = false
            return stopResult
        }
        override suspend fun close() {
            state.value = CameraState.Closed
        }
    }

    private fun camera(id: String, facing: LensFacing, size: PixelSize) = CameraCapabilities(
        cameraId = id,
        lensFacing = facing,
        hardwareLevel = HardwareLevel.FULL,
        sensorSize = size,
        maxJpegSize = size,
        isoRange = 100..3200,
        exposureTimeRangeNs = 100_000L..1_000_000_000L,
        exposureCompensationRange = -6..6,
        exposureCompensationStep = 1f / 3,
        whiteBalancePresets = emptySet(),
        supportsManualWhiteBalance = false,
        supportsRaw = true,
        supportsTapToFocus = true,
        hasLensDistortionCalibration = false,
    )
}

private const val TRIAL_START = 1_000_000_000_000L
