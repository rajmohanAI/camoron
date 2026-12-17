package com.camoron.feature.editor

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.camoron.domain.model.ScanMesh
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max

/**
 * Shows a scanned model lit from above, turning slowly until touched: drag to turn it, pinch to
 * zoom.
 */
@Composable
internal fun ModelViewer(mesh: ScanMesh, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val renderer = remember(mesh) { ModelRenderer(mesh) }
    // The renderer is set before the view can be resumed, as GLSurfaceView requires.
    val view = remember(context, renderer) { newSurface(context, renderer) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, view) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Box(
        modifier.pointerInput(renderer) {
            detectTransformGestures { _, pan, zoom, _ ->
                renderer.touch(pan.x / size.width * 360f, pan.y / size.height * 180f, zoom)
            }
        },
    ) {
        AndroidView(
            factory = { view },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private fun newSurface(context: Context, renderer: ModelRenderer) = GLSurfaceView(context).apply {
    setEGLContextClientVersion(2)
    setEGLConfigChooser(8, 8, 8, 8, 16, 0)
    setRenderer(renderer)
    renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
}

/** Draws [mesh] with simple light on its vertex colours. */
internal class ModelRenderer(private val mesh: ScanMesh) : GLSurfaceView.Renderer {
    @Volatile private var yaw = 30f
    @Volatile private var pitch = 15f
    @Volatile private var distance = 2.6f
    @Volatile private var touched = false
    private var lastFrame = 0L

    private var program = 0
    private var vertexCount = 0
    private lateinit var vertices: FloatBuffer
    private val projection = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val model = FloatArray(16)
    private val mvp = FloatArray(16)
    private val temp = FloatArray(16)
    private val centre = FloatArray(3)
    private var fit = 1f

    fun touch(dYaw: Float, dPitch: Float, zoom: Float) {
        touched = true
        yaw += dYaw
        pitch = (pitch + dPitch).coerceIn(-85f, 85f)
        distance = (distance / zoom).coerceIn(1.2f, 8f)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.04f, 0.05f, 0.06f, 1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_CULL_FACE)
        program = link(VERTEX_SHADER, FRAGMENT_SHADER)
        // Flattened to one vertex per triangle corner, so OpenGL ES 2 needs no 32-bit index support.
        vertexCount = mesh.indices.size
        vertices = ByteBuffer.allocateDirect(vertexCount * STRIDE_FLOATS * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (index in mesh.indices) {
            vertices.put(mesh.positions, index * 3, 3)
            vertices.put(mesh.normals, index * 3, 3)
            vertices.put(mesh.colors, index * 3, 3)
        }
        vertices.position(0)
        val (min, max) = mesh.bounds()
        for (a in 0..2) centre[a] = (min[a] + max[a]) / 2f
        fit = 2f / max(max[0] - min[0], max(max[1] - min[1], max[2] - min[2])).coerceAtLeast(1e-4f)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        Matrix.perspectiveM(projection, 0, 40f, width.toFloat() / height.coerceAtLeast(1), 0.05f, 50f)
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = SystemClock.elapsedRealtime()
        if (!touched && lastFrame != 0L) yaw += (now - lastFrame) * SPIN_DEGREES_PER_MS
        lastFrame = now
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        if (vertexCount == 0) return

        Matrix.setIdentityM(model, 0)
        Matrix.rotateM(model, 0, pitch, 1f, 0f, 0f)
        Matrix.rotateM(model, 0, yaw, 0f, 1f, 0f)
        Matrix.scaleM(model, 0, fit, fit, fit)
        Matrix.translateM(model, 0, -centre[0], -centre[1], -centre[2])
        Matrix.setLookAtM(viewMatrix, 0, 0f, 0f, distance, 0f, 0f, 0f, 0f, 1f, 0f)
        Matrix.multiplyMM(temp, 0, viewMatrix, 0, model, 0)
        Matrix.multiplyMM(mvp, 0, projection, 0, temp, 0)

        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMvp"), 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uModel"), 1, false, model, 0)
        val stride = STRIDE_FLOATS * 4
        bind("aPos", 0, stride)
        bind("aNormal", 3, stride)
        bind("aColor", 6, stride)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, vertexCount)
    }

    private fun bind(name: String, offset: Int, stride: Int) {
        val location = GLES20.glGetAttribLocation(program, name)
        if (location < 0) return
        vertices.position(offset)
        GLES20.glEnableVertexAttribArray(location)
        GLES20.glVertexAttribPointer(location, 3, GLES20.GL_FLOAT, false, stride, vertices)
    }

    private fun link(vertex: String, fragment: String): Int {
        fun compile(type: Int, source: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, source)
            GLES20.glCompileShader(it)
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, compile(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(it, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(it)
        }
    }

    private companion object {
        const val STRIDE_FLOATS = 9
        const val SPIN_DEGREES_PER_MS = 0.02f

        val VERTEX_SHADER = """
            uniform mat4 uMvp;
            uniform mat4 uModel;
            attribute vec3 aPos;
            attribute vec3 aNormal;
            attribute vec3 aColor;
            varying vec3 vColor;
            void main() {
                vec3 n = normalize((uModel * vec4(aNormal, 0.0)).xyz);
                float light = 0.55 + 0.45 * max(dot(n, normalize(vec3(0.3, 0.8, 0.6))), 0.0);
                vColor = aColor * light;
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """.trimIndent()

        val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec3 vColor;
            void main() {
                gl_FragColor = vec4(vColor, 1.0);
            }
        """.trimIndent()
    }
}
