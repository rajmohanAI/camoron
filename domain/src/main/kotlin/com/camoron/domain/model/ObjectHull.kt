package com.camoron.domain.model

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Builds a coloured 3D model of an object from photos taken all round it (shape from
 * silhouettes): a block of small cubes is cut away wherever any photo shows background, what is
 * left is the object's outer shape (its "visual hull"), and each point of its surface takes its
 * colour from the photos that see it best.
 *
 * The photos are treated as seen from far away (no perspective) and each is scaled to its
 * object's outline, so the distance may change from shot to shot; the camera should stay
 * pointed at the object's middle, as Object mode guides. Hollows that no outline shows, such as the
 * inside of a cup, come out filled.
 *
 * World axes while building: y up; at the first shot the camera looks along -z with x to its
 * right. The object's height spans y from -1 to 1.
 */
object ObjectHull {

    data class Settings(
        /** Cubes from the object's bottom to its top: more is finer and slower. */
        val resolution: Int = 96,
        /** The model's height, since photos alone can't tell the object's real size. */
        val heightMetres: Float = 0.3f,
        /** Most cubes ever made, so a wide object doesn't run out of memory. */
        val maxVoxels: Int = 3_000_000,
    )

    /** What [build] is doing, for a progress bar: a stage and how far through it, 0 to 1. */
    enum class Stage { CARVING, SURFACE, COLOUR }

    private class View(
        val source: ScanView,
        val centreX: Float,
        val centreY: Float,
        /** Pixels per world unit: half the outline's height, since the object spans y -1 to 1. */
        val scale: Float,
        cosYaw: Float,
        sinYaw: Float,
        cosTilt: Float,
        sinTilt: Float,
    ) {
        // Image right = (cy, 0, sy); image up = (sy*st, ct, -cy*st); towards the camera = (-sy*ct, st, cy*ct),
        // where tilt is how far the camera looks down.
        val rx = cosYaw
        val rz = sinYaw
        val ux = sinYaw * sinTilt
        val uy = cosTilt
        val uz = -cosYaw * sinTilt
        val tx = -sinYaw * cosTilt
        val ty = sinTilt
        val tz = cosYaw * cosTilt

        fun px(x: Float, z: Float): Float = centreX + (x * rx + z * rz) * scale
        fun py(x: Float, y: Float, z: Float): Float = centreY - (x * ux + y * uy + z * uz) * scale
        fun towardsCamera(x: Float, y: Float, z: Float): Float = x * tx + y * ty + z * tz
    }

    /**
     * The model, or an empty mesh when fewer than [ScanMath.MIN_SHOTS] views show an object.
     * [progress] hears each stage and how far it has got.
     */
    fun build(
        views: List<ScanView>,
        settings: Settings = Settings(),
        progress: (Stage, Float) -> Unit = { _, _ -> },
    ): ScanMesh {
        val lined = views.mapNotNull(::lineUp)
        if (lined.size < ScanMath.MIN_SHOTS) return ScanMesh(FloatArray(0), FloatArray(0), FloatArray(0), IntArray(0))

        // How wide the object reaches, as a share of its half-height, in its widest photo.
        val reach = lined.maxOf { v -> halfWidth(v.source) / v.scale }.coerceIn(0.2f, 3f) * 1.08f
        var res = settings.resolution
        fun across(r: Int) = ceil(reach * r).toInt().coerceAtLeast(2)
        while (res > 16 && res.toLong() * across(res) * across(res) > settings.maxVoxels) res -= 8
        val voxel = 2f / res
        val nx = across(res)
        val ny = res
        val nz = nx
        // Two layers of empty cubes all round, so even after smoothing the surface always closes.
        val gx = nx + 2 * PAD
        val gy = ny + 2 * PAD
        val gz = nz + 2 * PAD
        fun wx(i: Float) = -reach + (i - PAD + 0.5f) * voxel
        fun wy(j: Float) = -1f + (j - PAD + 0.5f) * voxel
        fun wz(k: Float) = -reach + (k - PAD + 0.5f) * voxel

        // A view may disagree with the others once (a bad cut-out), once there are enough of them.
        val allowedMisses = if (lined.size >= 12) 1 else 0
        val inside = FloatArray(gx * gy * gz)
        for (k in PAD until PAD + nz) {
            val z = wz(k.toFloat())
            for (j in PAD until PAD + ny) {
                val y = wy(j.toFloat())
                for (i in PAD until PAD + nx) {
                    val x = wx(i.toFloat())
                    var misses = 0
                    for (v in lined) {
                        if (!v.covers(x, y, z)) {
                            misses++
                            if (misses > allowedMisses) break
                        }
                    }
                    if (misses <= allowedMisses) inside[(k * gy + j) * gx + i] = 1f
                }
            }
            progress(Stage.CARVING, (k - PAD + 1).toFloat() / nz)
        }

        val field = smooth(inside, gx, gy, gz)
        progress(Stage.SURFACE, 0.3f)
        val surface = surfaceNets(field, gx, gy, gz, ISO)
        progress(Stage.SURFACE, 1f)
        if (surface.indices.isEmpty()) return ScanMesh(FloatArray(0), FloatArray(0), FloatArray(0), IntArray(0))

        // Grid corners to building coordinates.
        val count = surface.positions.size / 3
        val world = FloatArray(count * 3)
        for (n in 0 until count) {
            world[n * 3] = wx(surface.positions[n * 3])
            world[n * 3 + 1] = wy(surface.positions[n * 3 + 1])
            world[n * 3 + 2] = wz(surface.positions[n * 3 + 2])
        }
        val normals = vertexNormals(world, surface.indices)
        val colors = colour(world, normals, lined, voxel) { progress(Stage.COLOUR, it) }

        // Metres, centred over the origin and standing on the floor.
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (n in 0 until count) {
            minX = min(minX, world[n * 3]); maxX = max(maxX, world[n * 3])
            minY = min(minY, world[n * 3 + 1])
            minZ = min(minZ, world[n * 3 + 2]); maxZ = max(maxZ, world[n * 3 + 2])
        }
        val metres = settings.heightMetres / 2f
        val midX = (minX + maxX) / 2f
        val midZ = (minZ + maxZ) / 2f
        for (n in 0 until count) {
            world[n * 3] = (world[n * 3] - midX) * metres
            world[n * 3 + 1] = (world[n * 3 + 1] - minY) * metres
            world[n * 3 + 2] = (world[n * 3 + 2] - midZ) * metres
        }
        return ScanMesh(world, normals, colors, surface.indices)
    }

    private const val ISO = 0.5f
    private const val PAD = 2
    private const val MASK_ON = 0.5f

    /** [view] scaled to its outline and centred on the object, or null if it shows no object. */
    private fun lineUp(view: ScanView): View? {
        var minX = Int.MAX_VALUE; var maxX = -1
        var minY = Int.MAX_VALUE; var maxY = -1
        for (y in 0 until view.height) {
            val row = y * view.width
            for (x in 0 until view.width) {
                if (view.mask[row + x] >= MASK_ON) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxY - minY < 8 || maxX - minX < 4) return null
        val yaw = Math.toRadians(view.yawDegrees.toDouble())
        // Object mode's pitch is negative looking down; the maths wants looking down positive.
        val tilt = Math.toRadians((-view.pitchDegrees).coerceIn(-80f, 80f).toDouble())
        return View(
            source = view,
            // The camera is aimed at the object, so the picture's middle is the best guess at its
            // middle, even when a handle or spout sticks out one side; only when the outline is
            // clearly off to one side is its own middle used instead.
            centreX = if (view.width / 2f in (minX + 1f)..(maxX.toFloat())) view.width / 2f else (minX + maxX + 1) / 2f,
            centreY = (minY + maxY + 1) / 2f,
            scale = (maxY - minY + 1) / 2f,
            cosYaw = cos(yaw).toFloat(),
            sinYaw = sin(yaw).toFloat(),
            cosTilt = cos(tilt).toFloat(),
            sinTilt = sin(tilt).toFloat(),
        )
    }

    private fun halfWidth(view: ScanView): Float {
        var minX = Int.MAX_VALUE; var maxX = -1
        for (y in 0 until view.height) for (x in 0 until view.width) {
            if (view.mask[y * view.width + x] >= MASK_ON) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
            }
        }
        return (maxX - minX + 1) / 2f
    }

    private fun View.covers(x: Float, y: Float, z: Float): Boolean {
        val px = px(x, z).toInt()
        val py = py(x, y, z).toInt()
        if (px < 0 || py < 0 || px >= source.width || py >= source.height) return false
        return source.mask[py * source.width + px] >= MASK_ON
    }

    /** A gentle 1-2-1 blur along each axis, so the cubes' steps round off into a smooth surface. */
    private fun smooth(src: FloatArray, gx: Int, gy: Int, gz: Int): FloatArray {
        var a = src
        var b = FloatArray(a.size)
        val strides = intArrayOf(1, gx, gx * gy)
        val sizes = intArrayOf(gx, gy, gz)
        for (axis in 0..2) {
            val s = strides[axis]
            for (k in 0 until gz) for (j in 0 until gy) for (i in 0 until gx) {
                val idx = (k * gy + j) * gx + i
                val pos = when (axis) { 0 -> i; 1 -> j; else -> k }
                val prev = if (pos > 0) a[idx - s] else 0f
                val next = if (pos < sizes[axis] - 1) a[idx + s] else 0f
                b[idx] = (prev + 2f * a[idx] + next) / 4f
            }
            val t = a; a = b; b = t
        }
        return a
    }

    internal class RawSurface(val positions: FloatArray, val indices: IntArray)

    /**
     * Naive surface nets: one vertex in each cube the surface passes through, at the mean of where
     * the surface cuts the cube's edges, and a quad across every cut grid edge. Positions are in
     * grid units.
     */
    internal fun surfaceNets(field: FloatArray, gx: Int, gy: Int, gz: Int, iso: Float): RawSurface {
        val cx = gx - 1; val cy = gy - 1; val cz = gz - 1
        val cellVertex = IntArray(cx * cy * cz) { -1 }
        val pos = FloatList()
        fun at(i: Int, j: Int, k: Int) = field[(k * gy + j) * gx + i]
        val corner = FloatArray(8)
        for (k in 0 until cz) for (j in 0 until cy) for (i in 0 until cx) {
            var mask = 0
            for (c in 0 until 8) {
                val v = at(i + (c and 1), j + (c shr 1 and 1), k + (c shr 2 and 1))
                corner[c] = v
                if (v >= iso) mask = mask or (1 shl c)
            }
            if (mask == 0 || mask == 255) continue
            var sx = 0f; var sy = 0f; var sz = 0f; var n = 0
            for (e in EDGES) {
                val a = e[0]; val b = e[1]
                val va = corner[a]; val vb = corner[b]
                if ((va >= iso) == (vb >= iso)) continue
                val t = ((iso - va) / (vb - va)).coerceIn(0f, 1f)
                sx += (a and 1) + t * ((b and 1) - (a and 1))
                sy += (a shr 1 and 1) + t * ((b shr 1 and 1) - (a shr 1 and 1))
                sz += (a shr 2 and 1) + t * ((b shr 2 and 1) - (a shr 2 and 1))
                n++
            }
            cellVertex[(k * cy + j) * cx + i] = pos.size / 3
            pos.add(i + sx / n); pos.add(j + sy / n); pos.add(k + sz / n)
        }
        val tris = IntList()
        fun cell(i: Int, j: Int, k: Int) = cellVertex[(k * cy + j) * cx + i]
        val positions = pos.toArray()
        for (k in 1 until gz - 1) for (j in 1 until gy - 1) for (i in 1 until gx - 1) {
            val here = at(i, j, k) >= iso
            for (axis in 0..2) {
                val (ni, nj, nk) = when (axis) { 0 -> Triple(i + 1, j, k); 1 -> Triple(i, j + 1, k); else -> Triple(i, j, k + 1) }
                if (ni >= gx || nj >= gy || nk >= gz) continue
                if (here == (at(ni, nj, nk) >= iso)) continue
                // The four cubes that share this edge.
                val q = when (axis) {
                    0 -> intArrayOf(cell(i, j, k), cell(i, j - 1, k), cell(i, j - 1, k - 1), cell(i, j, k - 1))
                    1 -> intArrayOf(cell(i, j, k), cell(i - 1, j, k), cell(i - 1, j, k - 1), cell(i, j, k - 1))
                    else -> intArrayOf(cell(i, j, k), cell(i - 1, j, k), cell(i - 1, j - 1, k), cell(i, j - 1, k))
                }
                if (q.any { it < 0 }) continue
                // Outward is from the inside sample towards the outside one.
                val outward = if (here) 1f else -1f
                val normal = triangleNormal(positions, q[0], q[1], q[2])
                if (normal[axis] * outward >= 0f) {
                    tris.add(q[0]); tris.add(q[1]); tris.add(q[2])
                    tris.add(q[0]); tris.add(q[2]); tris.add(q[3])
                } else {
                    tris.add(q[0]); tris.add(q[2]); tris.add(q[1])
                    tris.add(q[0]); tris.add(q[3]); tris.add(q[2])
                }
            }
        }
        return RawSurface(positions, tris.toArray())
    }

    private val EDGES = arrayOf(
        intArrayOf(0, 1), intArrayOf(2, 3), intArrayOf(4, 5), intArrayOf(6, 7),
        intArrayOf(0, 2), intArrayOf(1, 3), intArrayOf(4, 6), intArrayOf(5, 7),
        intArrayOf(0, 4), intArrayOf(1, 5), intArrayOf(2, 6), intArrayOf(3, 7),
    )

    private fun triangleNormal(p: FloatArray, a: Int, b: Int, c: Int): FloatArray {
        val ux = p[b * 3] - p[a * 3]; val uy = p[b * 3 + 1] - p[a * 3 + 1]; val uz = p[b * 3 + 2] - p[a * 3 + 2]
        val vx = p[c * 3] - p[a * 3]; val vy = p[c * 3 + 1] - p[a * 3 + 1]; val vz = p[c * 3 + 2] - p[a * 3 + 2]
        return floatArrayOf(uy * vz - uz * vy, uz * vx - ux * vz, ux * vy - uy * vx)
    }

    internal fun vertexNormals(positions: FloatArray, indices: IntArray): FloatArray {
        val normals = FloatArray(positions.size)
        for (t in indices.indices step 3) {
            val a = indices[t]; val b = indices[t + 1]; val c = indices[t + 2]
            val n = triangleNormal(positions, a, b, c)
            for (v in intArrayOf(a, b, c)) for (axis in 0..2) normals[v * 3 + axis] += n[axis]
        }
        for (v in 0 until normals.size / 3) {
            val x = normals[v * 3]; val y = normals[v * 3 + 1]; val z = normals[v * 3 + 2]
            val len = sqrt(x * x + y * y + z * z)
            if (len > 1e-12f) {
                normals[v * 3] = x / len; normals[v * 3 + 1] = y / len; normals[v * 3 + 2] = z / len
            } else {
                normals[v * 3 + 1] = 1f
            }
        }
        return normals
    }

    /**
     * Each vertex's colour, blended from the two photos that face it most squarely among those
     * that can see it (a quick depth test per photo keeps the far side of the object out).
     */
    private fun colour(positions: FloatArray, normals: FloatArray, views: List<View>, voxel: Float, progress: (Float) -> Unit): FloatArray {
        val count = positions.size / 3
        // Per photo, the nearest surface towards the camera at each (quarter-size) pixel.
        val depth = views.map { v ->
            val w = (v.source.width + 3) / 4
            val h = (v.source.height + 3) / 4
            val buf = FloatArray(w * h) { -Float.MAX_VALUE }
            for (n in 0 until count) {
                val x = positions[n * 3]; val y = positions[n * 3 + 1]; val z = positions[n * 3 + 2]
                val qx = (v.px(x, z) / 4f).toInt()
                val qy = (v.py(x, y, z) / 4f).toInt()
                val d = v.towardsCamera(x, y, z)
                for (dy in -1..1) for (dx in -1..1) {
                    val sx = qx + dx; val sy = qy + dy
                    if (sx < 0 || sy < 0 || sx >= w || sy >= h) continue
                    val idx = sy * w + sx
                    if (d > buf[idx]) buf[idx] = d
                }
            }
            Triple(buf, w, h)
        }
        val colors = FloatArray(count * 3)
        val slack = voxel * 3f
        var meanR = 0f; var meanG = 0f; var meanB = 0f; var meanN = 0
        val unset = BooleanArray(count)
        for (n in 0 until count) {
            val x = positions[n * 3]; val y = positions[n * 3 + 1]; val z = positions[n * 3 + 2]
            val nx = normals[n * 3]; val ny = normals[n * 3 + 1]; val nz = normals[n * 3 + 2]
            var bestW = 0f; var bestC = 0
            var nextW = 0f; var nextC = 0
            for ((index, v) in views.withIndex()) {
                val facing = nx * v.tx + ny * v.ty + nz * v.tz
                if (facing <= 0.05f) continue
                val px = v.px(x, z).roundToInt()
                val py = v.py(x, y, z).roundToInt()
                val src = v.source
                if (px < 0 || py < 0 || px >= src.width || py >= src.height) continue
                val (buf, w, _) = depth[index]
                if (v.towardsCamera(x, y, z) < buf[(py / 4) * w + px / 4] - slack) continue
                val weight = facing * facing * facing * (0.25f + 0.75f * src.mask[py * src.width + px])
                val c = src.pixels[py * src.width + px]
                if (weight > bestW) {
                    nextW = bestW; nextC = bestC
                    bestW = weight; bestC = c
                } else if (weight > nextW) {
                    nextW = weight; nextC = c
                }
            }
            if (bestW <= 0f) {
                unset[n] = true
                continue
            }
            val total = bestW + nextW
            val r = (((bestC shr 16) and 0xFF) * bestW + ((nextC shr 16) and 0xFF) * nextW) / total / 255f
            val g = (((bestC shr 8) and 0xFF) * bestW + ((nextC shr 8) and 0xFF) * nextW) / total / 255f
            val b = ((bestC and 0xFF) * bestW + (nextC and 0xFF) * nextW) / total / 255f
            colors[n * 3] = r; colors[n * 3 + 1] = g; colors[n * 3 + 2] = b
            meanR += r; meanG += g; meanB += b; meanN++
            if (n % 4096 == 0) progress(n.toFloat() / count)
        }
        // Parts no photo saw (often the top or underneath) take the object's average colour.
        val fill = if (meanN > 0) floatArrayOf(meanR / meanN, meanG / meanN, meanB / meanN) else floatArrayOf(0.6f, 0.6f, 0.6f)
        for (n in 0 until count) if (unset[n]) {
            colors[n * 3] = fill[0]; colors[n * 3 + 1] = fill[1]; colors[n * 3 + 2] = fill[2]
        }
        progress(1f)
        return colors
    }

    private class FloatList {
        private var data = FloatArray(1024)
        var size = 0
            private set
        fun add(v: Float) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
        fun toArray(): FloatArray = data.copyOf(size)
    }

    private class IntList {
        private var data = IntArray(1024)
        var size = 0
            private set
        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
        fun toArray(): IntArray = data.copyOf(size)
    }
}
