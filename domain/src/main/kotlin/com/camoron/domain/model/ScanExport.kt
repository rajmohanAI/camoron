package com.camoron.domain.model

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Writes a [ScanMesh] as files other apps open: binary glTF (.glb) and PLY. */
object ScanExport {

    const val GLB_MIME = "model/gltf-binary"
    const val PLY_MIME = "application/octet-stream"

    /**
     * A .glb (glTF 2.0, one file): the format Android's 3D and AR viewers, Blender and the web use.
     * Colours are stored per vertex.
     */
    fun glb(mesh: ScanMesh, name: String = "Camoron 3D scan"): ByteArray {
        val vertexCount = mesh.vertexCount
        val posBytes = vertexCount * 12
        val normBytes = vertexCount * 12
        val colorBytes = vertexCount * 12
        val indexBytes = mesh.indices.size * 4
        val bin = ByteBuffer.allocate(pad4(posBytes + normBytes + colorBytes + indexBytes)).order(ByteOrder.LITTLE_ENDIAN)
        mesh.positions.forEach(bin::putFloat)
        mesh.normals.forEach(bin::putFloat)
        mesh.colors.forEach { bin.putFloat(it.coerceIn(0f, 1f)) }
        mesh.indices.forEach(bin::putInt)

        val (min, max) = mesh.bounds()
        fun vec(v: FloatArray) = v.joinToString(",", "[", "]") { fmt(it) }
        val safeName = name.replace("\\", "\\\\").replace("\"", "\\\"")
        val json = """
            {"asset":{"version":"2.0","generator":"Camoron 3D Scanner"},
            "scene":0,"scenes":[{"nodes":[0]}],
            "nodes":[{"mesh":0,"name":"$safeName"}],
            "materials":[{"name":"scan","pbrMetallicRoughness":{"baseColorFactor":[1,1,1,1],"metallicFactor":0,"roughnessFactor":0.9}}],
            "meshes":[{"name":"$safeName","primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"COLOR_0":2},"indices":3,"material":0,"mode":4}]}],
            "buffers":[{"byteLength":${bin.capacity()}}],
            "bufferViews":[
              {"buffer":0,"byteOffset":0,"byteLength":$posBytes,"target":34962},
              {"buffer":0,"byteOffset":$posBytes,"byteLength":$normBytes,"target":34962},
              {"buffer":0,"byteOffset":${posBytes + normBytes},"byteLength":$colorBytes,"target":34962},
              {"buffer":0,"byteOffset":${posBytes + normBytes + colorBytes},"byteLength":$indexBytes,"target":34963}],
            "accessors":[
              {"bufferView":0,"componentType":5126,"count":$vertexCount,"type":"VEC3","min":${vec(min)},"max":${vec(max)}},
              {"bufferView":1,"componentType":5126,"count":$vertexCount,"type":"VEC3"},
              {"bufferView":2,"componentType":5126,"count":$vertexCount,"type":"VEC3"},
              {"bufferView":3,"componentType":5125,"count":${mesh.indices.size},"type":"SCALAR"}]}
        """.trimIndent().replace("\n", "")
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val jsonLength = pad4(jsonBytes.size)
        val total = 12 + 8 + jsonLength + 8 + bin.capacity()
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67) // "glTF"
        out.putInt(2)
        out.putInt(total)
        out.putInt(jsonLength)
        out.putInt(0x4E4F534A) // "JSON"
        out.put(jsonBytes)
        repeat(jsonLength - jsonBytes.size) { out.put(' '.code.toByte()) }
        out.putInt(bin.capacity())
        out.putInt(0x004E4942) // "BIN\0"
        out.put(bin.array())
        return out.array()
    }

    /** A binary PLY with a colour per vertex: what MeshLab, CloudCompare and 3D printing tools read. */
    fun ply(mesh: ScanMesh): ByteArray {
        val header = buildString {
            append("ply\nformat binary_little_endian 1.0\ncomment Camoron 3D Scanner\n")
            append("element vertex ${mesh.vertexCount}\n")
            append("property float x\nproperty float y\nproperty float z\n")
            append("property float nx\nproperty float ny\nproperty float nz\n")
            append("property uchar red\nproperty uchar green\nproperty uchar blue\n")
            append("element face ${mesh.triangleCount}\n")
            append("property list uchar int vertex_indices\nend_header\n")
        }.toByteArray(Charsets.US_ASCII)
        val body = ByteBuffer.allocate(mesh.vertexCount * 27 + mesh.triangleCount * 13).order(ByteOrder.LITTLE_ENDIAN)
        for (v in 0 until mesh.vertexCount) {
            for (a in 0..2) body.putFloat(mesh.positions[v * 3 + a])
            for (a in 0..2) body.putFloat(mesh.normals[v * 3 + a])
            for (a in 0..2) body.put((mesh.colors[v * 3 + a].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
        }
        for (t in 0 until mesh.triangleCount) {
            body.put(3)
            for (a in 0..2) body.putInt(mesh.indices[t * 3 + a])
        }
        return ByteArrayOutputStream(header.size + body.capacity()).apply {
            write(header)
            write(body.array())
        }.toByteArray()
    }

    /** Reads back a .glb that [glb] wrote, for showing a saved model again. Null if it isn't one. */
    fun readGlb(bytes: ByteArray): ScanMesh? = runCatching {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != 0x46546C67) return null
        buf.int // version
        buf.int // length
        val jsonLength = buf.int
        if (buf.int != 0x4E4F534A) return null
        val json = String(bytes, buf.position(), jsonLength, Charsets.UTF_8)
        buf.position(buf.position() + jsonLength)
        buf.int // bin length
        if (buf.int != 0x004E4942) return null
        val binStart = buf.position()
        val counts = Regex("\"count\":(\\d+)").findAll(json).map { it.groupValues[1].toInt() }.toList()
        val offsets = Regex("\"byteOffset\":(\\d+)").findAll(json).map { it.groupValues[1].toInt() }.toList()
        if (counts.size < 4 || offsets.size < 4) return null
        val vertices = counts[0]
        fun floats(view: Int, n: Int): FloatArray {
            val b = ByteBuffer.wrap(bytes, binStart + offsets[view], n * 4).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(n) { b.float }
        }
        val idx = ByteBuffer.wrap(bytes, binStart + offsets[3], counts[3] * 4).order(ByteOrder.LITTLE_ENDIAN)
        ScanMesh(
            positions = floats(0, vertices * 3),
            normals = floats(1, vertices * 3),
            colors = floats(2, vertices * 3),
            indices = IntArray(counts[3]) { idx.int },
        )
    }.getOrNull()

    private fun pad4(n: Int) = (n + 3) and 3.inv()

    private fun fmt(v: Float): String = if (v.isFinite()) v.toString() else "0"
}
