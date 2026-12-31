package com.camoron.data.processing

import android.graphics.Bitmap
import com.camoron.core.common.DiagnosticLog
import com.camoron.core.common.timed
import com.camoron.domain.model.PixelSize
import com.camoron.domain.model.RawBurst
import com.camoron.domain.model.RawColour
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.ByteArrayOutputStream

/**
 * Detail mode's own pipeline: merges a RAW burst ([RawMath.Merge]), cleans what noise is left
 * ([RawDenoise]), develops it ([RawMath.Develop]) with local tone mapping ([ToneMath]) and capture
 * sharpening into a JPEG, upright through its EXIF turn like the camera's own. The
 * sharpest frame is the reference; frames that don't line up at all are left out. Work is
 * shared between a few threads.
 */
internal class RawDeveloper(private val burst: RawBurst) {

    /** The developed JPEG and its size, or null when the burst can't be developed. */
    suspend fun develop(): Pair<ByteArray, PixelSize>? {
        val width = burst.width
        val height = burst.height
        // The colour filter repeats every two pixels, so a sensor is always an even size.
        if (width < 4 || height < 4 || width % 2 != 0 || height % 2 != 0) return null
        if (burst.frames.isEmpty() || burst.pattern.size != 4) return null
        val black = burst.blackLevel
        val range = burst.whiteLevel - black.average().toFloat()
        if (range <= 0f) return null
        val blocksWide = width / 2
        val blocksHigh = height / 2

        val lumas = DiagnosticLog.timed(TAG, "Previewing ${burst.frames.size} RAW frames") {
            parallel(burst.frames.indices.toList()) { RawMath.blockLuma(burst.frames[it], width, height, black) }
        }
        val reference = lumas.indices.maxByOrNull { MergeMath.sharpness(lumas[it], blocksWide, blocksHigh, step = 4) } ?: 0
        val noiseScale = burst.noiseScale?.average()?.toFloat() ?: RawMath.DEFAULT_NOISE_SCALE
        val noiseOffset = burst.noiseOffset?.average()?.toFloat() ?: RawMath.DEFAULT_NOISE_OFFSET
        val merge = RawMath.Merge(burst.frames[reference], lumas[reference], width, height, black, range, noiseScale, noiseOffset)
        val grid = merge.grid
        val referenceMean = lumas[reference].average().coerceAtLeast(1.0)
        var used = 1
        DiagnosticLog.timed(TAG, "Merging ${burst.frames.size} RAW frames ${width}x$height") {
            for (index in burst.frames.indices) {
                if (index == reference) continue
                val global = RawMath.globalShift(lumas[reference], lumas[index], blocksWide, blocksHigh)
                if (!RawMath.linesUp(global.meanError, referenceMean.toFloat(), range, noiseScale, noiseOffset)) continue
                val alignment = RawMath.Alignment(IntArray(grid.columns * grid.rows), IntArray(grid.columns * grid.rows))
                parallel((0 until grid.rows).toList()) { row -> RawMath.alignTiles(lumas[reference], lumas[index], grid, global, row, alignment) }
                // Tile rows two apart never overlap, so the even rows go together, then the odd ones.
                for (parity in 0..1) {
                    parallel((parity until grid.rows step 2).toList()) { row -> merge.add(burst.frames[index], lumas[index], alignment, row) }
                }
                used++
            }
        }
        // The tester's report reads this line to check how many frames a burst really merged.
        DiagnosticLog.info(TAG, "Merged $used of ${burst.frames.size} RAW frames (reference ${reference + 1})")
        val merged = merge.result()
        DiagnosticLog.timed(TAG, "Cleaning the merged frame") {
            RawDenoise.apply(merged, width, height, range, noiseScale, noiseOffset, used)
        }

        val develop = RawMath.Develop(
            merged, width, height,
            pattern = IntArray(4) { colourIndex(burst.pattern[it]) },
            range = range,
            whiteBalance = burst.whiteBalance,
            matrix = burst.colourMatrix,
            shading = burst.shading?.let { RawMath.Shading(it.columns, it.rows, it.gains) },
            // Tone mapping follows, so noise just below black stays in rather than lifting the shadows unevenly.
            floor = BELOW_BLACK,
        )
        val bands = (0 until height step BAND).map { it until minOf(height, it + BAND) }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            DiagnosticLog.timed(TAG, "Developing $used merged RAW frames") {
                parallel(bands) { develop.normalise(it) }
                val (small, smallWidth, smallHeight) = develop.smallLog(ToneMath.BASE_SCALE)
                val radius = maxOf(1, (maxOf(smallWidth, smallHeight) * ToneMath.BASE_RADIUS_SHARE).toInt())
                val base = ToneMath.BaseMap(small, smallWidth, smallHeight, ToneMath.BASE_SCALE, radius, ToneMath.BASE_EPSILON)
                val plan = ToneMath.plan(base.lowBase(small), burst.exposureIndex)
                DiagnosticLog.info(
                    TAG,
                    "Tone: middle %.2f to %.2f, highlights x%.2f, shadows x%.2f".format(plan.mid, plan.target, plan.compression, plan.shadowCompression),
                )
                val curve = ToneMath.srgbCurve()
                parallel(bands) { rows ->
                    val out = IntArray(width * (rows.last - rows.first + 1))
                    val rgb = FloatArray(3)
                    for (y in rows) {
                        val offset = (y - rows.first) * width
                        for (x in 0 until width) {
                            develop.linear(x, y, rgb)
                            val log = ToneMath.logOf(ToneMath.luminance(rgb[0], rgb[1], rgb[2]))
                            ToneMath.map(rgb, log, base.at(x, y, log), plan)
                            out[offset + x] = (0xFF shl 24) or (ToneMath.encode(curve, rgb[0]) shl 16) or
                                (ToneMath.encode(curve, rgb[1]) shl 8) or ToneMath.encode(curve, rgb[2])
                        }
                    }
                    synchronized(bitmap) { bitmap.setPixels(out, 0, width, 0, rows.first, width, rows.last - rows.first + 1) }
                }
                sharpen(bitmap, bands)
            }
            val bytes = DiagnosticLog.timed(TAG, "Encoding the developed photo") {
                ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
            }
            return bytes to PixelSize(width, height)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Capture sharpening, band by band ([RawMath.sharpenRows]): a developed RAW has had none, unlike
     * the camera's own JPEG. Each band reads one row either side from the unsharpened picture.
     */
    private suspend fun sharpen(bitmap: Bitmap, bands: List<IntRange>) {
        val width = bitmap.width
        val height = bitmap.height
        val edges = bands.map { rows ->
            val above = IntArray(width).also { if (rows.first > 0) bitmap.getPixels(it, 0, width, 0, rows.first - 1, width, 1) }
            val below = IntArray(width).also { if (rows.last < height - 1) bitmap.getPixels(it, 0, width, 0, rows.last + 1, width, 1) }
            above to below
        }
        parallel(bands.indices.toList()) { k ->
            val rows = bands[k]
            val count = rows.last - rows.first + 1
            val pixels = IntArray(width * (count + 2))
            synchronized(bitmap) { bitmap.getPixels(pixels, width, width, 0, rows.first, width, count) }
            val (above, below) = edges[k]
            if (rows.first > 0) above.copyInto(pixels, 0) else pixels.copyInto(pixels, 0, width, 2 * width)
            if (rows.last < height - 1) below.copyInto(pixels, (count + 1) * width) else pixels.copyInto(pixels, (count + 1) * width, count * width, (count + 1) * width)
            val out = IntArray(width * count)
            RawMath.sharpenRows(pixels, width, count + 2, out)
            synchronized(bitmap) { bitmap.setPixels(out, 0, width, 0, rows.first, width, count) }
        }
    }

    /** Runs [block] for every item on the caller's threads, a few at a time, keeping the order. */
    private suspend fun <T, R> parallel(items: List<T>, block: (T) -> R): List<R> = coroutineScope {
        items.map { async { block(it) } }.awaitAll()
    }

    private fun colourIndex(colour: RawColour): Int = when (colour) {
        RawColour.RED -> 0
        RawColour.GREEN -> RawMath.GREEN
        RawColour.BLUE -> 2
    }

    private companion object {
        const val TAG = "RawDeveloper"
        const val BAND = 128
        const val BELOW_BLACK = -1f
    }
}
