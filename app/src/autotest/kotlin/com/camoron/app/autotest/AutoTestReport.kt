package com.camoron.app.autotest

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Range
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.camoron.core.common.DiagnosticLog
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Turns a test run into a zip to share: a report page (report.html) with every photo, a plain
 * text summary, the app's log, the phone's camera details, and the photos and videos themselves.
 */
object AutoTestReport {

    private const val SMALL_EDGE = 1600

    /** The phone, Android, memory, battery and heat, as the report's header. */
    fun deviceInfo(context: Context): String = buildString {
        val pm = context.packageManager
        val version = runCatching { pm.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        appendLine("App: ${context.packageName} $version")
        appendLine("Phone: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}, ${Build.PRODUCT})")
        appendLine("Hardware: ${Build.HARDWARE}, board ${Build.BOARD}" + if (Build.VERSION.SDK_INT >= 31) ", SoC ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else "")
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), security patch ${Build.VERSION.SECURITY_PATCH}, build ${Build.DISPLAY}")
        val memory = ActivityManager.MemoryInfo().also { (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        appendLine("Memory: %.1f GB total, %.1f GB free".format(Locale.US, memory.totalMem / 1e9, memory.availMem / 1e9))
        val metrics = context.resources.displayMetrics
        appendLine("Screen: ${metrics.widthPixels}x${metrics.heightPixels} at ${metrics.densityDpi} dpi")
        append(conditions(context))
    }

    /** Battery and heat, which explain slow or failed captures late in a run. */
    fun conditions(context: Context): String = buildString {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (battery != null) {
            val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val temperature = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
            val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            appendLine("Battery: ${level * 100 / scale.coerceAtLeast(1)} percent, ${"%.1f".format(Locale.US, temperature)} °C, ${if (plugged) "charging" else "on battery"}")
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val status = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            val name = listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown").getOrElse(status) { "$status" }
            appendLine("Heat (thermal status): $name")
        }
    }

    /** Everything Android says about each camera, read straight from Camera2. */
    fun cameraDetails(context: Context): String = buildString {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
        appendLine("Cameras Android lists: ${ids.joinToString()}")
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { appendLine("Front+back together: ${manager.concurrentCameraIds.joinToString { it.joinToString("+") }}") }
        }
        appendLine()
        for (id in ids) {
            runCatching { describeCamera(this, manager, id) }.onFailure { appendLine("Camera $id: couldn't read (${it.message})\n") }
        }
    }

    private fun describeCamera(out: StringBuilder, manager: CameraManager, id: String) = with(out) {
        val c = manager.getCameraCharacteristics(id)
        val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
            CameraMetadata.LENS_FACING_BACK -> "back"
            CameraMetadata.LENS_FACING_FRONT -> "front"
            else -> "external"
        }
        val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "?"
        }
        appendLine("Camera $id ($facing), hardware level $level")
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.map(::capabilityName).orEmpty()
        appendLine("  Capabilities: ${caps.joinToString()}")
        if (Build.VERSION.SDK_INT >= 28) appendLine("  Physical cameras: ${c.physicalCameraIds.joinToString().ifEmpty { "-" }}")
        appendLine("  Pixel array: ${c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)}, active ${c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)}")
        if (Build.VERSION.SDK_INT >= 31) {
            c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.let { appendLine("  Full-resolution pixel array: $it") }
        }
        appendLine("  Sensor size: ${c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)} mm")
        appendLine("  Focal lengths: ${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString()} mm, apertures f/${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString(", f/")}")
        appendLine("  Min focus distance: ${c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)} dioptres")
        appendLine("  OIS: ${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.joinToString()}, video stabilisation: ${c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.joinToString()}")
        appendLine("  Flash: ${c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)}")
        appendLine("  ISO: ${c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)}, exposure ns: ${c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)}")
        appendLine("  Exposure compensation: ${c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)} x ${c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)}")
        appendLine("  AF modes: ${c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.joinToString()}, AWB modes: ${c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.joinToString()}")
        if (Build.VERSION.SDK_INT >= 30) appendLine("  Zoom ratio: ${c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)}")
        appendLine("  Max digital zoom: ${c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)}")
        appendLine("  Noise reduction modes: ${c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.joinToString()}")
        c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.let { map ->
            fun sizes(format: Int) = runCatching { map.getOutputSizes(format)?.sortedByDescending { it.width.toLong() * it.height }?.take(6)?.joinToString() }.getOrNull() ?: "-"
            appendLine("  JPEG sizes: ${sizes(ImageFormat.JPEG)}")
            appendLine("  RAW sizes: ${sizes(ImageFormat.RAW_SENSOR)}")
            appendLine("  YUV sizes: ${sizes(ImageFormat.YUV_420_888)}")
            appendLine("  Video sizes: ${runCatching { map.getOutputSizes(android.media.MediaRecorder::class.java)?.sortedByDescending { it.width.toLong() * it.height }?.take(6)?.joinToString() }.getOrNull()}")
            val highSpeed = runCatching { map.highSpeedVideoSizes.joinToString { size -> "$size@" + map.getHighSpeedVideoFpsRangesFor(size).joinToString("/") { r: Range<Int> -> "${r.upper}" } } }.getOrNull()
            appendLine("  High-speed video: ${highSpeed?.ifEmpty { "-" } ?: "-"}")
        }
        appendLine("  AE fps ranges: ${c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString()}")
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching {
                val extensions = manager.getCameraExtensionCharacteristics(id).supportedExtensions.map(::extensionName)
                appendLine("  Maker modes (extensions): ${extensions.joinToString().ifEmpty { "-" }}")
            }
        }
        appendLine()
    }

    private fun capabilityName(value: Int): String = when (value) {
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "HIGH_SPEED_VIDEO"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "SYSTEM_CAMERA"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING -> "OFFLINE_PROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING -> "REMOSAIC_REPROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT -> "10_BIT"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE -> "STREAM_USE_CASE"
        else -> "#$value"
    }

    private fun extensionName(value: Int): String = when (value) {
        0 -> "AUTO"
        1 -> "FACE_RETOUCH"
        2 -> "BOKEH"
        3 -> "HDR"
        4 -> "NIGHT"
        else -> "#$value"
    }

    /** What the saved photo or video turned out to be: size, resolution, length, and the photo's EXIF. */
    fun mediaInfo(context: Context, uri: String): String = runCatching {
        val parsed = Uri.parse(uri)
        val resolver = context.contentResolver
        val type = resolver.getType(parsed).orEmpty()
        val parts = mutableListOf<String>()
        resolver.query(parsed, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                parts += c.getString(0) ?: "?"
                parts += "%.1f MB".format(Locale.US, c.getLong(1) / 1e6)
            }
        }
        if (type.startsWith("video")) {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(context, parsed)
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                val bitrate = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0
                val fps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                val audio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                parts += "${w}x$h"
                parts += "%.1f s".format(Locale.US, ms / 1000.0)
                parts += "rotation $rotation"
                parts += "%.1f Mbit/s".format(Locale.US, bitrate / 1e6)
                if (fps != null) parts += "capture fps $fps"
                val frames = if (Build.VERSION.SDK_INT >= 28) r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() else null
                if (frames != null && ms > 0) parts += "%.1f fps".format(Locale.US, frames * 1000.0 / ms)
                parts += if (audio == "yes") "with sound" else "silent"
            } finally {
                r.release()
            }
        } else {
            resolver.openInputStream(parsed)?.use { input ->
                val exif = ExifInterface(input)
                val w = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                val h = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                if (w > 0) parts += "${w}x$h (%.1f MP)".format(Locale.US, w.toLong() * h / 1e6)
                exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.let { parts += "ISO $it" }
                exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.toDoubleOrNull()?.let { parts += if (it < 1) "1/${(1 / it).toInt()} s" else "$it s" }
                exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)?.let { parts += "${it} mm (35mm)" }
                exif.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { parts += "f/$it" }
                exif.getAttribute(ExifInterface.TAG_FLASH)?.toIntOrNull()?.let { parts += if (it and 1 == 1) "flash fired" else "no flash" }
                if (exif.latLong != null) parts += "has location"
                exif.getAttribute(ExifInterface.TAG_MODEL)?.let { parts += "EXIF model $it" }
            }
            if (type.isNotEmpty()) parts += type
        }
        parts.joinToString(", ")
    }.getOrElse { "Couldn't read the file: ${it.message}" }

    /**
     * Writes the report into the run's folder and zips it for sharing. [full] adds the original
     * photos and videos; otherwise photos are shrunk and videos are shown by one frame, so the
     * zip stays small enough for chat apps.
     */
    fun buildZip(context: Context, run: AutoTestRun, full: Boolean): File {
        if (!run.logFile.exists() || !run.finished) run.logFile.writeText(DiagnosticLog.report())
        val results = run.results().map { r -> if (r.uri != null && r.media.isEmpty()) r.copy(media = mediaInfo(context, r.uri)) else r }
        val sides = run.sides()
        val device = if (run.deviceFile.exists()) run.deviceFile.readText() else deviceInfo(context)
        val cameras = cameraDetails(context)
        val shareDir = File(context.cacheDir, "autotest-share").apply { deleteRecursively(); mkdirs() }
        val model = "${Build.MANUFACTURER}-${Build.MODEL}".replace(Regex("[^A-Za-z0-9-]+"), "_")
        val zip = File(shareDir, "camoron-test-$model-${run.id.removePrefix("run-")}${if (full) "-full" else ""}.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            fun text(name: String, body: String) {
                out.putNextEntry(ZipEntry(name))
                out.write(body.toByteArray())
                out.closeEntry()
            }
            val mediaNames = mutableMapOf<String, String>()
            for (r in results) {
                val uri = r.uri ?: continue
                val name = runCatching { addMedia(context, out, r.id, Uri.parse(uri), full) }.getOrNull()
                if (name != null) mediaNames[r.id] = name
            }
            text("report.html", html(run, results, sides, device, mediaNames))
            text("report.txt", plain(run, results, sides, device))
            text("results.json", AutoTestRun.json.encodeToString(kotlinx.serialization.builtins.ListSerializer(StepResult.serializer()), results))
            text("cameras.txt", cameras)
            text("camoron-log.txt", run.logFile.takeIf { it.exists() }?.readText().orEmpty())
            if (run.crashFile.exists()) text("crash.txt", run.crashFile.readText())
        }
        return zip
    }

    /** Adds one photo or video to the zip under media/; returns its name there. */
    private fun addMedia(context: Context, out: ZipOutputStream, id: String, uri: Uri, full: Boolean): String? {
        val resolver = context.contentResolver
        val type = resolver.getType(uri).orEmpty()
        val video = type.startsWith("video")
        if (full) {
            val ext = when {
                video -> "mp4"
                type.contains("dng") -> "dng"
                type.contains("heic") || type.contains("heif") -> "heic"
                else -> "jpg"
            }
            val name = "media/$id.$ext"
            resolver.openInputStream(uri)?.use { input -> putStream(out, name, input) } ?: return null
            if (!video) return name
            // Also a still from the video, for the report page.
            frameOf(context, uri)?.let { putBitmap(out, "media/$id-frame.jpg", it) }
            return name
        }
        val bitmap = if (video) frameOf(context, uri) else shrink(context, uri) ?: return null
        val name = if (video) "media/$id-frame.jpg" else "media/$id.jpg"
        putBitmap(out, name, bitmap ?: return null)
        return name
    }

    private fun putStream(out: ZipOutputStream, name: String, input: InputStream) {
        out.putNextEntry(ZipEntry(name))
        input.copyTo(out)
        out.closeEntry()
    }

    private fun putBitmap(out: ZipOutputStream, name: String, bitmap: Bitmap) {
        out.putNextEntry(ZipEntry(name))
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        out.closeEntry()
        bitmap.recycle()
    }

    private fun frameOf(context: Context, uri: Uri): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val frame = r.getFrameAtTime(ms * 500, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            scaleDown(frame)
        } catch (e: Exception) {
            null
        } finally {
            r.release()
        }
    }

    /** The photo at most [SMALL_EDGE] pixels on its long side, the right way up. */
    private fun shrink(context: Context, uri: Uri): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null
        var sample = 1
        while (longest / (sample * 2) >= SMALL_EDGE) sample *= 2
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return null
        val orientation = resolver.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
        val upright = if (orientation == 0) decoded else {
            val matrix = android.graphics.Matrix().apply { postRotate(orientation.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also { if (it !== decoded) decoded.recycle() }
        }
        return scaleDown(upright)
    }

    private fun scaleDown(bitmap: Bitmap): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= SMALL_EDGE) return bitmap
        val scale = SMALL_EDGE.toFloat() / longest
        val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    fun shareIntent(context: Context, zip: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.autotest.files", zip)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Camoron test report: ${Build.MANUFACTURER} ${Build.MODEL}")
            putExtra(Intent.EXTRA_TEXT, "Camoron auto test report from ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}).")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share the test report")
    }

    private fun counts(results: List<StepResult>) =
        StepStatus.entries.associateWith { s -> results.count { it.status == s } }

    private fun plain(run: AutoTestRun, results: List<StepResult>, sides: List<SideSummary>, device: String): String = buildString {
        val c = counts(results)
        appendLine("CAMORON AUTO TEST REPORT  (${run.id})")
        appendLine(status(run))
        appendLine("Passed ${c[StepStatus.PASS]}, failed ${c[StepStatus.FAIL]}, notes ${c[StepStatus.INFO]}, skipped ${c[StepStatus.SKIPPED]}")
        appendLine()
        appendLine(device.trim())
        appendLine()
        for (side in sides) {
            appendLine("${side.facing} camera ${side.cameraId}")
            appendLine("  Modes offered: ${side.available.joinToString()}")
            appendLine("  Modes hidden on this phone: ${side.hidden.joinToString().ifEmpty { "none" }}")
            appendLine("  Zoom buttons: ${side.zoomButtons.joinToString().ifEmpty { "none" }}")
        }
        appendLine()
        for (r in results) {
            appendLine("[${r.status}] ${r.facing.lowercase()} | ${r.title} | ${r.durationMs} ms")
            if (r.message.isNotEmpty()) appendLine("    ${r.message}")
            if (r.camera.isNotEmpty()) appendLine("    Camera: ${r.camera}")
            if (r.media.isNotEmpty()) appendLine("    File: ${r.media}")
            r.problems.forEach { appendLine("    Log: $it") }
        }
        if (run.crashFile.exists()) {
            appendLine()
            appendLine("CRASH")
            appendLine(run.crashFile.readText())
        }
    }

    private fun status(run: AutoTestRun): String = when {
        run.crashFile.exists() -> "The app crashed during the test (see crash.txt)."
        !run.finished -> "The test didn't finish (the app was closed during it). Last step: ${run.currentStep ?: "unknown"}"
        run.stoppedEarly -> "The test was stopped early."
        else -> "The test ran to the end."
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun html(run: AutoTestRun, results: List<StepResult>, sides: List<SideSummary>, device: String, media: Map<String, String>): String = buildString {
        val c = counts(results)
        val made = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US).format(Date())
        append(
            """
            <!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Camoron test: ${esc(Build.MANUFACTURER)} ${esc(Build.MODEL)}</title>
            <style>
            body{font-family:system-ui,sans-serif;margin:0;padding:16px;background:#0f1416;color:#e6eef0;max-width:1100px;margin:auto}
            h1{font-size:22px;margin:4px 0}h2{font-size:17px;margin:24px 0 8px}
            .sum span{display:inline-block;margin:4px 8px 4px 0;padding:4px 10px;border-radius:12px;background:#1d2629}
            .PASS{color:#4fd1a5}.FAIL{color:#ff6b6b}.INFO{color:#ffd166}.SKIPPED{color:#9aa5a8}
            pre{background:#162024;padding:10px;border-radius:8px;white-space:pre-wrap;font-size:12px}
            .step{display:flex;gap:12px;padding:10px;border-bottom:1px solid #1d2629}
            .step img{width:160px;height:120px;object-fit:cover;border-radius:6px;background:#162024;flex:none}
            .noimg{width:160px;height:120px;border-radius:6px;background:#162024;flex:none}
            .meta{font-size:13px;color:#b5c2c5;word-break:break-word}.title{font-weight:600}.log{color:#ff9f9f;font-size:12px}
            </style></head><body>
            """.trimIndent(),
        )
        append("<h1>Camoron auto test</h1><div class=meta>${esc(run.id)} · report made $made</div>")
        append("<p>${esc(status(run))}</p><div class=sum>")
        StepStatus.entries.forEach { s -> append("<span class=$s>${s.name.lowercase()}: ${c[s]}</span>") }
        append("</div><h2>Phone</h2><pre>${esc(device.trim())}</pre>")
        for (side in sides) {
            append("<h2>${side.facing.lowercase().replaceFirstChar { it.uppercase() }} camera (${esc(side.cameraId)})</h2>")
            append("<div class=meta>Modes offered: ${esc(side.available.joinToString())}<br>Hidden on this phone: ${esc(side.hidden.joinToString().ifEmpty { "none" })}<br>Zoom buttons: ${esc(side.zoomButtons.joinToString().ifEmpty { "none" })}</div>")
        }
        append("<h2>Steps</h2>")
        for (r in results) {
            append("<div class=step>")
            val file = media[r.id]
            if (file != null) {
                val still = if (file.endsWith(".mp4")) file.removeSuffix(".mp4") + "-frame.jpg" else file
                val shown = if (still.endsWith(".dng") || still.endsWith(".heic")) null else still
                if (shown != null) append("<a href=\"$file\"><img src=\"$shown\" loading=lazy></a>") else append("<a class=noimg href=\"$file\"></a>")
            } else {
                append("<div class=noimg></div>")
            }
            append("<div><div class=title><span class=${r.status}>${r.status}</span> · ${esc(r.facing.lowercase())} · ${esc(r.title)}</div>")
            append("<div class=meta>${esc(r.message)} · ${r.durationMs} ms</div>")
            if (r.camera.isNotEmpty()) append("<div class=meta>${esc(r.camera)}</div>")
            if (r.media.isNotEmpty()) append("<div class=meta>${esc(r.media)}</div>")
            r.problems.forEach { append("<div class=log>${esc(it)}</div>") }
            append("</div></div>")
        }
        if (run.crashFile.exists()) append("<h2 class=FAIL>Crash</h2><pre>${esc(run.crashFile.readText())}</pre>")
        append("<h2>Files</h2><div class=meta>cameras.txt: everything Android reports about each camera. camoron-log.txt: the app's own log. results.json: the steps as data.</div>")
        append("</body></html>")
    }
}
