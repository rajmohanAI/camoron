package com.camoron.app.autotest

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class StepStatus { PASS, FAIL, INFO, SKIPPED }

@Serializable
data class StepResult(
    val id: String,
    val title: String,
    val facing: String,
    val mode: String,
    val status: StepStatus,
    val message: String = "",
    val durationMs: Long = 0,
    /** The saved photo or video, as the gallery knows it. */
    val uri: String? = null,
    /** What the camera was doing when the shot was taken: camera id, zoom, maker mode and so on. */
    val camera: String = "",
    /** The saved file: size, resolution, length, EXIF. Filled in when the report is made. */
    val media: String = "",
    /** Problems the app logged during this step. */
    val problems: List<String> = emptyList(),
)

@Serializable
data class SideSummary(
    val facing: String,
    val cameraId: String,
    val available: List<String>,
    val hidden: List<String>,
    val zoomButtons: List<String>,
    /** Camoron's own reading of this camera (CameraCapabilities). */
    val capabilities: String,
)

/**
 * Where a test run's results go as it runs: one folder per run, written step by step, so a run
 * the app crashed out of can still be reported on the next launch.
 */
class AutoTestRun(val dir: File) {
    val id: String get() = dir.name
    private val resultsFile = File(dir, "results.jsonl")
    private val sidesFile = File(dir, "sides.jsonl")
    private val finishedFile = File(dir, "finished")
    val crashFile = File(dir, "crash.txt")
    val logFile = File(dir, "camoron-log.txt")
    val deviceFile = File(dir, "device.txt")
    val currentStepFile = File(dir, "current-step.txt")

    fun add(result: StepResult) = resultsFile.appendText(json.encodeToString(result) + "\n")

    fun addSide(side: SideSummary) = sidesFile.appendText(json.encodeToString(side) + "\n")

    fun results(): List<StepResult> = readLines(resultsFile) { json.decodeFromString<StepResult>(it) }

    fun sides(): List<SideSummary> = readLines(sidesFile) { json.decodeFromString<SideSummary>(it) }

    fun startStep(title: String) = currentStepFile.writeText(title)

    val currentStep: String? get() = currentStepFile.takeIf { it.exists() }?.readText()

    fun finish(stoppedEarly: Boolean) {
        finishedFile.writeText(if (stoppedEarly) "stopped" else "done")
        currentStepFile.delete()
    }

    val finished: Boolean get() = finishedFile.exists()

    val stoppedEarly: Boolean get() = finishedFile.takeIf { it.exists() }?.readText() == "stopped"

    private fun <T> readLines(file: File, parse: (String) -> T): List<T> =
        if (!file.exists()) emptyList() else file.readLines().filter { it.isNotBlank() }.mapNotNull { runCatching { parse(it) }.getOrNull() }

    companion object {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

object AutoTestStore {
    private const val KEEP_RUNS = 5

    /** The run in progress, for the crash handler. */
    @Volatile
    var current: AutoTestRun? = null

    private fun root(context: Context) = File(context.filesDir, "autotest").apply { mkdirs() }

    fun newRun(context: Context): AutoTestRun {
        val name = "run-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val dir = File(root(context), name).apply { mkdirs() }
        // Older runs are only kept for sharing; the newest few are enough.
        root(context).listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.drop(KEEP_RUNS)?.forEach { it.deleteRecursively() }
        return AutoTestRun(dir).also { current = it }
    }

    /** The newest run, finished or not. */
    fun latest(context: Context): AutoTestRun? =
        root(context).listFiles()?.filter { it.isDirectory && it.name.startsWith("run-") }?.maxByOrNull { it.name }?.let(::AutoTestRun)

    /**
     * Saves a crash in the run in progress before Android closes the app, so the next launch can
     * report it.
     */
    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                current?.let { run ->
                    val step = run.currentStep ?: "unknown step"
                    run.crashFile.writeText("Crashed during: $step\nThread: ${thread.name}\n\n${error.stackTraceToString()}")
                    run.logFile.writeText(com.camoron.core.common.DiagnosticLog.report())
                }
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
