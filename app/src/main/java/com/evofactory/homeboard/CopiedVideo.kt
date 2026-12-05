package com.evofactory.homeboard

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

private const val TAG = "CopiedVideo"

// A frame larger than this is shrunk when copied: no tile is wider
private const val MAX_COPY_WIDTH = 1920

/**
 * The OpenGL thread and context that every [CopiedVideo] shares, for as long as the app runs.
 */
private object VideoCopyEngine {
    private val thread = HandlerThread(TAG).apply { start() }
    val gl = Handler(thread.looper)
    var ready = false
    var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    var context: EGLContext = EGL14.EGL_NO_CONTEXT
    var config: EGLConfig? = null
    var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    var copyProgram = 0
    // Reads the frames' YUV values and converts them itself; 0 where the GPU can't (no EXT_YUV_target)
    var yuvProgram = 0
    var showProgram = 0
    lateinit var quad: FloatBuffer

    init {
        gl.post { setUp() }
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return fail("eglInitialize")
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            // EGL_OPENGL_ES3_BIT
            EGL14.EGL_RENDERABLE_TYPE, 0x40,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0) return fail("eglChooseConfig (no OpenGL ES 3 configuration)")
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) return fail("eglCreateContext")
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        makeCurrent(pbuffer)
        copyProgram = program(COPY_VERTEX, COPY_FRAGMENT) ?: return
        if (YuvConversion.supported()) yuvProgram = program(YuvConversion.VERTEX, YuvConversion.FRAGMENT) ?: 0
        AppLog.i(TAG, if (yuvProgram != 0) "Frames converted from YUV by HomeBoard" else "Frames converted from YUV by the GPU: no EXT_YUV_target")
        showProgram = program(SHOW_VERTEX, SHOW_FRAGMENT) ?: return
        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }
        ready = true
        AppLog.i(TAG, "OpenGL ES ${GLES30.glGetString(GLES30.GL_VERSION)} on ${GLES30.glGetString(GLES30.GL_RENDERER)}")
    }

    private fun fail(step: String) {
        AppLog.e(TAG, "Camera pictures drawn by the GPU can't be copied: $step failed with EGL error 0x${Integer.toHexString(EGL14.eglGetError())}")
    }

    fun makeCurrent(surface: EGLSurface) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            AppLog.e(TAG, "eglMakeCurrent failed with EGL error 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    private fun program(vertex: String, fragment: String): Int? {
        fun shader(type: Int, source: String): Int? {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                AppLog.e(TAG, "A shader didn't compile: ${GLES30.glGetShaderInfoLog(shader)}")
                return null
            }
            return shader
        }
        val v = shader(GLES30.GL_VERTEX_SHADER, vertex) ?: return null
        val f = shader(GLES30.GL_FRAGMENT_SHADER, fragment) ?: return null
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, v)
        GLES30.glAttachShader(program, f)
        GLES30.glBindAttribLocation(program, 0, "aPos")
        GLES30.glLinkProgram(program)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            AppLog.e(TAG, "Shaders didn't link: ${GLES30.glGetProgramInfoLog(program)}")
            return null
        }
        return program
    }

    fun bindQuad() {
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad)
    }
}

/**
 * A camera picture drawn by the GPU without the GPU ever drawing the decoder's own buffers: the player
 * decodes into [surface], each frame is copied once, the moment it comes, into a texture of its own (with
 * mipmaps, so it shrinks smoothly), and that copy is drawn into the [TextureView] this listens to.
 *
 * A TextureView fed by the decoder directly reads the decoder's buffer again whenever the window draws,
 * long after the frame came; on the Kitchen TV that sometimes showed another camera's frame of the same
 * size, or a flash of a wrong one (2026-11-06 and 2026-12-05). The parallax screensaver, drawn this way,
 * never did.
 */
class CopiedVideo(private val name: String) : VideoSink, TextureView.SurfaceTextureListener {
    private val engine = VideoCopyEngine
    private val surfaceTexture = SurfaceTexture(false)
    override val surface = Surface(surfaceTexture)
    private var external = 0
    private var framebuffer = 0
    private var texture = 0
    private var width = 0
    private var height = 0
    private var attached = false
    private var hasFrame = false
    private var released = false
    private val matrix = FloatArray(16)
    @Volatile private var sourceWidth = 0
    @Volatile private var sourceHeight = 0

    private val watch = FrameWatch(name)
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outW = 0
    private var outH = 0

    init {
        surfaceTexture.setOnFrameAvailableListener({ onFrame() }, engine.gl)
    }

    override fun setSourceSize(width: Int, height: Int) {
        sourceWidth = width
        sourceHeight = height
    }

    private fun attach(): Boolean {
        if (attached) return true
        if (!engine.ready || released) return false
        engine.makeCurrent(current())
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        external = ids[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, external)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        surfaceTexture.attachToGLContext(external)
        attached = true
        return true
    }

    private fun current() = if (window != EGL14.EGL_NO_SURFACE) window else engine.pbuffer

    private fun onFrame() {
        if (!attach()) return
        engine.makeCurrent(current())
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(matrix)
        watch.tagged(if (Build.VERSION.SDK_INT >= 33) surfaceTexture.dataSpace else 0)
        val w0 = if (sourceWidth > 0) sourceWidth else 1280
        val h0 = if (sourceHeight > 0) sourceHeight else 720
        val scale = if (w0 > MAX_COPY_WIDTH) MAX_COPY_WIDTH.toFloat() / w0 else 1f
        val w = (w0 * scale).roundToInt()
        val h = (h0 * scale).roundToInt()
        if (w != width || h != height) allocate(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glDisable(GLES30.GL_BLEND)
        engine.bindQuad()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, external)
        YuvConversion.use(engine.copyProgram, engine.yuvProgram, matrix, if (Build.VERSION.SDK_INT >= 33) surfaceTexture.dataSpace else 0, h0, name)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        watch.copied()
        hasFrame = true
        show()
    }

    // The latest copy, over the whole view: the view already has the picture's shape
    private fun show() {
        if (window == EGL14.EGL_NO_SURFACE || !hasFrame) return
        engine.makeCurrent(window)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outW, outH)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(engine.showProgram)
        engine.bindQuad()
        GLES30.glUniform1i(GLES30.glGetUniformLocation(engine.showProgram, "uTex"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        if (!EGL14.eglSwapBuffers(engine.display, window)) {
            AppLog.w(TAG, "Camera $name: eglSwapBuffers failed with EGL error 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    private fun allocate(w: Int, h: Int) {
        if (texture != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
        }
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        texture = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val levels = floor(ln(max(w, h).toDouble()) / ln(2.0)).toInt() + 1
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, levels, GLES30.GL_RGBA8, w, h)
        GLES30.glGenFramebuffers(1, ids, 0)
        framebuffer = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) AppLog.e(TAG, "Camera $name: its ${w}×$h frame copy can't be drawn into (framebuffer status 0x${Integer.toHexString(status)})")
        width = w
        height = h
        watch.attach(texture, levels, w, h)
        AppLog.i(TAG, "Camera $name: frames copied at ${w}×$h")
    }

    override fun copy(width: Int, height: Int, handler: Handler, onCopied: (Bitmap?) -> Unit) {
        engine.gl.post {
            if (!hasFrame || released) {
                handler.post { onCopied(null) }
                return@post
            }
            engine.makeCurrent(current())
            val pixels = ByteBuffer.allocateDirect(this.width * this.height * 4).order(ByteOrder.nativeOrder())
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
            GLES30.glReadPixels(0, 0, this.width, this.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            // Row 0 is the picture's top
            val full = Bitmap.createBitmap(this.width, this.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pixels)
            val copy = if (full.width == width && full.height == height) full else Bitmap.createScaledBitmap(full, width, height, true).also { full.recycle() }
            handler.post { onCopied(copy) }
        }
    }

    // The view it's drawn into, on the main thread

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        engine.gl.post {
            if (!engine.ready || released) return@post
            window = EGL14.eglCreateWindowSurface(engine.display, engine.config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (window == EGL14.EGL_NO_SURFACE) {
                AppLog.e(TAG, "Camera $name: its view can't be drawn into: eglCreateWindowSurface failed with EGL error 0x${Integer.toHexString(EGL14.eglGetError())}")
                return@post
            }
            outW = width
            outH = height
            show()
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        engine.gl.post {
            outW = width
            outH = height
            show()
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        // Not drawing into it any more before it goes
        val done = CountDownLatch(1)
        engine.gl.post {
            dropWindow()
            done.countDown()
        }
        done.await(1, TimeUnit.SECONDS)
        return true
    }

    // The colour tag of each picture this draws into its view, as the view gets it: a change is logged
    private var outputTag = -1
    private var outputTagLogs = 60

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (Build.VERSION.SDK_INT < 33) return
        val tag = surface.dataSpace
        if (tag == outputTag) return
        if (outputTagLogs > 0) {
            outputTagLogs--
            AppLog.i(TAG, "Camera $name: its view got a picture tagged 0x${Integer.toHexString(tag)}" + if (outputTag == -1) "" else ", the one before 0x${Integer.toHexString(outputTag)}")
        }
        outputTag = tag
    }

    private fun dropWindow() {
        if (window == EGL14.EGL_NO_SURFACE) return
        engine.makeCurrent(engine.pbuffer)
        EGL14.eglDestroySurface(engine.display, window)
        window = EGL14.EGL_NO_SURFACE
    }

    /** Once its player has released */
    fun release() {
        engine.gl.post {
            released = true
            dropWindow()
            if (engine.ready) {
                engine.makeCurrent(engine.pbuffer)
                if (texture != 0) GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
                if (framebuffer != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
                watch.free()
                if (attached) surfaceTexture.detachFromGLContext()
                if (external != 0) GLES30.glDeleteTextures(1, intArrayOf(external), 0)
            }
            surface.release()
            surfaceTexture.release()
        }
    }
}

// The copy over the whole view, the picture's top (row 0) at the top
private const val SHOW_VERTEX = """
attribute vec2 aPos;
varying vec2 vUv;
void main() {
    vUv = vec2(aPos.x, 1.0 - aPos.y);
    gl_Position = vec4(aPos * 2.0 - 1.0, 0.0, 1.0);
}
"""

private const val SHOW_FRAGMENT = """
precision mediump float;
uniform sampler2D uTex;
varying vec2 vUv;
void main() {
    gl_FragColor = texture2D(uTex, vUv);
}
"""

/**
 * Converts decoded frames from YUV to RGB in the copy's shader, instead of leaving it to the GPU's driver.
 * On the Kitchen TV, one frame in four of Hview's (limited range BT.601) came out converted as full range,
 * a light grey flash twice a second, while its colour tag stayed the same (2026-12-05): likely one buffer of
 * the decoder's pool carrying another camera's range (Garage, the only other 704×576 camera, sends full
 * range). With EXT_YUV_target the shader reads the raw Y, Cb and Cr, and the range and colour standard come
 * from the frame's tag, whatever the buffer says.
 */
internal object YuvConversion {
    fun supported() = GLES30.glGetString(GLES30.GL_EXTENSIONS)?.contains("GL_EXT_YUV_target") == true

    private val logged = HashSet<String>()

    /** Sets up the copy of a frame tagged [dataSpace], [height] pixels high, with [yuvProgram] when there is one */
    fun use(copyProgram: Int, yuvProgram: Int, transform: FloatArray, dataSpace: Int, height: Int, name: String) {
        if (yuvProgram == 0) {
            GLES30.glUseProgram(copyProgram)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(copyProgram, "uTransform"), 1, false, transform, 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(copyProgram, "uTex"), 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(copyProgram, "uRemap"), 1f, 0f)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            return
        }
        GLES30.glUseProgram(yuvProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(yuvProgram, "uTransform"), 1, false, transform, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(yuvProgram, "uTex"), 0)
        // Raw YUV samples can't be filtered; copied at the frame's own size, nearest is each pixel itself
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        val (standard, full) = describe(dataSpace, height)
        val (kr, kb) = when (standard) {
            "BT.709" -> 0.2126f to 0.0722f
            "BT.2020" -> 0.2627f to 0.0593f
            else -> 0.299f to 0.114f
        }
        val kg = 1f - kr - kb
        val ys = if (full) 1f else 255f / 219f
        val cs = if (full) 1f else 255f / 224f
        // Column-major: Y, Cb and Cr to R, G and B
        val matrix = floatArrayOf(
            ys, ys, ys,
            0f, -2f * kb * (1f - kb) / kg * cs, 2f * (1f - kb) * cs,
            2f * (1f - kr) * cs, -2f * kr * (1f - kr) / kg * cs, 0f,
        )
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(yuvProgram, "uToRgb"), 1, false, matrix, 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(yuvProgram, "uOffset"), if (full) 0f else 16f / 255f, 128f / 255f, 128f / 255f)
        val key = "$name|$standard|$full"
        if (logged.add(key)) AppLog.i(TAG, "Camera $name: converted from YUV as $standard, ${if (full) "full" else "limited"} range (tag 0x${Integer.toHexString(dataSpace)})")
    }

    /** The colour standard and whether the range is full, from a frame's tag; an untagged one by its size */
    fun describe(dataSpace: Int, height: Int): Pair<String, Boolean> {
        val fallback = if (height >= 720) "BT.709" else "BT.601"
        // Android's older tags
        when (dataSpace) {
            0x101 -> return "BT.601" to true
            0x102, 0x103 -> return "BT.601" to false
            0x104 -> return "BT.709" to false
        }
        val standard = when ((dataSpace ushr 16) and 0x3f) {
            1 -> "BT.709"
            2, 3, 4, 5 -> "BT.601"
            6, 7 -> "BT.2020"
            else -> fallback
        }
        return standard to (((dataSpace ushr 27) and 7) == 1)
    }

    const val VERTEX = """#version 300 es
in vec2 aPos;
uniform mat4 uTransform;
out vec2 vUv;
void main() {
    vUv = (uTransform * vec4(aPos.x, 1.0 - aPos.y, 0.0, 1.0)).xy;
    gl_Position = vec4(aPos * 2.0 - 1.0, 0.0, 1.0);
}
"""

    const val FRAGMENT = """#version 300 es
#extension GL_EXT_YUV_target : require
precision highp float;
uniform __samplerExternal2DY2YEXT uTex;
uniform mat3 uToRgb;
uniform vec3 uOffset;
in vec2 vUv;
out vec4 color;
void main() {
    color = vec4(clamp(uToRgb * (texture(uTex, vUv).xyz - uOffset), 0.0, 1.0), 1.0);
}
"""
}

// A frame whose average brightness moves this much from the one before (0 to 1), or one of its grid cells this much, is logged
private const val AVERAGE_JUMP = 0.01f
private const val CELL_JUMP = 0.06f

// Every this many seconds, each frame's average over one second is logged as a series
private const val SERIES_EVERY_NS = 30_000_000_000L
private const val SERIES_NS = 1_000_000_000L

/**
 * Watches a camera's copied frames, to find what makes a picture blink: logs each change of the decoder's
 * colour tag (dataspace), and each frame whose average brightness, or that of a part of it, jumps from the
 * one before. It reads the copy's mipmap of about 8 by 8 pixels (each the average of a cell of the picture),
 * a frame late through a pixel buffer, so the GPU never waits for it.
 */
internal class FrameWatch(private val name: String) {
    private val buffers = IntArray(2)
    private var grid = 0
    private var cellsW = 1
    private var cellsH = 1
    private var frames = 0L
    private var last: FloatArray? = null
    private var lastAverage = -1f
    private var lastTag = -1
    private var tag = 0
    private var tagLogs = 40
    private var jumpLogs = 150
    private var jumps = 0
    private var lastJumpFrame = 0L
    private var lastSummary = 0L
    private var seriesStart = 0L
    private val series = StringBuilder()

    /** On the GL thread, once the copy's texture, [width] by [height], has its [levels] sizes */
    fun attach(texture: Int, levels: Int, width: Int, height: Int) {
        val level = (levels - 4).coerceAtLeast(0)
        cellsW = (width shr level).coerceAtLeast(1)
        cellsH = (height shr level).coerceAtLeast(1)
        if (buffers[0] != 0) GLES30.glDeleteBuffers(2, buffers, 0)
        GLES30.glGenBuffers(2, buffers, 0)
        for (buffer in buffers) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, buffer)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, cellsW * cellsH * 4, null, GLES30.GL_STREAM_READ)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        if (grid != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(grid), 0)
        val ids = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        grid = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, grid)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, level)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        frames = 0
        last = null
        lastAverage = -1f
    }

    fun tagged(dataSpace: Int) {
        tag = dataSpace
        if (dataSpace == lastTag) return
        if (lastTag == -1) {
            AppLog.i(TAG, "Camera $name: frames tagged 0x${Integer.toHexString(dataSpace)}")
        } else if (tagLogs > 0) {
            tagLogs--
            AppLog.i(TAG, "Camera $name: frame ${frames + 1} tagged 0x${Integer.toHexString(dataSpace)}, the one before 0x${Integer.toHexString(lastTag)}")
        }
        lastTag = dataSpace
    }

    /** After each frame is copied and its mipmaps made */
    fun copied() {
        if (grid == 0) return
        frames++
        val size = cellsW * cellsH * 4
        val write = buffers[(frames % 2).toInt()]
        val read = buffers[((frames + 1) % 2).toInt()]
        val now = System.nanoTime()
        if (frames > 1) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, read)
            (GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, size, GLES30.GL_MAP_READ_BIT) as? ByteBuffer)?.let { mapped ->
                val cells = FloatArray(cellsW * cellsH) { i ->
                    0.2126f * (mapped.get(i * 4).toInt() and 0xff) / 255f +
                        0.7152f * (mapped.get(i * 4 + 1).toInt() and 0xff) / 255f +
                        0.0722f * (mapped.get(i * 4 + 2).toInt() and 0xff) / 255f
                }
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                look(cells, frames - 1, now)
            }
        }
        if (now - lastSummary > 60_000_000_000L) {
            if (lastSummary != 0L) AppLog.i(TAG, "Camera $name: $jumps jumps in the last minute, frame $frames")
            lastSummary = now
            jumps = 0
        }
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, grid)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, write)
        GLES30.glReadPixels(0, 0, cellsW, cellsH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
    }

    private fun look(cells: FloatArray, frame: Long, now: Long) {
        val average = cells.average().toFloat()
        val before = last
        if (before != null && lastAverage >= 0f) {
            var worst = 0f
            var worstCell = 0
            for (i in cells.indices) {
                val change = kotlin.math.abs(cells[i] - before[i])
                if (change > worst) {
                    worst = change
                    worstCell = i
                }
            }
            if (kotlin.math.abs(average - lastAverage) > AVERAGE_JUMP || worst > CELL_JUMP) {
                jumps++
                if (jumpLogs > 0) {
                    jumpLogs--
                    AppLog.i(
                        TAG,
                        "Camera $name: frame $frame average ${"%.3f".format(lastAverage)} → ${"%.3f".format(average)}, " +
                            "most changed cell (${worstCell % cellsW}, ${worstCell / cellsW}) of ${cellsW}×$cellsH by ${"%.3f".format(worst)}, " +
                            "${frame - lastJumpFrame} frames after the last jump, tagged 0x${Integer.toHexString(tag)}",
                    )
                }
                lastJumpFrame = frame
            }
        }
        // A second of averages now and then, to see a rhythm the thresholds miss
        if (seriesStart == 0L || now - seriesStart > SERIES_EVERY_NS) {
            seriesStart = now
            series.setLength(0)
        }
        if (now - seriesStart <= SERIES_NS) {
            series.append("%.3f ".format(average))
        } else if (series.isNotEmpty()) {
            AppLog.i(TAG, "Camera $name: a second of frame averages: $series")
            series.setLength(0)
        }
        last = cells
        lastAverage = average
    }

    fun free() {
        if (grid != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(grid), 0)
        if (buffers[0] != 0) GLES30.glDeleteBuffers(2, buffers, 0)
        grid = 0
        buffers[0] = 0
    }
}
