package com.camoron.domain.model

/**
 * One photo of an object scan: where it is, and which way the camera faced when it was taken.
 *
 * [yawDegrees] is how far the phone's heading turned (clockwise, seen from above) since the set's
 * first shot, as the user walked round the object. [pitchDegrees] is the camera's tilt above the
 * horizon: negative when looking down at the object.
 */
data class ScanShot(
    val uri: String,
    val yawDegrees: Float,
    val pitchDegrees: Float = 0f,
)

/** Photos taken all round one object, ready to build a 3D model from. */
data class ScanSet(
    val id: String,
    val shots: List<ScanShot>,
    /** When the set was taken, in milliseconds since 1970, for sorting; 0 when unknown. */
    val takenMillis: Long = 0,
) {
    /** How much of the full circle round the object the shots cover, from 0 to 1. */
    val coverage: Float get() = ScanMath.coverage(shots.map { it.yawDegrees })
}

/** What Object mode writes into each shot's EXIF UserComment, read back. */
data class ObjectShotTag(
    val setId: String,
    val yawDegrees: Float,
    val pitchDegrees: Float,
    val slot: Int,
    val of: Int,
) {
    companion object {
        private const val PREFIX = "camoron-object"

        /**
         * Reads a tag like "camoron-object set=OBJ_20261217_173512 yaw=15 pitch=-20 slot=01 of=24",
         * or null when [comment] isn't one.
         */
        fun parse(comment: String?): ObjectShotTag? {
            // EXIF may put a character-set marker such as "ASCII\0\0\0" in front.
            val raw = comment ?: return null
            val start = raw.indexOf(PREFIX)
            if (start < 0) return null
            val text = raw.substring(start).trimEnd('\u0000', ' ', '\n')
            val fields = text.removePrefix(PREFIX).trim().split(Regex("\\s+"))
                .mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
                .toMap()
            val set = fields["set"]?.takeIf { it.isNotBlank() } ?: return null
            val yaw = fields["yaw"]?.toFloatOrNull() ?: return null
            return ObjectShotTag(
                setId = set,
                yawDegrees = yaw,
                pitchDegrees = fields["pitch"]?.toFloatOrNull() ?: 0f,
                slot = fields["slot"]?.toIntOrNull() ?: 0,
                of = fields["of"]?.toIntOrNull() ?: 0,
            )
        }
    }
}

object ScanMath {
    /** Fewest shots a model is built from: fewer can't pin down a shape. */
    const val MIN_SHOTS = 4

    /**
     * The share of the circle that [yaws] cover, each shot counting for the 15° round it: 24 shots
     * a step apart cover it all.
     */
    fun coverage(yaws: List<Float>, slotDegrees: Float = 15f): Float {
        if (yaws.isEmpty()) return 0f
        val slots = (360f / slotDegrees).toInt()
        val filled = yaws.map { Math.floorMod(Math.round(normalise(it) / slotDegrees), slots) }.toSet()
        return filled.size.toFloat() / slots
    }

    /** [degrees] in 0 until 360. */
    fun normalise(degrees: Float): Float {
        val d = degrees % 360f
        return if (d < 0f) d + 360f else d
    }

    /**
     * Angles for photos picked by hand in order round the object, with no angle of their own: an
     * even step over the whole circle.
     */
    fun evenYaws(count: Int): List<Float> = List(count) { it * 360f / count }

    /**
     * Keeps only the object in the middle of a cut-out: of the separate patches where [mask] is
     * at least 0.5, the one that is biggest once those far from the centre count for less. The
     * rest (a table edge, a second thing in the background) is cleared. Returns a new mask.
     */
    fun keepCentralObject(mask: FloatArray, width: Int, height: Int): FloatArray {
        val label = IntArray(width * height)
        val stack = IntArray(width * height)
        val cx = width / 2f
        val cy = height / 2f
        val diagonal = kotlin.math.sqrt(cx * cx + cy * cy)
        var best = 0
        var bestScore = 0f
        var next = 0
        for (start in mask.indices) {
            if (mask[start] < 0.5f || label[start] != 0) continue
            next++
            var top = 0
            stack[top++] = start
            label[start] = next
            var score = 0f
            while (top > 0) {
                val p = stack[--top]
                val x = p % width
                val y = p / width
                val dx = x - cx
                val dy = y - cy
                score += 1f - 0.8f * (kotlin.math.sqrt(dx * dx + dy * dy) / diagonal)
                if (x > 0) visit(p - 1, mask, label, stack, next)?.let { stack[top++] = it }
                if (x < width - 1) visit(p + 1, mask, label, stack, next)?.let { stack[top++] = it }
                if (y > 0) visit(p - width, mask, label, stack, next)?.let { stack[top++] = it }
                if (y < height - 1) visit(p + width, mask, label, stack, next)?.let { stack[top++] = it }
            }
            if (score > bestScore) {
                bestScore = score
                best = next
            }
        }
        return FloatArray(mask.size) { if (best != 0 && label[it] == best) mask[it] else 0f }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun visit(p: Int, mask: FloatArray, label: IntArray, stack: IntArray, id: Int): Int? {
        if (mask[p] < 0.5f || label[p] != 0) return null
        label[p] = id
        return p
    }
}

/** A photo of the scan made small and upright, with the object picked out of it. */
class ScanView(
    val width: Int,
    val height: Int,
    /** The photo, ARGB, row by row. */
    val pixels: IntArray,
    /** How sure we are each pixel is the object, from 0 to 1. */
    val mask: FloatArray,
    val yawDegrees: Float,
    val pitchDegrees: Float = 0f,
) {
    init {
        require(pixels.size == width * height && mask.size == width * height) { "Photo and mask must match ${width}x$height" }
    }
}

/**
 * A coloured triangle mesh. [positions], [normals] and [colors] hold three floats per vertex
 * (colours from 0 to 1); [indices] three vertices per triangle, counter-clockwise from outside.
 * Units are metres, y up, standing on y = 0.
 */
class ScanMesh(
    val positions: FloatArray,
    val normals: FloatArray,
    val colors: FloatArray,
    val indices: IntArray,
) {
    val vertexCount: Int get() = positions.size / 3
    val triangleCount: Int get() = indices.size / 3
    val isEmpty: Boolean get() = indices.isEmpty()

    /** Lowest and highest x, y and z. */
    fun bounds(): Pair<FloatArray, FloatArray> {
        val min = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        val max = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        if (vertexCount == 0) return FloatArray(3) to FloatArray(3)
        for (i in 0 until vertexCount) for (a in 0..2) {
            val v = positions[i * 3 + a]
            if (v < min[a]) min[a] = v
            if (v > max[a]) max[a] = v
        }
        return min to max
    }
}
