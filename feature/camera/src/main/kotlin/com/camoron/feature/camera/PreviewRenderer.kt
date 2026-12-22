package com.camoron.feature.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import com.camoron.core.common.DiagnosticLog
import com.camoron.domain.model.PixelSize
import com.camoron.domain.portrait.PortraitMatte
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Draws the photo viewfinder on the GPU: the camera streams into a texture here, and every frame
 * is drawn onto the screen's [output] surface. Outside Portrait the frame is drawn as it is.
 *
 * In Portrait every frame is built here, whole: the subject sharp and the background blurred, both
 * from that same frame at full resolution. The old live blur laid a small blurred copy of an
 * older frame over the live picture with a hole cut for the subject, so whatever moved showed
 * sharp blocks and smeared edges (Raja's samples, 22 Dec 2026). Per frame:
 *
 * 1. Matte, at half size: which pixels stay sharp, from the models' small mask snapped to the
 *    edges of this frame (joint bilateral upsampling, the same sums as [PortraitMatte]).
 * 2. Background, at quarter size: the frame weighted by how much is background, so the subject's
 *    colours never spread into the blur, with bright spots lifted a little as a lens's bokeh is.
 * 3. Blur: two rounds of a wide Gaussian across and down.
 * 4. The screen: the sharp frame over the blurred background, through the matte.
 *
 * The models get their small copies of the frame from here too ([grab]). All GL work runs on one
 * thread of its own; the public methods may be called from any thread.
 */
internal class PreviewRenderer(private val output: Surface) {

    private val thread = HandlerThread("CamoronPreview").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var screen: EGLSurface = EGL14.EGL_NO_SURFACE

    private var cameraTexture = 0
    private var input: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val texMatrix = FloatArray(16)

    private var plain = 0
    private var matteProgram = 0
    private var prepProgram = 0
    private var blurProgram = 0
    private var finalProgram = 0

    private var maskTexture = 0
    private var guideTexture = 0
    private var maskSize = PixelSize(0, 0)
    private var hasMask = false

    private val matte = Target()
    private val blurA = Target()
    private val blurB = Target()
    private val grabTarget = Target()

    private val quad = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val uv = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    private var reportedError = false

    @Volatile
    private var portrait = false

    /** Blur radius as a share of the picture's long side; see [setBlur]. */
    @Volatile
    private var blurShare = 0f

    /** A new subject waiting to be uploaded on the GL thread, or [CLEAR]. */
    @Volatile
    private var pendingSubject: Subject? = null

    @Volatile
    private var pendingGrab: Grab? = null

    /** How far the blur is faded in (0 to 1), so it never pops on or off. */
    private var amount = 0f
    private var lastFrameNs = 0L

    /** Called on the GL thread after each frame: how long it took and whether the blur showed. */
    @Volatile
    var onFrame: ((nanos: Long, blurred: Boolean) -> Unit)? = null

    private class Subject(val mask: ByteArray, val guide: ByteArray, val width: Int, val height: Int)

    private class Grab(val longSide: Int, val callback: (IntArray, Int, Int) -> Unit)

    /** An offscreen picture: a texture with a framebuffer drawing into it. */
    private class Target {
        var texture = 0
        var framebuffer = 0
        var width = 0
        var height = 0
    }

    /** Sets up GL and returns the surface the camera should stream into, at [size]. */
    fun start(size: PixelSize): Surface = onGlThread {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No EGL config" }
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        screen = windowSurface(output)
        makeCurrent()

        plain = buildProgram(VERTEX_SHADER, PLAIN_SHADER)
        matteProgram = buildProgram(VERTEX_SHADER, MATTE_SHADER)
        prepProgram = buildProgram(VERTEX_SHADER, PREP_SHADER)
        blurProgram = buildProgram(VERTEX_SHADER, BLUR_SHADER)
        finalProgram = buildProgram(VERTEX_SHADER, FINAL_SHADER)

        cameraTexture = newTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_LINEAR)
        // The models' mask and the frame it was made from are read cell by cell.
        maskTexture = newTexture(GLES20.GL_TEXTURE_2D, GLES20.GL_NEAREST)
        guideTexture = newTexture(GLES20.GL_TEXTURE_2D, GLES20.GL_NEAREST)

        val texture = SurfaceTexture(cameraTexture).apply {
            setDefaultBufferSize(size.width, size.height)
            setOnFrameAvailableListener({ drawFrame() }, handler)
        }
        input = texture
        Surface(texture).also { inputSurface = it }
    }

    /** The camera's stream changed size (a new picture shape). */
    fun resize(size: PixelSize) = handler.post { input?.setDefaultBufferSize(size.width, size.height) }

    /** Portrait on or off; off draws the picture as it is. */
    fun setPortrait(on: Boolean) {
        portrait = on
        if (!on) clearSubject()
    }

    /** How soft the background is: the blur's radius as a share of the picture's long side. */
    fun setBlur(share: Float) {
        blurShare = share.coerceAtLeast(0f)
    }

    /**
     * The models' [mask] ([width]×[height], 1 keep sharp, upright, top row first) and [pixels],
     * the frame (ARGB, the same size) it was made from, which the matte matches colours against.
     */
    fun setSubject(mask: FloatArray, pixels: IntArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || mask.size < width * height || pixels.size < width * height) return
        val guide = ByteArray(width * height * 4)
        for (i in 0 until width * height) {
            val c = pixels[i]
            guide[i * 4] = (c shr 16).toByte()
            guide[i * 4 + 1] = (c shr 8).toByte()
            guide[i * 4 + 2] = c.toByte()
            guide[i * 4 + 3] = -1
        }
        pendingSubject = Subject(PortraitMatte.bytes(mask, width, height), guide, width, height)
    }

    /** Nothing to keep sharp: the blur fades out. */
    fun clearSubject() {
        pendingSubject = CLEAR
    }

    /**
     * A small upright copy of the next frame, [longSide] pixels on its long side, for the models:
     * [callback] gets its ARGB pixels, width and height, on the GL thread (hand the work on).
     */
    fun grab(longSide: Int, callback: (IntArray, Int, Int) -> Unit) {
        pendingGrab = Grab(longSide, callback)
    }

    fun release() {
        runCatching {
            onGlThread {
                input?.setOnFrameAvailableListener(null)
                for (t in listOf(matte, blurA, blurB, grabTarget)) freeTarget(t)
                GLES20.glDeleteTextures(3, intArrayOf(cameraTexture, maskTexture, guideTexture), 0)
                for (p in listOf(plain, matteProgram, prepProgram, blurProgram, finalProgram)) if (p != 0) GLES20.glDeleteProgram(p)
                if (screen != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, screen)
                screen = EGL14.EGL_NO_SURFACE
                input?.release()
                inputSurface?.release()
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                context = EGL14.EGL_NO_CONTEXT
                EGL14.eglReleaseThread()
            }
        }.onFailure { DiagnosticLog.record(TAG, "Couldn't release the preview renderer", it) }
        thread.quitSafely()
    }

    /** GL thread, for every camera frame. */
    private fun drawFrame() {
        val texture = input ?: return
        val started = System.nanoTime()
        var blurred = false
        try {
            makeCurrent()
            texture.updateTexImage()
            texture.getTransformMatrix(texMatrix)
            val out = surfaceSize() ?: return
            // The picture the right way up: the camera's buffer turned a quarter turn, or not.
            val turned = abs(texMatrix[0]) < 0.5f
            val content = if (turned) PixelSize(out.height, out.width) else out

            takeSubject()
            pendingGrab?.let {
                pendingGrab = null
                grabFrame(it, content)
            }

            val dt = if (lastFrameNs == 0L) 0f else (started - lastFrameNs) / 1_000_000f
            lastFrameNs = started
            val want = if (portrait && hasMask) 1f else 0f
            val fadeMs = if (want > amount) FADE_IN_MS else FADE_OUT_MS
            amount = if (dt <= 0f) want else (amount + (want - amount).coerceIn(-dt / fadeMs, dt / fadeMs))

            if (amount > 0f && hasMask) {
                drawPortrait(out, content)
                blurred = true
            } else {
                drawPlain(out)
            }
            EGL14.eglSwapBuffers(display, screen)
        } catch (e: RuntimeException) {
            if (!reportedError) DiagnosticLog.record(TAG, "Couldn't draw a preview frame", e)
            reportedError = true
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
        onFrame?.invoke(System.nanoTime() - started, blurred)
    }

    private fun takeSubject() {
        val subject = pendingSubject ?: return
        pendingSubject = null
        if (subject === CLEAR) {
            hasMask = false
            return
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexture)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, subject.width, subject.height, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(subject.mask),
        )
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, guideTexture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, subject.width, subject.height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(subject.guide),
        )
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        maskSize = PixelSize(subject.width, subject.height)
        hasMask = true
    }

    private fun drawPlain(out: PixelSize) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, out.width, out.height)
        use(plain)
        bindCamera(plain, 0)
        drawQuad(plain)
    }

    private fun drawPortrait(out: PixelSize, content: PixelSize) {
        ensure(matte, content.width / 2, content.height / 2)
        ensure(blurA, content.width / BLUR_SCALE, content.height / BLUR_SCALE)
        ensure(blurB, blurA.width, blurA.height)

        // 1. The matte.
        into(matte)
        use(matteProgram)
        bindCamera(matteProgram, 0)
        bind2d(matteProgram, "uMask", maskTexture, 1)
        bind2d(matteProgram, "uGuide", guideTexture, 2)
        GLES20.glUniform2f(uniform(matteProgram, "uMaskSize"), maskSize.width.toFloat(), maskSize.height.toFloat())
        drawQuad(matteProgram)

        // 2. The background, weighted, at quarter size.
        into(blurA)
        use(prepProgram)
        bindCamera(prepProgram, 0)
        bind2d(prepProgram, "uMatte", matte.texture, 1)
        // Four taps a quarter-size pixel apart average the full-size pixels under it.
        GLES20.glUniform2f(uniform(prepProgram, "uOffset"), 0.25f / blurA.width, 0.25f / blurA.height)
        GLES20.glUniform1f(uniform(prepProgram, "uGlow"), GLOW)
        drawQuad(prepProgram)

        // 3. The blur: radius in quarter-size pixels, two rounds (see BLUR_SPREAD).
        val radius = max(content.width, content.height) * blurShare * BLUR_SPREAD / BLUR_SCALE
        val step = radius / BLUR_TAPS
        repeat(BLUR_ROUNDS) {
            blurPass(blurA, blurB, step / blurA.width, 0f)
            blurPass(blurB, blurA, 0f, step / blurA.height)
        }

        // 4. The screen.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, out.width, out.height)
        use(finalProgram)
        bindCamera(finalProgram, 0)
        bind2d(finalProgram, "uMatte", matte.texture, 1)
        bind2d(finalProgram, "uBlur", blurA.texture, 2)
        GLES20.glUniform1f(uniform(finalProgram, "uAmount"), amount)
        drawQuad(finalProgram)
    }

    private fun blurPass(from: Target, to: Target, dx: Float, dy: Float) {
        into(to)
        use(blurProgram)
        bind2d(blurProgram, "uSrc", from.texture, 0)
        GLES20.glUniform2f(uniform(blurProgram, "uDir"), dx, dy)
        drawQuad(blurProgram)
    }

    /** Draws the frame small and upright, reads it back and hands it to the models. */
    private fun grabFrame(grab: Grab, content: PixelSize) {
        val scale = grab.longSide.toFloat() / max(content.width, content.height)
        val w = max(1, (content.width * scale).roundToInt())
        val h = max(1, (content.height * scale).roundToInt())
        ensure(grabTarget, w, h)
        into(grabTarget)
        use(plain)
        bindCamera(plain, 0)
        drawQuad(plain)
        val buffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
        val bytes = ByteArray(w * h * 4)
        buffer.get(bytes)
        // GL's rows run bottom to top; the models want the top row first.
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val src = (h - 1 - y) * w * 4
            val dst = y * w
            for (x in 0 until w) {
                val p = src + x * 4
                pixels[dst + x] = (0xFF shl 24) or ((bytes[p].toInt() and 0xFF) shl 16) or
                    ((bytes[p + 1].toInt() and 0xFF) shl 8) or (bytes[p + 2].toInt() and 0xFF)
            }
        }
        grab.callback(pixels, w, h)
    }

    private fun into(target: Target) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.framebuffer)
        GLES20.glViewport(0, 0, target.width, target.height)
    }

    /** Makes [target] [w]×[h] (at least 1×1), reusing it when it already is. */
    private fun ensure(target: Target, w: Int, h: Int) {
        val width = max(1, w)
        val height = max(1, h)
        if (target.texture != 0 && target.width == width && target.height == height) return
        freeTarget(target)
        target.texture = newTexture(GLES20.GL_TEXTURE_2D, GLES20.GL_LINEAR)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        target.framebuffer = IntArray(1).also { GLES20.glGenFramebuffers(1, it, 0) }[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.framebuffer)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, target.texture, 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "Framebuffer incomplete: 0x${Integer.toHexString(status)}" }
        target.width = width
        target.height = height
    }

    private fun freeTarget(target: Target) {
        if (target.framebuffer != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(target.framebuffer), 0)
        if (target.texture != 0) GLES20.glDeleteTextures(1, intArrayOf(target.texture), 0)
        target.framebuffer = 0
        target.texture = 0
        target.width = 0
        target.height = 0
    }

    private fun newTexture(kind: Int, filter: Int): Int {
        val id = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        GLES20.glBindTexture(kind, id)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return id
    }

    private fun use(program: Int) {
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(uniform(program, "uTexMatrix"), 1, false, texMatrix, 0)
    }

    private fun bindCamera(program: Int, unit: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES20.glUniform1i(uniform(program, "uCam"), unit)
    }

    private fun bind2d(program: Int, name: String, texture: Int, unit: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(uniform(program, name), unit)
    }

    private fun drawQuad(program: Int) {
        val aPos = GLES20.glGetAttribLocation(program, "aPos")
        val aUv = GLES20.glGetAttribLocation(program, "aUv")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    private val uniforms = HashMap<Long, Int>()

    private fun uniform(program: Int, name: String): Int =
        uniforms.getOrPut((program.toLong() shl 32) or (name.hashCode().toLong() and 0xFFFFFFFFL)) { GLES20.glGetUniformLocation(program, name) }

    private val queried = IntArray(1)

    private fun surfaceSize(): PixelSize? {
        if (!EGL14.eglQuerySurface(display, screen, EGL14.EGL_WIDTH, queried, 0)) return null
        val width = queried[0]
        if (!EGL14.eglQuerySurface(display, screen, EGL14.EGL_HEIGHT, queried, 0)) return null
        val height = queried[0]
        return if (width > 0 && height > 0) PixelSize(width, height) else null
    }

    private fun windowSurface(surface: Surface): EGLSurface {
        repeat(SURFACE_ATTEMPTS) { attempt ->
            val egl = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (egl != null && egl != EGL14.EGL_NO_SURFACE) return egl
            if (attempt < SURFACE_ATTEMPTS - 1) SystemClock.sleep(SURFACE_RETRY_MS)
        }
        error("eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
    }

    private fun makeCurrent() {
        check(EGL14.eglMakeCurrent(display, screen, screen, context)) { "eglMakeCurrent failed" }
    }

    private fun buildProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compile(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        check(status[0] == GLES20.GL_TRUE) { "Shader link failed: ${GLES20.glGetProgramInfoLog(program)}" }
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    private fun <T> onGlThread(block: () -> T): T {
        val task = FutureTask(block)
        check(handler.post(task)) { "Preview renderer has stopped" }
        return try {
            task.get(GL_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    companion object {
        private const val TAG = "PreviewRenderer"
        private const val SURFACE_ATTEMPTS = 10
        private const val SURFACE_RETRY_MS = 50L
        private const val GL_TIMEOUT_S = 5L
        private val CLEAR = Subject(ByteArray(0), ByteArray(0), 0, 0)

        /** The background is blurred at this fraction of the picture's size. */
        private const val BLUR_SCALE = 4
        private const val BLUR_TAPS = 8
        private const val BLUR_ROUNDS = 2
        /**
         * Two rounds of a Gaussian a radius wide come out about as soft as the photo's blur
         * ([com.camoron.data.processing.PortraitMath]'s three box blurs) at the same radius.
         */
        private const val BLUR_SPREAD = 0.82f
        /** How much brighter than the rest bright spots of the background weigh, as a lens's bokeh. */
        private const val GLOW = 1.5f
        private const val FADE_IN_MS = 150f
        private const val FADE_OUT_MS = 90f

        /** Blur radius as a share of the long side at the usual f/1.8; the photo uses the same. */
        const val BLUR_SHARE = 0.012f

        private fun floats(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(values)
                position(0)
            }

        private const val VERTEX_SHADER = """
            attribute vec4 aPos;
            attribute vec4 aUv;
            varying vec2 vUv;
            void main() {
                gl_Position = aPos;
                vUv = aUv.xy;
            }
        """

        /** Shared head of the fragment shaders: the camera, sampled at an upright position. */
        private const val HEAD = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform samplerExternalOES uCam;
            uniform mat4 uTexMatrix;
            vec3 cam(vec2 p) { return texture2D(uCam, (uTexMatrix * vec4(p, 0.0, 1.0)).xy).rgb; }
        """

        private const val PLAIN_SHADER = HEAD + """
            void main() { gl_FragColor = vec4(cam(vUv), 1.0); }
        """

        /** [PortraitMatte.upsample], cell for cell: RADIUS 2, SIGMA_SPACE 1.2, SIGMA_COLOUR 0.12, firm 0.3 to 0.7. */
        private const val MATTE_SHADER = HEAD + """
            uniform sampler2D uMask;
            uniform sampler2D uGuide;
            uniform vec2 uMaskSize;
            void main() {
                vec3 c = cam(vUv);
                // The mask's rows run top to bottom.
                vec2 m = vec2(vUv.x, 1.0 - vUv.y) * uMaskSize - 0.5;
                vec2 centre = floor(m + 0.5);
                float sum = 0.0;
                float total = 0.0;
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        vec2 q = centre + vec2(float(dx), float(dy));
                        vec2 s = q - m;
                        vec2 at = (clamp(q, vec2(0.0), uMaskSize - 1.0) + 0.5) / uMaskSize;
                        vec3 d = c - texture2D(uGuide, at).rgb;
                        float w = exp(-dot(s, s) * 0.347222 - dot(d, d) * 34.722222);
                        sum += texture2D(uMask, at).r * w;
                        total += w;
                    }
                }
                float v = total > 0.000001 ? sum / total : texture2D(uMask, (clamp(centre, vec2(0.0), uMaskSize - 1.0) + 0.5) / uMaskSize).r;
                gl_FragColor = vec4(smoothstep(0.3, 0.7, v), 0.0, 0.0, 1.0);
            }
        """

        /**
         * The background weighted by how much each pixel is background (premultiplied), so the
         * blur never takes the subject's colours; bright spots weigh more, kept under 1 for 8 bits.
         */
        private const val PREP_SHADER = HEAD + """
            uniform sampler2D uMatte;
            uniform vec2 uOffset;
            uniform float uGlow;
            vec4 tap(vec2 p) {
                vec3 c = cam(p);
                float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
                float w = (1.0 - texture2D(uMatte, p).r) * (1.0 + uGlow * smoothstep(0.6, 1.0, l)) / (1.0 + uGlow);
                return vec4(c * w, w);
            }
            void main() {
                gl_FragColor = 0.25 * (tap(vUv + vec2(-uOffset.x, -uOffset.y)) + tap(vUv + vec2(uOffset.x, -uOffset.y))
                    + tap(vUv + vec2(-uOffset.x, uOffset.y)) + tap(vUv + vec2(uOffset.x, uOffset.y)));
            }
        """

        private const val BLUR_SHADER = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uSrc;
            uniform vec2 uDir;
            void main() {
                vec4 sum = vec4(0.0);
                float total = 0.0;
                for (int i = -8; i <= 8; i++) {
                    float x = float(i) / 8.0;
                    float w = exp(-2.0 * x * x);
                    sum += texture2D(uSrc, vUv + uDir * float(i)) * w;
                    total += w;
                }
                gl_FragColor = sum / total;
            }
        """

        private const val FINAL_SHADER = HEAD + """
            uniform sampler2D uMatte;
            uniform sampler2D uBlur;
            uniform float uAmount;
            void main() {
                vec3 sharp = cam(vUv);
                float m = mix(1.0, texture2D(uMatte, vUv).r, uAmount);
                vec4 b = texture2D(uBlur, vUv);
                // Deep inside the subject there is no background to show; it is sharp there anyway.
                vec3 back = b.a > 0.02 ? b.rgb / b.a : sharp;
                gl_FragColor = vec4(mix(clamp(back, 0.0, 1.0), sharp, m), 1.0);
            }
        """
    }
}
