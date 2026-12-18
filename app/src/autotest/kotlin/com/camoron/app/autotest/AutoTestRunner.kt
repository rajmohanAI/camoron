package com.camoron.app.autotest

import android.os.SystemClock
import com.camoron.core.common.DiagnosticLog
import com.camoron.domain.model.CameraSettings
import com.camoron.domain.model.CameraState
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.ManualSettings
import com.camoron.domain.model.PhotoAdjustments
import com.camoron.domain.model.ProPreset
import com.camoron.domain.model.ScanMath
import com.camoron.domain.model.ScanSet
import com.camoron.domain.model.ScanShot
import com.camoron.domain.model.VideoResolution
import com.camoron.domain.portrait.PortraitMotionCheck
import com.camoron.domain.model.WhiteBalance
import com.camoron.domain.repository.ObjectScanner
import com.camoron.domain.repository.ScanBuildException
import com.camoron.feature.camera.CameraEvent
import com.camoron.feature.camera.CameraUiState
import com.camoron.feature.camera.CameraViewModel
import com.camoron.feature.camera.CaptureMode
import com.camoron.feature.camera.MoreWheel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

data class AutoTestProgress(
    val done: Int,
    val total: Int,
    val current: String,
    val passed: Int,
    val failed: Int,
)

private class StepFailure(message: String) : Exception(message)

/**
 * Drives the camera screen's [vm] through every mode this phone offers, on the back and then the
 * front camera, exactly as the buttons would: switches mode, sets each option, presses the
 * shutter and waits for the photo or video to be saved. Each step's result goes to [run] as soon
 * as it is known.
 */
class AutoTestRunner(
    private val vm: CameraViewModel,
    private val run: AutoTestRun,
    private val onProgress: (AutoTestProgress) -> Unit,
    /** The 3D Scanner, checked on the back camera where the phone offers it. */
    private val scanner: ObjectScanner? = null,
) {
    private val state: CameraUiState get() = vm.uiState.value
    private var done = 0
    private var total = 0
    private var passed = 0
    private var failed = 0
    private lateinit var initialSettings: CameraSettings

    suspend fun run() {
        report("Waiting for the camera")
        if (!awaitPreview(OPEN_TIMEOUT_MS)) {
            record(
                StepResult("camera-open", "Camera opens", "BACK", "PHOTO", StepStatus.FAIL, "The camera didn't open in ${OPEN_TIMEOUT_MS / 1000}s: ${state.cameraState}"),
            )
            return
        }
        initialSettings = state.cameraSettings
        val sides = buildList {
            add(LensFacing.BACK)
            if (state.canSwitchCamera) add(LensFacing.FRONT)
        }
        // A first guess at the length, so the progress bar means something; fixed once the front is open.
        total = sides.size * ESTIMATED_STEPS_PER_SIDE
        for ((index, facing) in sides.withIndex()) {
            if (!openSide(facing)) continue
            val camera = state.selectedCamera
            val available = state.availableModes
            val presets = state.zoomPresets.filter { it.cameraId.isNotEmpty() }
            val scan3d = facing == LensFacing.BACK && scanner?.isSupported() == true
            val scan3dName = listOf(SCAN3D_NAME).filter { facing == LensFacing.BACK }
            run.addSide(
                SideSummary(
                    facing = facing.name,
                    cameraId = camera?.cameraId.orEmpty(),
                    available = AutoTestPlan.ORDER.filter { it in available }.map(AutoTestPlan::modeName) + scan3dName.filter { scan3d },
                    hidden = CaptureMode.entries.filter { it !in available }.map(AutoTestPlan::modeName) + scan3dName.filter { !scan3d },
                    zoomButtons = presets.map { "${AutoTestPlan.zoomLabel(it.label)} (camera ${it.cameraId}, zoom ${it.zoomRatio})" },
                    capabilities = camera.toString(),
                ),
            )
            val steps = AutoTestPlan.stepsFor(facing, available, camera, presets, scan3d)
            val remainingSides = sides.size - index - 1
            total = done + steps.size + remainingSides * ESTIMATED_STEPS_PER_SIDE
            for (step in steps) runStep(step)
        }
        report("Putting the camera back")
        runCatching { restore() }
    }

    private suspend fun openSide(facing: LensFacing): Boolean {
        report("Opening the ${facing.name.lowercase()} camera")
        if (state.mode != CaptureMode.PHOTO) {
            vm.setMode(CaptureMode.PHOTO)
            awaitPreview(OPEN_TIMEOUT_MS)
        }
        if (state.selectedCamera?.lensFacing != facing) {
            vm.switchCamera()
            val switched = withTimeoutOrNull(OPEN_TIMEOUT_MS) {
                vm.uiState.first { it.selectedCamera?.lensFacing == facing && it.cameraState is CameraState.Previewing }
            } != null
            if (!switched) {
                record(StepResult("${facing.name.lowercase()}-open", "Switch to the ${facing.name.lowercase()} camera", facing.name, "PHOTO", StepStatus.FAIL, "Didn't switch: ${state.cameraState}"))
                return false
            }
        }
        delay(SETTLE_MS)
        return awaitPreview(OPEN_TIMEOUT_MS)
    }

    private suspend fun runStep(step: TestStep) {
        report(step.title)
        run.startStep(step.title)
        val logMark = DiagnosticLog.entries().firstOrNull()
        val started = SystemClock.elapsedRealtime()
        var status = StepStatus.PASS
        var message = ""
        var uri: String? = null
        var cameraNote = ""
        try {
            withTimeout(stepBudget(step)) {
                enterMode(step.mode)
                val applied = step.setup?.let { apply(it) } ?: true
                if (!applied) {
                    status = StepStatus.SKIPPED
                    message = "The camera wouldn't take this setting"
                } else {
                    awaitPreview(OPEN_TIMEOUT_MS)
                    delay(SETTLE_MS)
                    cameraNote = describeCamera()
                    val outcome = if (step.mode == CaptureMode.SLOW_MOTION && state.mode != CaptureMode.SLOW_MOTION) {
                        // The phone lists high-speed video but refused it, so Camoron hid Slow motion.
                        Triple(StepStatus.SKIPPED, "The phone refused high-speed video, so Slow motion is now hidden", null)
                    } else when (step.action) {
                        TestAction.PHOTO -> takePhoto(step)
                        TestAction.VIDEO -> recordVideo(step)
                        TestAction.PANORAMA -> sweepPanorama()
                        TestAction.OBJECT -> captureObject()
                        TestAction.MODEL_3D -> buildModel(step)
                        TestAction.MODE_WHEEL -> turnWheel()
                        TestAction.PORTRAIT_LIVE -> watchPortrait()
                        TestAction.PORTRAIT_MOTION -> portraitMotion()
                    }
                    status = outcome.first
                    message = outcome.second
                    uri = outcome.third
                }
            }
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) {
                status = StepStatus.FAIL
                message = "Timed out after ${stepBudget(step) / 1000}s (${describeState()})"
            } else {
                // Stopped by the user: note it and stop.
                record(StepResult(step.id, step.title, step.facing.name, step.mode.name, StepStatus.SKIPPED, "Test stopped", camera = cameraNote))
                withContext(NonCancellable) { withTimeoutOrNull(SAVE_TIMEOUT_MS) { recover() } }
                throw e
            }
        } catch (e: StepFailure) {
            status = StepStatus.FAIL
            message = e.message.orEmpty()
        } catch (e: Exception) {
            status = StepStatus.FAIL
            message = "${e.javaClass.simpleName}: ${e.message}"
        }
        recover()
        runCatching { step.setup?.let { undo(it) } }
        val problems = DiagnosticLog.entries().takeWhile { it != logMark }.filter { it.contains(" ! ") }.reversed()
        record(
            StepResult(
                id = step.id,
                title = step.title,
                facing = step.facing.name,
                mode = step.mode.name,
                status = status,
                message = message,
                durationMs = SystemClock.elapsedRealtime() - started,
                uri = uri,
                camera = cameraNote,
                problems = problems,
            ),
        )
    }

    private suspend fun enterMode(mode: CaptureMode) {
        if (state.mode == mode) return
        vm.setMode(mode)
        withTimeoutOrNull(SETTING_TIMEOUT_MS) { vm.uiState.first { it.mode == mode } }
            ?: throw StepFailure("Couldn't switch to ${AutoTestPlan.modeName(mode)} (${describeState()})")
        // Some modes reopen the camera with a different session.
        delay(SHORT_MS)
        if (!awaitPreview(OPEN_TIMEOUT_MS)) throw StepFailure("The camera didn't reopen in ${AutoTestPlan.modeName(mode)}: ${state.cameraState}")
    }

    /** Waits until the camera is showing a preview and free to take a picture. */
    private suspend fun awaitPreview(timeoutMs: Long): Boolean {
        val ready = withTimeoutOrNull(timeoutMs) {
            vm.uiState.first { it.cameraState is CameraState.Previewing && !it.isCapturing }
        } != null
        if (!ready && state.cameraState is CameraState.Error) {
            // Same as the screen's Retry button.
            vm.retryCamera()
            return withTimeoutOrNull(timeoutMs) { vm.uiState.first { it.cameraState is CameraState.Previewing && !it.isCapturing } } != null
        }
        return ready
    }

    private suspend fun takePhoto(step: TestStep): Triple<StepStatus, String, String?> {
        // Keep memory in check: let earlier photos finish saving first.
        withTimeoutOrNull(SAVE_TIMEOUT_MS) { vm.uiState.first { it.photosSaving == 0 } }
        vm.eventConsumed()
        val pressed = SystemClock.elapsedRealtime()
        vm.onShutter()
        val event = withTimeoutOrNull(photoTimeout(step)) { vm.uiState.first { it.event != null }.event }
        vm.eventConsumed()
        val took = SystemClock.elapsedRealtime() - pressed
        return when (event) {
            is CameraEvent.Saved -> Triple(StepStatus.PASS, "Saved in ${took} ms", event.uri)
            CameraEvent.CaptureFailed -> Triple(StepStatus.FAIL, "The app said the photo failed after ${took} ms", null)
            null -> Triple(StepStatus.FAIL, "No photo after ${photoTimeout(step) / 1000}s (${describeState()})", null)
            else -> Triple(StepStatus.FAIL, "Unexpected result: $event", null)
        }
    }

    private suspend fun recordVideo(step: TestStep): Triple<StepStatus, String, String?> {
        vm.eventConsumed()
        vm.onShutter()
        val started = withTimeoutOrNull(SETTING_TIMEOUT_MS * 2) { vm.uiState.first { it.recording || it.event != null } }
        if (started == null) return Triple(StepStatus.FAIL, "Recording didn't start (${describeState()})", null)
        if (!started.recording) {
            vm.eventConsumed()
            return Triple(StepStatus.FAIL, "Recording failed to start", null)
        }
        delay(step.recordSeconds * 1000L)
        if (!state.recording) {
            vm.eventConsumed()
            return Triple(StepStatus.FAIL, "Recording stopped by itself before ${step.recordSeconds}s", null)
        }
        vm.onShutter()
        val event = withTimeoutOrNull(SAVE_TIMEOUT_MS) { vm.uiState.first { it.event != null && !it.recording }.event }
        vm.eventConsumed()
        return when (event) {
            is CameraEvent.Saved -> Triple(StepStatus.PASS, "Recorded ${step.recordSeconds}s and saved", event.uri)
            CameraEvent.RecordingFailed -> Triple(StepStatus.FAIL, "The app said the recording failed", null)
            null -> Triple(StepStatus.FAIL, "The video wasn't saved in ${SAVE_TIMEOUT_MS / 1000}s", null)
            else -> Triple(StepStatus.FAIL, "Unexpected result: $event", null)
        }
    }

    /**
     * 3D Scanner: takes [AutoTestPlan.MODEL_SHOTS] photos and builds a model from them as if they
     * were taken all round the object. On a tripod they all show one side, so this checks the
     * object finder, carving and saving run on this phone, not the model's shape.
     */
    private suspend fun buildModel(step: TestStep): Triple<StepStatus, String, String?> {
        val scanner = scanner ?: return Triple(StepStatus.SKIPPED, "No 3D Scanner in this build", null)
        val uris = mutableListOf<String>()
        repeat(AutoTestPlan.MODEL_SHOTS) { n ->
            awaitPreview(OPEN_TIMEOUT_MS)
            val (status, message, uri) = takePhoto(step)
            if (status != StepStatus.PASS || uri == null) return Triple(StepStatus.FAIL, "Photo ${n + 1} for the model failed: $message", null)
            uris += uri
        }
        val yaws = ScanMath.evenYaws(uris.size)
        val set = ScanSet("autotest-${System.currentTimeMillis()}", uris.mapIndexed { i, uri -> ScanShot(uri, yaws[i]) })
        val started = SystemClock.elapsedRealtime()
        return try {
            val model = withTimeout(MODEL_BUILD_TIMEOUT_MS) { scanner.build(set) }
            val took = SystemClock.elapsedRealtime() - started
            // The tester keeps only the outcome, not the model.
            scanner.delete(model)
            Triple(StepStatus.PASS, "Built a ${model.triangles}-triangle model from ${uris.size} photos in $took ms", uris.first())
        } catch (e: ScanBuildException) {
            val took = SystemClock.elapsedRealtime() - started
            if (e.reason == ScanBuildException.Reason.NO_OBJECT_FOUND) {
                Triple(
                    StepStatus.INFO,
                    "The build ran ($took ms) but found no single object in view: ${e.message}. Stand one object in front of the tripod to check a model is made",
                    uris.first(),
                )
            } else {
                Triple(StepStatus.FAIL, "The build failed after $took ms (${e.reason}): ${e.message}", uris.first())
            }
        }
    }

    /**
     * Does what the More wheel does for each of its modes: turns the wheel until the mode is in the
     * slot, checks the slot holds that mode and is on the visible half, then opens it and times
     * how long the camera takes to be ready. Ends back on Photo.
     */
    private suspend fun turnWheel(): Triple<StepStatus, String, String?> {
        val modes = MoreWheel.modes(state.availableModes)
        val count = modes.size + MoreWheel.TOOL_COUNT
        var rotation = 0f
        val problems = mutableListOf<String>()
        val timings = mutableListOf<Pair<String, Long>>()
        for ((index, mode) in modes.withIndex()) {
            val name = AutoTestPlan.modeName(mode)
            rotation = MoreWheel.rotationToFocus(index, count, rotation)
            val inSlot = modes.getOrNull(MoreWheel.focusedIndex(count, rotation))
            if (inSlot != mode || !MoreWheel.isVisible(index, count, rotation)) {
                problems += "$name didn't turn into the slot (found ${inSlot?.let(AutoTestPlan::modeName) ?: "a tool"})"
                continue
            }
            val started = SystemClock.elapsedRealtime()
            try {
                enterMode(mode)
                timings += name to SystemClock.elapsedRealtime() - started
            } catch (e: StepFailure) {
                problems += e.message.orEmpty()
            }
        }
        enterMode(CaptureMode.PHOTO)
        val opened = timings.joinToString { (name, ms) -> "$name ${ms} ms" }
        return if (problems.isEmpty()) {
            Triple(StepStatus.PASS, "Turned to and opened all ${modes.size} modes: $opened", null)
        } else {
            Triple(StepStatus.FAIL, problems.joinToString("; ") + if (opened.isEmpty()) "" else ". Opened: $opened", null)
        }
    }

    /** On a tripod the phone can't turn, so this checks the sweep starts and stops cleanly. */
    private suspend fun sweepPanorama(): Triple<StepStatus, String, String?> {
        vm.eventConsumed()
        vm.onShutter()
        val started = withTimeoutOrNull(SETTING_TIMEOUT_MS * 2) { vm.uiState.first { it.panoramaSweeping || it.event != null } }
            ?: return Triple(StepStatus.FAIL, "The sweep didn't start", null)
        if (!started.panoramaSweeping) {
            val event = started.event
            vm.eventConsumed()
            return Triple(StepStatus.FAIL, "The sweep didn't start: $event (no rotation sensor reading?)", null)
        }
        delay(PANORAMA_HOLD_MS)
        val frames = state.panoramaFrames ?: 0
        vm.onShutter()
        val event = withTimeoutOrNull(SAVE_TIMEOUT_MS) { vm.uiState.first { it.event != null && !it.panoramaSweeping }.event }
        vm.eventConsumed()
        return when (event) {
            is CameraEvent.Saved -> Triple(StepStatus.PASS, "Stitched $frames+ frames and saved", event.uri)
            CameraEvent.PanoramaTooShort -> Triple(StepStatus.INFO, "Started and stopped cleanly ($frames frame). Stitching needs a hand-held sweep", null)
            CameraEvent.CaptureFailed -> Triple(StepStatus.FAIL, "The app said the panorama failed", null)
            null -> Triple(StepStatus.FAIL, "The sweep didn't finish in ${SAVE_TIMEOUT_MS / 1000}s", null)
            else -> Triple(StepStatus.FAIL, "Unexpected result: $event", null)
        }
    }

    /**
     * Portrait's live blur as the viewfinder runs it: how many frames a second it keeps up and how
     * long finding the subject takes. On a tripod there may be nobody in view; that is reported,
     * not failed.
     */
    private suspend fun watchPortrait(): Triple<StepStatus, String, String?> {
        vm.resetPortraitStats()
        delay(PORTRAIT_WATCH_MS)
        val s = vm.portraitStats()
        if (s.frames == 0) return Triple(StepStatus.FAIL, "The live blur didn't run", null)
        val speed = "%.0f fps, %.0f ms a frame".format(java.util.Locale.US, s.fps, s.avgRenderMs)
        val looksPerSecond = s.finds * 1000f / PORTRAIT_WATCH_MS
        val finding = "subject found in ${s.found} of ${s.finds} looks (%.1f a second), %.0f ms each".format(java.util.Locale.US, looksPerSecond, s.avgFindMs)
        return when {
            s.found == 0 -> Triple(StepStatus.INFO, "Nobody in view, so nothing to keep sharp ($speed; ${s.finds} looks, %.0f ms each). Stand in front of the phone for a full check".format(java.util.Locale.US, s.avgFindMs), null)
            s.fps < PORTRAIT_MIN_FPS -> Triple(StepStatus.FAIL, "Too slow to follow a moving subject: $speed; $finding", null)
            s.fps < PORTRAIT_GOOD_FPS -> Triple(StepStatus.INFO, "Works but below ${PORTRAIT_GOOD_FPS.toInt()} fps: $speed; $finding", null)
            else -> Triple(StepStatus.PASS, "Live blur at $speed; $finding", null)
        }
    }

    /**
     * Portrait's moving-subject check, run on this phone's processor: a made-up subject crosses
     * the frame while its masks arrive late, as on a real phone, first on a clean picture and then
     * as a real viewfinder shows it (grain, auto exposure swinging, a shaking hand). Fails if the
     * blur would cut into the subject, as in Raja's sample from Dec 2026, if it would leave a wide
     * sharp patch of background around it (the Dec 2026 regression), or if following is too slow.
     */
    private suspend fun portraitMotion(): Triple<StepStatus, String, String?> {
        val (clean, real) = withContext(kotlinx.coroutines.Dispatchers.Default) {
            PortraitMotionCheck.run() to PortraitMotionCheck.run(noise = 0.03f, shake = 2f, exposure = 0.15f)
        }
        fun describe(r: PortraitMotionCheck.Result) = "%.1f%% of the subject blurred at worst (%.1f%% without following), %.0f%% of the background left sharp around it, %.1f ms a frame, %d of %d frames lost".format(
            java.util.Locale.US, r.croppedTracked * 100, r.croppedStale * 100, r.sharpBackground * 100, r.trackMs, r.lostFrames, r.frames,
        )
        val summary = "clean: ${describe(clean)}; real viewfinder: ${describe(real)}"
        return when {
            listOf(clean, real).any { it.croppedTracked > PORTRAIT_MAX_CROPPED || it.lostFrames > 0 } ->
                Triple(StepStatus.FAIL, "Cut into the moving subject: $summary", null)
            real.sharpBackground > PORTRAIT_MAX_SHARP_BACKGROUND ->
                Triple(StepStatus.FAIL, "Left too much background sharp around the subject: $summary", null)
            maxOf(clean.trackMs, real.trackMs) > PORTRAIT_MAX_TRACK_MS ->
                Triple(StepStatus.FAIL, "Kept the subject sharp but too slowly: $summary", null)
            else -> Triple(StepStatus.PASS, "Moving subject kept sharp: $summary", null)
        }
    }

    /**
     * On a tripod the phone can't walk round the object, so this checks the capture starts, takes and
     * saves the first angle into its own set, and stops cleanly.
     */
    private suspend fun captureObject(): Triple<StepStatus, String, String?> {
        vm.eventConsumed()
        vm.onShutter()
        val started = withTimeoutOrNull(SETTING_TIMEOUT_MS * 2) { vm.uiState.first { it.objectCapturing || it.event != null } }
            ?: return Triple(StepStatus.FAIL, "The object capture didn't start", null)
        if (!started.objectCapturing) {
            val event = started.event
            vm.eventConsumed()
            return Triple(StepStatus.FAIL, "The object capture didn't start: $event (no rotation sensor reading?)", null)
        }
        delay(PANORAMA_HOLD_MS)
        val angles = state.objectGuide?.taken?.size ?: 0
        vm.onShutter()
        val event = withTimeoutOrNull(SAVE_TIMEOUT_MS) { vm.uiState.first { it.event != null && !it.objectCapturing }.event }
        vm.eventConsumed()
        return when (event) {
            is CameraEvent.ObjectCaptured -> Triple(
                StepStatus.PASS,
                "Took $angles angle(s), saved ${event.shots} photo(s) as set ${event.setId} in DCIM/Camoron Objects",
                event.uri,
            )
            CameraEvent.CaptureFailed -> Triple(StepStatus.FAIL, "The app said the object capture failed", null)
            null -> Triple(StepStatus.FAIL, "The object capture didn't finish in ${SAVE_TIMEOUT_MS / 1000}s", null)
            else -> Triple(StepStatus.FAIL, "Unexpected result: $event", null)
        }
    }

    /** Applies [setup]; false when the camera wouldn't take it. */
    private suspend fun apply(setup: StepSetup): Boolean = when (setup) {
        is StepSetup.Flash -> cycleUntil({ it.flash == setup.mode }, vm::cycleFlash)
        is StepSetup.Night -> cycleUntil({ it.night == setup.setting }, vm::cycleNight)
        is StepSetup.Aspect -> cycleUntil({ it.aspectRatio == setup.ratio }, vm::cycleAspectRatio)
        StepSetup.Timer3s -> cycleUntil({ it.timer.seconds == 3 }, vm::cycleTimer)
        is StepSetup.Timelapse -> cycleUntil({ it.timelapseSpeed == setup.speed }, vm::cycleTimelapseSpeed)
        StepSetup.Uhd -> cycleUntil({ it.videoResolution == VideoResolution.UHD }, vm::toggleVideoResolution)
        StepSetup.EnhanceOff -> cycleUntil({ !it.enhance }, vm::toggleEnhance)
        is StepSetup.Look -> {
            vm.setLook(setup.look)
            withTimeoutOrNull(SETTING_TIMEOUT_MS) { vm.uiState.first { it.cameraSettings.look == setup.look } } != null
        }
        is StepSetup.Zoom -> {
            vm.selectZoomPreset(setup.preset)
            withTimeoutOrNull(OPEN_TIMEOUT_MS) {
                vm.uiState.first { it.selectedCamera?.cameraId == setup.preset.cameraId && it.cameraState is CameraState.Previewing }
            } != null
        }
        StepSetup.Macro -> {
            vm.toggleMacro()
            withTimeoutOrNull(OPEN_TIMEOUT_MS) { vm.uiState.first { it.macro } } != null
        }
        is StepSetup.Pro -> {
            vm.selectProPreset(setup.preset)
            withTimeoutOrNull(SETTING_TIMEOUT_MS) { vm.uiState.first { it.proPreset == setup.preset } } != null
        }
        StepSetup.Raw -> {
            vm.setRawEnabled(true)
            delay(SHORT_MS)
            state.rawActive
        }
        is StepSetup.Aperture -> {
            vm.setPortraitAperture(setup.fNumber)
            true
        }
        is StepSetup.Dials -> setDials(setup)
        is StepSetup.DialSweep -> sweepDials(setup)
    }

    /**
     * Sets the Pro dials as the screen's dials do, then checks the sensor really runs at them: the
     * live ISO and shutter must come within a third of a stop. False when the camera ignores them.
     */
    private suspend fun setDials(dials: StepSetup.Dials): Boolean {
        val wanted = ManualSettings(
            iso = dials.iso,
            exposureTimeNs = dials.shutterNs,
            exposureCompensation = dials.evSteps,
            whiteBalance = dials.kelvin?.let { WhiteBalance.Kelvin(it) } ?: WhiteBalance.Auto,
        )
        vm.updateSettings { wanted }
        if (withTimeoutOrNull(SETTING_TIMEOUT_MS) { vm.uiState.first { it.settings == wanted } } == null) return false
        if (dials.iso == null && dials.shutterNs == null) return true
        return withTimeoutOrNull(SETTING_TIMEOUT_MS) {
            vm.uiState.first { s ->
                val live = (s.cameraState as? CameraState.Previewing)?.liveExposure ?: return@first false
                (dials.iso == null || withinThirdStop(live.iso.toDouble(), dials.iso.toDouble())) &&
                    (dials.shutterNs == null || withinThirdStop(live.exposureTimeNs.toDouble(), dials.shutterNs.toDouble()))
            }
        } != null
    }

    /**
     * Turns the ISO then the shutter dial through every click at finger speed (one click a frame),
     * as a fast drag or fling does, then settles on one click: the preview must stay up and the
     * sensor must reach the settled values within the usual time, or the dials would feel laggy.
     */
    private suspend fun sweepDials(sweep: StepSetup.DialSweep): Boolean {
        (sweep.isoStops + sweep.isoStops.reversed()).forEach { iso ->
            vm.updateSettings { it.copy(iso = iso, exposureTimeNs = sweep.settleShutterNs) }
            delay(FRAME_MS)
        }
        (sweep.shutterStops + sweep.shutterStops.reversed()).forEach { ns ->
            vm.updateSettings { it.copy(iso = sweep.settleIso, exposureTimeNs = ns) }
            delay(FRAME_MS)
        }
        if (!awaitPreview(OPEN_TIMEOUT_MS)) throw StepFailure("The preview stopped while the dials were turned: ${state.cameraState}")
        val settled = SystemClock.elapsedRealtime()
        val ok = setDials(StepSetup.Dials(iso = sweep.settleIso, shutterNs = sweep.settleShutterNs))
        DiagnosticLog.info("autotest", "dial sweep settled in ${SystemClock.elapsedRealtime() - settled} ms")
        if (!ok) throw StepFailure("After the sweep the camera didn't settle on ISO ${sweep.settleIso} in ${SETTING_TIMEOUT_MS / 1000}s")
        return true
    }

    private fun withinThirdStop(actual: Double, wanted: Double): Boolean =
        actual > 0 && wanted > 0 && kotlin.math.abs(kotlin.math.log2(actual / wanted)) <= THIRD_STOP

    private suspend fun undo(setup: StepSetup) {
        when (setup) {
            is StepSetup.Flash, is StepSetup.Night, is StepSetup.Aspect, StepSetup.Timer3s, is StepSetup.Timelapse,
            StepSetup.Uhd, StepSetup.EnhanceOff, is StepSetup.Look -> restoreSettings()
            is StepSetup.Zoom -> {
                state.zoomPresets.firstOrNull { it.label == 1f }?.let { vm.selectZoomPreset(it) }
                delay(SHORT_MS)
            }
            StepSetup.Macro -> if (state.macro) vm.toggleMacro()
            is StepSetup.Pro -> {
                vm.selectProPreset(ProPreset.AUTO)
                vm.updateSettings { ManualSettings.AUTO }
            }
            StepSetup.Raw -> vm.setRawEnabled(false)
            is StepSetup.Dials, is StepSetup.DialSweep -> vm.updateSettings { ManualSettings.AUTO }
            is StepSetup.Aperture -> vm.setPortraitAperture(PhotoAdjustments.DEFAULT_APERTURE)
        }
        awaitPreview(OPEN_TIMEOUT_MS)
    }

    /** Puts the camera options back as they were before the test. */
    private suspend fun restoreSettings() {
        val start = initialSettings
        cycleUntil({ it.flash == start.flash }, vm::cycleFlash)
        cycleUntil({ it.night == start.night }, vm::cycleNight)
        cycleUntil({ it.aspectRatio == start.aspectRatio }, vm::cycleAspectRatio)
        cycleUntil({ it.timer == start.timer }, vm::cycleTimer)
        cycleUntil({ it.timelapseSpeed == start.timelapseSpeed }, vm::cycleTimelapseSpeed)
        cycleUntil({ it.videoResolution == start.videoResolution }, vm::toggleVideoResolution)
        cycleUntil({ it.enhance == start.enhance }, vm::toggleEnhance)
        if (state.cameraSettings.look != start.look) vm.setLook(start.look)
    }

    private suspend fun restore() {
        recover()
        if (state.macro) vm.toggleMacro()
        vm.setRawEnabled(false)
        vm.setMode(CaptureMode.PHOTO)
        awaitPreview(OPEN_TIMEOUT_MS)
        restoreSettings()
        if (state.selectedCamera?.lensFacing == LensFacing.FRONT) vm.switchCamera()
        awaitPreview(OPEN_TIMEOUT_MS)
    }

    /**
     * Presses a cycling button (flash, timer and so on) until [wanted] holds, waiting for each
     * press to land, as each one is saved in the background.
     */
    private suspend fun cycleUntil(wanted: (CameraSettings) -> Boolean, press: () -> Unit): Boolean {
        repeat(MAX_CYCLES) {
            if (wanted(state.cameraSettings)) return true
            val before = state.cameraSettings
            press()
            withTimeoutOrNull(SETTING_TIMEOUT_MS) { vm.uiState.first { it.cameraSettings != before } } ?: return false
            delay(SHORT_MS)
        }
        return wanted(state.cameraSettings)
    }

    /** Leaves no recording, sweep or countdown running after a failed step. */
    private suspend fun recover() {
        if (state.recording) {
            vm.onShutter()
            withTimeoutOrNull(SAVE_TIMEOUT_MS) { vm.uiState.first { !it.recording && !it.isCapturing } }
        }
        if (state.panoramaSweeping) {
            vm.onShutter()
            withTimeoutOrNull(SAVE_TIMEOUT_MS) { vm.uiState.first { !it.panoramaSweeping } }
        }
        if (state.objectCapturing) {
            vm.onShutter()
            withTimeoutOrNull(SAVE_TIMEOUT_MS) { vm.uiState.first { !it.objectCapturing } }
        }
        if (state.countdown != null) vm.onShutter()
        vm.eventConsumed()
    }

    private fun describeCamera(): String {
        val s = state
        return buildString {
            append("camera ${s.selectedCamera?.cameraId}")
            append(", zoom %.2fx".format(java.util.Locale.US, s.displayZoom))
            s.previewSize?.let { append(", preview ${it.width}x${it.height}") }
            s.activeExtension?.let { append(", maker mode $it") }
            if (s.macro) append(", macro")
            if (s.nightActive) append(", night")
            if (s.burstFrames > 0) append(", ${s.burstFrames}-frame merge")
            if (s.detailFrames > 0) append(", ${s.detailFrames} RAW frames")
            if (s.rawActive) append(", RAW")
            if (s.highResActive) append(", full sensor")
            if (s.mode == CaptureMode.DUAL) append(if (s.dualOpen) ", second camera open" else ", second camera not open")
            s.videoSpec?.let { append(", video ${it.kind} ${s.cameraSettings.videoResolution}") }
            (s.cameraState as? CameraState.Previewing)?.liveExposure?.let {
                append(", ISO ${it.iso}, ${it.exposureTimeNs / 1000} µs")
            }
        }
    }

    private fun describeState(): String = "camera ${state.cameraState::class.simpleName}, capturing ${state.isCapturing}, " +
        "saving ${state.photosSaving}, recording ${state.recording}"

    private fun record(result: StepResult) {
        run.add(result)
        done++
        when (result.status) {
            StepStatus.PASS, StepStatus.INFO -> passed++
            StepStatus.FAIL -> failed++
            StepStatus.SKIPPED -> Unit
        }
        report(if (result.status == StepStatus.FAIL) "Failed: ${result.title}" else result.title)
    }

    private fun report(current: String) = onProgress(AutoTestProgress(done, total.coerceAtLeast(done), current, passed, failed))

    private fun stepBudget(step: TestStep): Long = when (step.action) {
        TestAction.VIDEO -> step.recordSeconds * 1000L + 2 * SAVE_TIMEOUT_MS + 2 * OPEN_TIMEOUT_MS
        TestAction.PANORAMA, TestAction.OBJECT -> PANORAMA_HOLD_MS + SAVE_TIMEOUT_MS + 2 * OPEN_TIMEOUT_MS
        TestAction.PHOTO -> photoTimeout(step) + SAVE_TIMEOUT_MS + 3 * OPEN_TIMEOUT_MS
        TestAction.MODEL_3D -> AutoTestPlan.MODEL_SHOTS * (photoTimeout(step) + OPEN_TIMEOUT_MS) + MODEL_BUILD_TIMEOUT_MS + SAVE_TIMEOUT_MS
        TestAction.MODE_WHEEL -> (CaptureMode.entries.size + 2) * (OPEN_TIMEOUT_MS + SETTING_TIMEOUT_MS)
        TestAction.PORTRAIT_LIVE -> PORTRAIT_WATCH_MS + 2 * OPEN_TIMEOUT_MS
        TestAction.PORTRAIT_MOTION -> PORTRAIT_MOTION_BUDGET_MS + 2 * OPEN_TIMEOUT_MS
    }

    private fun photoTimeout(step: TestStep): Long = when {
        step.mode == CaptureMode.DETAIL || step.mode == CaptureMode.HIGHRES -> 120_000
        step.setup is StepSetup.Night || step.setup == StepSetup.Raw || (step.setup as? StepSetup.Pro)?.preset == ProPreset.NIGHT -> 90_000
        step.setup == StepSetup.Timer3s -> 50_000
        else -> 45_000
    }

    private companion object {
        const val OPEN_TIMEOUT_MS = 15_000L
        const val SETTING_TIMEOUT_MS = 3_000L
        const val SAVE_TIMEOUT_MS = 60_000L
        const val SETTLE_MS = 1_500L
        const val SHORT_MS = 400L
        const val FRAME_MS = 16L
        const val THIRD_STOP = 0.34
        const val PANORAMA_HOLD_MS = 3_000L
        const val PORTRAIT_WATCH_MS = 4_000L
        const val PORTRAIT_MOTION_BUDGET_MS = 30_000L
        /** Below this the blur visibly trails a moving subject. */
        const val PORTRAIT_MIN_FPS = 12f
        const val PORTRAIT_GOOD_FPS = 20f
        const val PORTRAIT_MAX_CROPPED = 0.02f
        /** Share of the background a moving subject may leave sharp around it on a real viewfinder. */
        const val PORTRAIT_MAX_SHARP_BACKGROUND = 0.12f
        const val PORTRAIT_MAX_TRACK_MS = 12f
        const val MAX_CYCLES = 5
        const val ESTIMATED_STEPS_PER_SIDE = 20
        const val MODEL_BUILD_TIMEOUT_MS = 180_000L
        const val SCAN3D_NAME = "3D Scanner"
    }
}
