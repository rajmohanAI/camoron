package com.camoron.app.autotest

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camoron.app.MainActivity
import com.camoron.core.common.DiagnosticLog
import com.camoron.core.designsystem.CamoronTheme
import com.camoron.feature.camera.CameraScreen
import com.camoron.feature.camera.CameraViewModel
import com.camoron.domain.repository.ObjectScanner
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Camoron Tester's own start screen. Opened with the phone on a tripod, it counts down, then
 * runs the real camera screen through every mode the phone offers, and ends on a report to share.
 */
@AndroidEntryPoint
class AutoTestActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AutoTestStore.installCrashHandler()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        // The phone sits untouched on the tripod for the whole run.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            CamoronTheme {
                Box(Modifier.fillMaxSize().background(Color.Black)) { AutoTestApp() }
            }
        }
    }
}

/** What the tester takes from the app's own wiring, outside the camera screen. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AutoTestEntryPoint {
    fun objectScanner(): ObjectScanner
}

private sealed interface Phase {
    data object Start : Phase
    data class Running(val run: AutoTestRun) : Phase
    data class Report(val run: AutoTestRun) : Phase
}

private fun testPermissions(): Array<String> = buildList {
    add(Manifest.permission.CAMERA)
    add(Manifest.permission.RECORD_AUDIO)
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
}.toTypedArray()

private fun hasCamera(context: Context) =
    context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
        (Build.VERSION.SDK_INT > Build.VERSION_CODES.P || context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED)

@Composable
private fun AutoTestApp() {
    val context = LocalContext.current
    var phase by remember { mutableStateOf<Phase>(Phase.Start) }
    when (val p = phase) {
        Phase.Start -> StartScreen(
            onStart = {
                val run = AutoTestStore.newRun(context)
                run.deviceFile.writeText(AutoTestReport.deviceInfo(context))
                phase = Phase.Running(run)
            },
            onOpenReport = { phase = Phase.Report(it) },
        )
        is Phase.Running -> {
            var stopped by remember { mutableStateOf(false) }
            BackHandler { stopped = true }
            CameraScreen(
                onOpenSettings = {},
                autoTest = { vm ->
                    AutoTestOverlay(
                        vm = vm,
                        run = p.run,
                        stopRequested = stopped,
                        onStop = { stopped = true },
                        onFinished = { phase = Phase.Report(p.run) },
                    )
                },
            )
        }
        is Phase.Report -> ReportScreen(p.run, onAgain = { phase = Phase.Start })
    }
}

@Composable
private fun StartScreen(onStart: () -> Unit, onOpenReport: (AutoTestRun) -> Unit) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(hasCamera(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted = hasCamera(context) }
    val previous = remember { AutoTestStore.latest(context) }
    // A run that didn't finish means the app crashed or was closed during it: don't start again
    // on its own, so its report can be shared first.
    val unfinished = previous != null && !previous.finished
    var countdown by remember { mutableIntStateOf(if (unfinished) -1 else START_COUNTDOWN) }
    LaunchedEffect(Unit) { if (!granted) ask.launch(testPermissions()) }
    LaunchedEffect(granted, countdown > 0) {
        if (!granted || countdown <= 0) return@LaunchedEffect
        while (countdown > 0) {
            delay(1_000)
            countdown--
        }
        if (countdown == 0) onStart()
    }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Camoron auto test", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}", color = Color(0xFF9FB3B8))
        Text(
            "Put the phone on a tripod facing a well-lit scene with a person or an object about 1 to 2 metres away. " +
                "The test then takes photos and videos in every mode this phone offers, on the back and front cameras, " +
                "and makes a report with the pictures for you to share. It takes about 10 to 15 minutes. Keep the phone plugged in if you can.",
            color = Color(0xFFDDE7E9),
        )
        if (unfinished) {
            Text(
                "The last test didn't finish" + (previous?.currentStep?.let { " (it stopped at: $it)" } ?: "") + ". Please share its report first.",
                color = Color(0xFFFFD166),
            )
            Button(onClick = { previous?.let(onOpenReport) }) { Text("See the unfinished test's report") }
        }
        Spacer(Modifier.height(8.dp))
        when {
            !granted -> Button(onClick = { ask.launch(testPermissions()) }) { Text("Allow camera, microphone and location") }
            countdown > 0 -> {
                Text("Starting in $countdown s", color = Color(0xFF4FD1A5), fontSize = 34.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { countdown = -1; onStart() }) { Text("Start now") }
                    OutlinedButton(onClick = { countdown = -1 }) { Text("Wait") }
                }
            }
            else -> Button(onClick = onStart) { Text("Start the test") }
        }
        if (!unfinished && previous != null) {
            TextButton(onClick = { onOpenReport(previous) }) { Text("Last test's report (${previous.id.removePrefix("run-")})") }
        }
        TextButton(onClick = { context.startActivity(Intent(context, MainActivity::class.java)) }) { Text("Open Camoron normally") }
    }
}

/** Runs the test on the camera screen's view model and shows how far it has got. */
@Composable
private fun BoxScope.AutoTestOverlay(
    vm: CameraViewModel,
    run: AutoTestRun,
    stopRequested: Boolean,
    onStop: () -> Unit,
    onFinished: () -> Unit,
) {
    val context = LocalContext.current
    var progress by remember { mutableStateOf(AutoTestProgress(0, 1, "Starting", 0, 0)) }
    var job by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(Unit) {
        job = coroutineContext[Job]
        DiagnosticLog.info("AutoTest", "Test ${run.id} started")
        var early = false
        try {
            val scanner = EntryPointAccessors.fromApplication(context.applicationContext, AutoTestEntryPoint::class.java).objectScanner()
            AutoTestRunner(vm, run, onProgress = { progress = it }, scanner = scanner).run()
        } catch (e: CancellationException) {
            early = true
        } catch (e: Exception) {
            early = true
            run.add(StepResult("runner-error", "Test runner", "-", "-", StepStatus.FAIL, "${e.javaClass.simpleName}: ${e.message}"))
        }
        withContext(NonCancellable) {
            run.deviceFile.appendText("\nAt the end:\n" + AutoTestReport.conditions(context))
            run.logFile.writeText(DiagnosticLog.report())
            run.finish(stoppedEarly = early)
            AutoTestStore.current = null
        }
        onFinished()
    }
    LaunchedEffect(stopRequested, job) { if (stopRequested) job?.cancel() }
    Column(
        Modifier
            .align(Alignment.TopCenter)
            .safeDrawingPadding()
            .padding(top = 64.dp, start = 12.dp, end = 12.dp)
            .fillMaxWidth()
            .background(Color(0xCC0B1113), RoundedCornerShape(16.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("AUTO TEST  ${progress.done}/${progress.total}", color = Color(0xFF4FD1A5), fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text("✓ ${progress.passed}   ✗ ${progress.failed}", color = Color.White, fontSize = 13.sp)
            TextButton(onClick = onStop) { Text(if (stopRequested) "Stopping…" else "Stop", color = Color(0xFFFF8A80)) }
        }
        LinearProgressIndicator(progress = { progress.done.toFloat() / progress.total.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth())
        Text(progress.current, color = Color.White, fontSize = 14.sp)
    }
}

@Composable
private fun ReportScreen(run: AutoTestRun, onAgain: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val results = remember(run) { run.results() }
    var busy by remember { mutableStateOf<String?>(null) }
    fun share(full: Boolean) {
        busy = if (full) "Packing the photos and videos…" else "Packing the report…"
        scope.launch {
            val zip = runCatching { withContext(Dispatchers.IO) { AutoTestReport.buildZip(context, run, full) } }
            busy = null
            zip.onSuccess { context.startActivity(AutoTestReport.shareIntent(context, it)) }
                .onFailure { Toast.makeText(context, "Couldn't make the report: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }
    val passed = results.count { it.status == StepStatus.PASS || it.status == StepStatus.INFO }
    val failed = results.count { it.status == StepStatus.FAIL }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Test report", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        val headline = when {
            run.crashFile.exists() -> "The app crashed during the test."
            !run.finished -> "The test didn't finish."
            run.stoppedEarly -> "The test was stopped early."
            else -> "The test is done."
        }
        Text("$headline $passed passed, $failed failed, ${results.size} steps.", color = Color(0xFFDDE7E9))
        if (busy != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.height(24.dp))
                Text(busy.orEmpty(), color = Color.White)
            }
        } else {
            Button(onClick = { share(false) }, modifier = Modifier.fillMaxWidth()) { Text("Share report (small photos)") }
            OutlinedButton(onClick = { share(true) }, modifier = Modifier.fillMaxWidth()) { Text("Share full report (original photos and videos)") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onAgain) { Text("Run again") }
            TextButton(onClick = { context.startActivity(Intent(context, MainActivity::class.java)) }) { Text("Open Camoron") }
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(results) { r ->
                val colour = when (r.status) {
                    StepStatus.PASS -> Color(0xFF4FD1A5)
                    StepStatus.FAIL -> Color(0xFFFF6B6B)
                    StepStatus.INFO -> Color(0xFFFFD166)
                    StepStatus.SKIPPED -> Color(0xFF9AA5A8)
                }
                Column(Modifier.fillMaxWidth().background(Color(0xFF141C1F), RoundedCornerShape(10.dp)).padding(10.dp)) {
                    Text("${r.status} · ${r.facing.lowercase()} · ${r.title}", color = colour, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    if (r.message.isNotEmpty()) Text(r.message, color = Color(0xFFB5C2C5), fontSize = 12.sp)
                }
            }
        }
    }
}

private const val START_COUNTDOWN = 15
