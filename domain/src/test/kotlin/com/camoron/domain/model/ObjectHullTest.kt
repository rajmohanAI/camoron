package com.camoron.domain.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class ObjectHullTest {

    /**
     * Photographs a box standing on the ground, [w] wide (x), [h] tall and [d] deep (z), as a
     * far-away camera would: north is -z, east +x, and yaw is the compass heading the camera
     * faces. Its east half (x > 0) is red, the rest blue, on a grey background.
     */
    private fun photo(yaw: Float, pitch: Float = 0f, w: Float = 0.6f, h: Float = 1f, d: Float = 0.3f, size: Int = 160, zoom: Float = 1f): ScanView {
        val yr = Math.toRadians(yaw.toDouble())
        val down = Math.toRadians((-pitch).toDouble())
        val f = doubleArrayOf(sin(yr) * cos(down), -sin(down), -cos(yr) * cos(down))
        val worldUp = doubleArrayOf(0.0, 1.0, 0.0)
        val right = normalise(cross(f, worldUp))
        val up = cross(right, f)
        val pixels = IntArray(size * size)
        val mask = FloatArray(size * size)
        val scale = size / 3.0 * zoom
        for (py in 0 until size) for (px in 0 until size) {
            val u = (px + 0.5 - size / 2.0) / scale
            val v = -(py + 0.5 - size / 2.0) / scale
            var hit = 0
            var t = -3.0
            while (t < 3.0) {
                val x = u * right[0] + v * up[0] + t * f[0]
                val y = u * right[1] + v * up[1] + t * f[1]
                val z = u * right[2] + v * up[2] + t * f[2]
                if (x in -w / 2.0..w / 2.0 && y in -h / 2.0..h / 2.0 && z in -d / 2.0..d / 2.0) {
                    hit = if (x > 0) RED else BLUE
                    break
                }
                t += 0.01
            }
            pixels[py * size + px] = if (hit == 0) GREY else hit
            mask[py * size + px] = if (hit == 0) 0f else 1f
        }
        return ScanView(size, size, pixels, mask, yaw, pitch)
    }

    private fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0],
    )

    private fun normalise(a: DoubleArray): DoubleArray {
        val l = Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
        return doubleArrayOf(a[0] / l, a[1] / l, a[2] / l)
    }

    private val settings = ObjectHull.Settings(resolution = 48, heightMetres = 1f)

    private fun circle(n: Int = 24, pitch: Float = 0f) = List(n) { photo(it * 360f / n, pitch) }

    @Test
    fun `a box comes back the right shape`() {
        val mesh = ObjectHull.build(circle(), settings)
        assertThat(mesh.isEmpty).isFalse()
        val (min, max) = mesh.bounds()
        val width = max[0] - min[0]
        val height = max[1] - min[1]
        val depth = max[2] - min[2]
        assertThat(height).isWithin(0.08f).of(1f)
        assertThat(width).isWithin(0.1f).of(0.6f)
        assertThat(depth).isWithin(0.1f).of(0.3f)
        assertThat(min[1]).isWithin(1e-4f).of(0f)
    }

    @Test
    fun `colours land on the side they were photographed on`() {
        val mesh = ObjectHull.build(circle(), settings)
        var eastRed = 0; var eastBlue = 0; var westRed = 0; var westBlue = 0
        for (v in 0 until mesh.vertexCount) {
            val x = mesh.positions[v * 3]
            if (kotlin.math.abs(x) < 0.08f) continue
            val red = mesh.colors[v * 3] > mesh.colors[v * 3 + 2]
            if (x > 0) { if (red) eastRed++ else eastBlue++ } else { if (red) westRed++ else westBlue++ }
        }
        assertThat(eastRed).isGreaterThan(eastBlue * 4)
        assertThat(westBlue).isGreaterThan(westRed * 4)
    }

    @Test
    fun `the surface is closed and faces outwards`() {
        val mesh = ObjectHull.build(circle(), settings)
        val edges = HashMap<Long, Int>()
        for (t in 0 until mesh.triangleCount) for (e in 0..2) {
            val a = mesh.indices[t * 3 + e]
            val b = mesh.indices[t * 3 + (e + 1) % 3]
            val key = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
            edges[key] = (edges[key] ?: 0) + 1
        }
        // Every edge has triangles on both sides (surface nets may pinch a few edges to four).
        assertThat(edges.values.all { it % 2 == 0 }).isTrue()
        assertThat(edges.values.count { it != 2 }.toFloat() / edges.size).isLessThan(0.01f)
        // Normals point away from the middle.
        val (min, max) = mesh.bounds()
        val cy = (min[1] + max[1]) / 2
        var out = 0
        for (v in 0 until mesh.vertexCount) {
            val dx = mesh.positions[v * 3]; val dy = mesh.positions[v * 3 + 1] - cy; val dz = mesh.positions[v * 3 + 2]
            if (dx * mesh.normals[v * 3] + dy * mesh.normals[v * 3 + 1] + dz * mesh.normals[v * 3 + 2] > 0) out++
        }
        assertThat(out.toFloat() / mesh.vertexCount).isGreaterThan(0.95f)
    }

    @Test
    fun `distance changes between shots don't matter`() {
        val views = List(24) { photo(it * 15f, zoom = if (it % 2 == 0) 1f else 0.7f) }
        val (min, max) = ObjectHull.build(views, settings).bounds()
        assertThat(max[0] - min[0]).isWithin(0.1f).of(0.6f)
    }

    @Test
    fun `shots from above still work`() {
        val mesh = ObjectHull.build(circle(pitch = -20f), settings)
        val (min, max) = mesh.bounds()
        assertThat(max[0] - min[0]).isWithin(0.15f).of(0.6f)
        assertThat(max[2] - min[2]).isWithin(0.15f).of(0.3f)
    }

    @Test
    fun `too few shots give an empty model`() {
        assertThat(ObjectHull.build(circle(3), settings).isEmpty).isTrue()
    }

    @Test
    fun `glb and ply round trip`() {
        val mesh = ObjectHull.build(circle(12), settings)
        val glb = ScanExport.glb(mesh)
        assertThat(glb.size % 4).isEqualTo(0)
        assertThat(String(glb, 0, 4, Charsets.US_ASCII)).isEqualTo("glTF")
        val back = ScanExport.readGlb(glb)!!
        assertThat(back.vertexCount).isEqualTo(mesh.vertexCount)
        assertThat(back.indices).isEqualTo(mesh.indices)
        assertThat(back.positions).isEqualTo(mesh.positions)
        val ply = ScanExport.ply(mesh)
        assertThat(String(ply, 0, 3, Charsets.US_ASCII)).isEqualTo("ply")
    }

    @Test
    fun `object mode tags are read`() {
        val tag = ObjectShotTag.parse("camoron-object set=OBJ_20261217_173512 yaw=15 pitch=-20 slot=01 of=24")!!
        assertThat(tag.setId).isEqualTo("OBJ_20261217_173512")
        assertThat(tag.yawDegrees).isEqualTo(15f)
        assertThat(tag.pitchDegrees).isEqualTo(-20f)
        assertThat(tag.slot).isEqualTo(1)
        assertThat(tag.of).isEqualTo(24)
        assertThat(ObjectShotTag.parse("ASCII\u0000\u0000\u0000hello")).isNull()
        assertThat(ObjectShotTag.parse(null)).isNull()
        assertThat(ObjectShotTag.parse("ASCII\u0000\u0000\u0000camoron-object set=A yaw=30 pitch=0 slot=02 of=24")?.yawDegrees).isEqualTo(30f)
    }

    @Test
    fun `only the central object is kept`() {
        val w = 20; val h = 10
        val mask = FloatArray(w * h)
        for (y in 3..6) for (x in 8..11) mask[y * w + x] = 1f // middle
        for (y in 0..9) for (x in 0..1) mask[y * w + x] = 1f // a bigger strip at the edge
        val kept = ScanMath.keepCentralObject(mask, w, h)
        assertThat(kept[5 * w + 10]).isEqualTo(1f)
        assertThat(kept[5 * w + 0]).isEqualTo(0f)
        assertThat(ScanMath.keepCentralObject(FloatArray(w * h), w, h).all { it == 0f }).isTrue()
    }

    @Test
    fun `coverage counts filled slots`() {
        assertThat(ScanMath.coverage(List(24) { it * 15f })).isEqualTo(1f)
        assertThat(ScanMath.coverage(List(12) { it * 15f })).isEqualTo(0.5f)
        assertThat(ScanMath.coverage(listOf(-15f, 345f))).isWithin(1e-6f).of(1f / 24)
    }

    private companion object {
        const val RED = 0xFFE03020.toInt()
        const val BLUE = 0xFF2040E0.toInt()
        const val GREY = 0xFF808080.toInt()
    }
}
