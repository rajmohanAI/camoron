package com.camoron.data.processing

import android.app.ActivityManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.camoron.core.common.DiagnosticLog
import com.camoron.core.common.IoDispatcher
import com.camoron.domain.model.ObjectHull
import com.camoron.domain.model.ObjectShotTag
import com.camoron.domain.model.ScanExport
import com.camoron.domain.model.ScanMath
import com.camoron.domain.model.ScanMesh
import com.camoron.domain.model.ScanSet
import com.camoron.domain.model.ScanShot
import com.camoron.domain.model.ScanView
import com.camoron.domain.repository.ObjectScanner
import com.camoron.domain.repository.ScanBuildException
import com.camoron.domain.repository.ScanModel
import com.camoron.domain.repository.ScanProgress
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Properties
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlin.math.max

/**
 * The 3D Scanner on the phone: reads Object mode's sets from DCIM/Camoron Objects, cuts the
 * object out of each photo with ML Kit's subject finder (run by Play services), carves the model
 * with [ObjectHull] and keeps it as .glb and .ply in the app's own files.
 */
@Singleton
class AndroidObjectScanner @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
) : ObjectScanner {

    private val folder: File get() = File(context.filesDir, "scan3d").apply { mkdirs() }

    /**
     * The object finder comes from Google Play services, and carving needs a little memory, so
     * phones without Play services, and low-memory ones, don't get the 3D Scanner at all.
     */
    override fun isSupported(): Boolean {
        val lowRam = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        if (lowRam) return false
        return try {
            context.packageManager.getApplicationInfo(PLAY_SERVICES, 0).enabled
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    // Android 9 and older find the album by file path (MediaColumns.DATA), deprecated since 10.
    @Suppress("DEPRECATION")
    override suspend fun sets(): List<ScanSet> = withContext(io) {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val (selection, arg) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" to "$ALBUM/%"
        } else {
            "${MediaStore.MediaColumns.DATA} LIKE ?" to "%/$ALBUM/%"
        }
        val shots = mutableMapOf<String, MutableList<Pair<ScanShot, Long>>>()
        runCatching {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.Images.ImageColumns.DATE_TAKEN),
                selection,
                arrayOf(arg),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    val (set, yaw) = parseName(name) ?: continue
                    val uri = ContentUris.withAppendedId(collection, cursor.getLong(0)).toString()
                    shots.getOrPut(set) { mutableListOf() } += ScanShot(uri, yaw) to cursor.getLong(2)
                }
            }
        }.onFailure { DiagnosticLog.record(TAG, "Couldn't list Object mode's sets", it) }
        shots.map { (id, list) ->
            ScanSet(
                id = id,
                shots = list.map { it.first }.sortedBy { it.yawDegrees },
                takenMillis = list.minOf { it.second },
            )
        }.sortedByDescending { it.takenMillis }
    }

    override suspend fun build(set: ScanSet, onProgress: (ScanProgress) -> Unit): ScanModel = withContext(io) {
        if (set.shots.size < ScanMath.MIN_SHOTS) {
            throw ScanBuildException(ScanBuildException.Reason.TOO_FEW_PHOTOS, "Only ${set.shots.size} photos; at least ${ScanMath.MIN_SHOTS} are needed")
        }
        val started = System.currentTimeMillis()
        val segmenter = SubjectSegmentation.getClient(
            SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build(),
        )
        val views = mutableListOf<ScanView>()
        try {
            for ((index, shot) in set.shots.withIndex()) {
                coroutineContext.ensureActive()
                onProgress(ScanProgress(ScanProgress.Stage.READING, index.toFloat() / set.shots.size))
                val photo = readUpright(shot) ?: continue
                onProgress(ScanProgress(ScanProgress.Stage.FINDING_OBJECT, (index + 0.5f) / set.shots.size))
                val (bitmap, pitch) = photo
                val w = bitmap.width
                val h = bitmap.height
                val mask = try {
                    val result = Tasks.await(segmenter.process(InputImage.fromBitmap(bitmap, 0)), SEGMENT_TIMEOUT_S, TimeUnit.SECONDS)
                    val buffer = result.foregroundConfidenceMask
                    if (buffer == null) {
                        null
                    } else {
                        buffer.rewind()
                        FloatArray(w * h).also { if (buffer.remaining() >= it.size) buffer.get(it) }
                    }
                } catch (e: Exception) {
                    DiagnosticLog.record(TAG, "The object finder failed on photo ${index + 1}", e)
                    if (views.isEmpty() && index >= 2) {
                        throw ScanBuildException(
                            ScanBuildException.Reason.FAILED,
                            "The object finder isn't ready. Google Play services may still be downloading it; try again in a minute",
                        )
                    }
                    null
                }
                val pixels = IntArray(w * h)
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                bitmap.recycle()
                if (mask == null) continue
                views += ScanView(w, h, pixels, ScanMath.keepCentralObject(mask, w, h), shot.yawDegrees, pitch ?: shot.pitchDegrees)
            }
        } finally {
            segmenter.close()
        }
        if (views.size < ScanMath.MIN_SHOTS) {
            throw ScanBuildException(
                ScanBuildException.Reason.NO_OBJECT_FOUND,
                "The object was found in only ${views.size} of ${set.shots.size} photos",
            )
        }
        val mesh = ObjectHull.build(views) { stage, fraction ->
            val s = when (stage) {
                ObjectHull.Stage.CARVING -> ScanProgress.Stage.CARVING
                ObjectHull.Stage.SURFACE -> ScanProgress.Stage.SURFACE
                ObjectHull.Stage.COLOUR -> ScanProgress.Stage.COLOUR
            }
            onProgress(ScanProgress(s, fraction))
        }
        if (mesh.isEmpty) throw ScanBuildException(ScanBuildException.Reason.NO_OBJECT_FOUND, "The photos didn't agree on an object's shape")
        coroutineContext.ensureActive()
        onProgress(ScanProgress(ScanProgress.Stage.SAVING, 0f))
        val id = "SCAN_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val glb = File(folder, "$id.glb")
        val ply = File(folder, "$id.ply")
        glb.writeBytes(ScanExport.glb(mesh, id))
        ply.writeBytes(ScanExport.ply(mesh))
        val model = ScanModel(
            id = id,
            glbPath = glb.absolutePath,
            plyPath = ply.absolutePath,
            triangles = mesh.triangleCount,
            createdMillis = System.currentTimeMillis(),
            coverUri = set.shots.firstOrNull()?.uri,
        )
        Properties().apply {
            setProperty("triangles", model.triangles.toString())
            setProperty("created", model.createdMillis.toString())
            model.coverUri?.let { setProperty("cover", it) }
            setProperty("source", set.id)
            File(folder, "$id.properties").outputStream().use { store(it, "Camoron 3D scan") }
        }
        DiagnosticLog.info(TAG, "Built $id from ${views.size}/${set.shots.size} photos: ${mesh.triangleCount} triangles in ${System.currentTimeMillis() - started} ms")
        onProgress(ScanProgress(ScanProgress.Stage.SAVING, 1f))
        model
    }

    override suspend fun models(): List<ScanModel> = withContext(io) {
        folder.listFiles { f -> f.name.endsWith(".glb") }.orEmpty().mapNotNull { glb ->
            val id = glb.name.removeSuffix(".glb")
            val props = Properties().apply {
                runCatching { File(folder, "$id.properties").inputStream().use { load(it) } }
            }
            ScanModel(
                id = id,
                glbPath = glb.absolutePath,
                plyPath = File(folder, "$id.ply").absolutePath,
                triangles = props.getProperty("triangles")?.toIntOrNull() ?: 0,
                createdMillis = props.getProperty("created")?.toLongOrNull() ?: glb.lastModified(),
                coverUri = props.getProperty("cover"),
            )
        }.sortedByDescending { it.createdMillis }
    }

    override suspend fun load(model: ScanModel): ScanMesh? = withContext(io) {
        runCatching { ScanExport.readGlb(File(model.glbPath).readBytes()) }.getOrNull()
    }

    override suspend fun delete(model: ScanModel) = withContext(io) {
        File(model.glbPath).delete()
        File(model.plyPath).delete()
        File(folder, "${model.id}.properties").delete()
        Unit
    }

    /** [shot] made small and upright, with the camera tilt its EXIF tag gives (if any). */
    private fun readUpright(shot: ScanShot): Pair<Bitmap, Float?>? = runCatching {
        val uri = Uri.parse(shot.uri)
        val resolver = context.contentResolver
        val exif = resolver.openInputStream(uri)?.use { ExifInterface(it) }
        val rotation = exif?.rotationDegrees ?: 0
        val pitch = ObjectShotTag.parse(exif?.getAttribute(ExifInterface.TAG_USER_COMMENT))?.pitchDegrees
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = max(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return@runCatching null
        var sample = 1
        while (longest / (sample * 2) >= WORK_SIZE * 2) sample *= 2
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return@runCatching null
        val scale = WORK_SIZE.toFloat() / max(decoded.width, decoded.height)
        val matrix = Matrix().apply {
            if (scale < 1f) postScale(scale, scale)
            if (rotation != 0) postRotate(rotation.toFloat())
        }
        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (upright !== decoded) decoded.recycle()
        val argb = if (upright.config == Bitmap.Config.ARGB_8888) upright else upright.copy(Bitmap.Config.ARGB_8888, false).also { upright.recycle() }
        argb to pitch
    }.onFailure { DiagnosticLog.record(TAG, "Couldn't read ${shot.uri}", it) }.getOrNull()

    private companion object {
        const val TAG = "Scan3d"
        const val PLAY_SERVICES = "com.google.android.gms"
        const val ALBUM = "DCIM/Camoron Objects"
        /** Longest side the photos are worked on at: plenty for an outline, and quick. */
        const val WORK_SIZE = 320
        const val SEGMENT_TIMEOUT_S = 20L

        private val NAME = Regex("^(.+)_(\\d{2})_(\\d{1,3})\\.jpe?g$", RegexOption.IGNORE_CASE)

        /** "OBJ_20261217_173512_03_45.jpg" to the set and the shot's angle. */
        fun parseName(name: String): Pair<String, Float>? {
            val match = NAME.matchEntire(name) ?: return null
            return match.groupValues[1] to match.groupValues[3].toFloat()
        }
    }
}
