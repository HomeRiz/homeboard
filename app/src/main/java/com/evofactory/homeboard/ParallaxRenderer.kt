package com.evofactory.homeboard

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.text.TextPaint
import android.text.TextUtils
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.max
import kotlin.math.roundToInt

private const val TAG = "ParallaxGl"

// The camera's name over its picture: its size a share of the picture's width, so it's in proportion on every plane
private const val LABEL_TEXT_SHARE = 0.05f

// One spin, on OK: the whole field turns once round the vertical axis through the screen's centre, in 3D, like a
// carousel, showing the backs of the pictures for half the turn, and every tile lands back in its place
private const val SPIN_NS = 2_000_000_000L

// For the spin, each plane is put at the depth its tiles' size gives in perspective, so the turn shows how far apart
// the planes are: the eye is this many screen widths from the screen, and tiles of this width share sit in the
// screen's plane. The axis is in the middle of the field, halfway in depth between the two middle planes, so no plane
// is near it and every one goes round a barrel: halfway between the far and near planes it was 0.11 screen widths
// from the second plane, whose tiles only flipped round their edge (the user, 2026-12-05). The user also tried it
// behind every plane, at the far plane, with the field drawn together first, and with the planes turning one after
// another, and found the middle best. Tiles swing out of the screen for part of the turn, and come back.
private const val SPIN_EYE = 2.5f
private const val SPIN_REFERENCE_SHARE = 0.24f


// A spin by itself this long after the last one began, OK or not (the user's choice, 2026-12-05)
private const val AUTO_SPIN_NS = 15_000_000_000L

// A video frame kept larger than this is shrunk when copied: no tile is wider
private const val MAX_VIDEO_WIDTH = 1920

// A frame this much brighter or darker than the one before, on a 0 to 1 scale, is logged
private const val BRIGHTNESS_JUMP = 0.04f

// Android's dataspace fields (ADataSpace)
private const val RANGE_MASK = 7 shl 27
private const val RANGE_FULL = 1
private const val RANGE_LIMITED = 2

private fun rangeName(range: Int) = when (range) {
    0 -> "unspecified range"
    RANGE_FULL -> "full range"
    RANGE_LIMITED -> "limited range"
    3 -> "extended range"
    else -> "range $range"
}

private fun describeDataSpace(dataSpace: Int): String {
    val standard = when ((dataSpace ushr 16) and 0x3f) {
        0 -> "unspecified standard"
        1 -> "BT.709"
        2, 3 -> "BT.601 625"
        4, 5 -> "BT.601 525"
        6, 7 -> "BT.2020"
        else -> "standard ${(dataSpace ushr 16) and 0x3f}"
    }
    return "0x${Integer.toHexString(dataSpace)} (${rangeName((dataSpace and RANGE_MASK) ushr 27)}, $standard)"
}

/** A tile as the renderer draws it, from the main thread: where it rises, and what shows in it */
internal class SceneTile(
    val videoId: String,
    val enterAt: Long,
    val passNs: Long,
    val screenH: Float,
    // The whole tile's height, which sets its rise; the picture sits [offsetY] down in it
    val tileH: Float,
    val x: Float,
    val offsetY: Float,
    val width: Float,
    val height: Float,
    // Its plane, 0 the farthest, which gives its depth for the spin
    val depth: Int,
    // Its video's latest frame, else [picture]
    val video: Boolean,
    val picture: Bitmap?,
    val label: String,
)

/**
 * Draws the parallax screensaver with OpenGL ES 3 on a thread of its own, into a [TextureView] that it
 * listens to. Each camera's player decodes into a [SurfaceTexture] of the renderer's ([video]); every new
 * frame is copied at once into an ordinary texture of its own with mipmaps, so a picture shown at a
 * fraction of its size is smoothed (trilinear filtering) instead of skipping pixels, as the TV's GPU does
 * when it draws a decoded frame directly. Saved pictures and the cameras' names are textures too, all
 * drawn at whole pixels with rounded corners, each frame on the display's beat.
 */
internal class ParallaxRenderer(private val cornerPx: Float) : TextureView.SurfaceTextureListener {
    private val thread = HandlerThread(TAG).apply { start() }
    private val gl = Handler(thread.looper)

    /** What to draw, far to near, from the main thread */
    @Volatile
    var scene: List<SceneTile> = emptyList()

    private val videos = ConcurrentHashMap<String, GlVideo>()

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outW = 0
    private var outH = 0
    private var ready = false
    private var drawing = false
    private var choreographer: Choreographer? = null

    private var copyProgram = 0
    private var yuvProgram = 0
    private var drawProgram = 0
    private lateinit var quad: FloatBuffer

    private val pictures = IdentityHashMap<Bitmap, Int>()
    private val labels = HashMap<String, Label>()
    private var lastCleanup = 0L
    private var frames = 0
    private var lastFrameLog = 0L

    // When the spin under way started, in frame time; 0 for none, -1 for one asked to start at the next frame
    private var spinStart = 0L
    // When the last spin began, or the drawing did
    private var lastSpin = 0L

    private class Label(val texture: Int, val width: Int, val height: Int)

    init {
        gl.post { setUp() }
    }

    /** One vortex spin, unless one is under way */
    fun spin() {
        gl.post {
            if (spinStart != 0L) return@post
            spinStart = -1L
            AppLog.i(TAG, "Spinning")
        }
    }

    /** The sink a camera's player decodes into; one per camera for as long as the renderer lives */
    fun video(id: String, name: String): VideoSink = videos.getOrPut(id) { GlVideo(name) }

    fun release() {
        gl.post {
            stopDrawing()
            if (ready) {
                makeCurrent(pbuffer)
                for (v in videos.values) v.free()
                GLES30.glDeleteTextures(pictures.size, pictures.values.toIntArray(), 0)
                for (l in labels.values) GLES30.glDeleteTextures(1, intArrayOf(l.texture), 0)
                GLES30.glDeleteProgram(copyProgram)
                if (yuvProgram != 0) GLES30.glDeleteProgram(yuvProgram)
                GLES30.glDeleteProgram(drawProgram)
            }
            for (v in videos.values) v.releaseSurface()
            videos.clear()
            pictures.clear()
            labels.clear()
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroyContext(display, context)
            }
            // Not eglTerminate: the display is shared with the rest of the app's drawing
            EGL14.eglReleaseThread()
            ready = false
            thread.quitSafely()
            AppLog.i(TAG, "Released")
        }
    }

    // The TextureView it draws into, on the main thread

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        gl.post {
            if (!ready) return@post
            window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (window == EGL14.EGL_NO_SURFACE) {
                AppLog.e(TAG, "Couldn't draw into the screen's view: eglCreateWindowSurface failed with EGL error 0x${Integer.toHexString(EGL14.eglGetError())}")
                return@post
            }
            outW = width
            outH = height
            makeCurrent(window)
            AppLog.i(TAG, "Drawing at ${width}×$height")
            drawing = true
            choreographer = Choreographer.getInstance()
            choreographer?.postFrameCallback(frameCallback)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        gl.post {
            outW = width
            outH = height
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        // Not drawing into it any more before it goes
        val done = CountDownLatch(1)
        gl.post {
            stopDrawing()
            done.countDown()
        }
        done.await(1, TimeUnit.SECONDS)
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun stopDrawing() {
        drawing = false
        choreographer?.removeFrameCallback(frameCallback)
        if (window != EGL14.EGL_NO_SURFACE) {
            makeCurrent(pbuffer)
            EGL14.eglDestroySurface(display, window)
            window = EGL14.EGL_NO_SURFACE
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!drawing) return
            draw(frameTimeNanos)
            choreographer?.postFrameCallback(this)
        }
    }

    // Everything below on the renderer's thread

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
        drawProgram = program(DRAW_VERTEX, DRAW_FRAGMENT) ?: return
        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }
        ready = true
        AppLog.i(TAG, "OpenGL ES ${GLES30.glGetString(GLES30.GL_VERSION)} on ${GLES30.glGetString(GLES30.GL_RENDERER)}")
        // Players that came first
        for (v in videos.values) v.attach()
    }

    private fun fail(step: String) {
        AppLog.e(TAG, "The screensaver can't draw: $step failed with EGL error 0x${Integer.toHexString(EGL14.eglGetError())}")
    }

    private fun makeCurrent(surface: EGLSurface) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            AppLog.e(TAG, "eglMakeCurrent failed with EGL error 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    // The surface new frames are copied with: the screen's when there is one, so no switching
    private fun current() = if (window != EGL14.EGL_NO_SURFACE) window else pbuffer

    private fun program(vertex: String, fragment: String): Int? {
        fun shader(type: Int, source: String): Int? {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                AppLog.e(TAG, "The screensaver can't draw: a shader didn't compile: ${GLES30.glGetShaderInfoLog(shader)}")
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
            AppLog.e(TAG, "The screensaver can't draw: its shaders didn't link: ${GLES30.glGetProgramInfoLog(program)}")
            return null
        }
        return program
    }

    private fun bindQuad() {
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad)
    }

    private fun draw(now: Long) {
        if (!ready || window == EGL14.EGL_NO_SURFACE) return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outW, outH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(drawProgram)
        bindQuad()
        GLES30.glUniform2f(GLES30.glGetUniformLocation(drawProgram, "uScreen"), outW.toFloat(), outH.toFloat())
        GLES30.glUniform1f(GLES30.glGetUniformLocation(drawProgram, "uRadius"), cornerPx)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(drawProgram, "uTex"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        // The spin: how far round, from 0 to 1, easing in and out
        if (lastSpin == 0L) lastSpin = now
        if (spinStart == 0L && now - lastSpin >= AUTO_SPIN_NS) spinStart = -1L
        if (spinStart == -1L) {
            spinStart = now
            lastSpin = now
        }
        var progress = 0f
        if (spinStart > 0L) {
            progress = (now - spinStart).toFloat() / SPIN_NS
            if (progress >= 1f) spinStart = 0L
        }
        val spinning = spinStart > 0L
        // Every plane together: one turn, easing in and out
        val angle = if (spinning) 2f * PI.toFloat() * (0.5f - 0.5f * cos(PI.toFloat() * progress)) else 0f
        val cosA = cos(angle)
        val sinA = sin(angle)
        val eye = SPIN_EYE * outW
        // Behind the screen's plane when positive; turned round the middle of the field, between its two middle planes
        val zOf = { depth: Int -> eye * SPIN_REFERENCE_SHARE / DEPTHS[depth].widthShare - eye }
        val pivotZ = (zOf(DEPTHS.size / 2 - 1) + zOf(DEPTHS.size / 2)) / 2f
        val spinAt = GLES30.glGetUniformLocation(drawProgram, "uSpin")
        GLES30.glFrontFace(GLES30.GL_CW)
        val depthAt = GLES30.glGetUniformLocation(drawProgram, "uZ")
        val backAt = GLES30.glGetUniformLocation(drawProgram, "uBack")
        val tiles = scene
        val placed = tiles.map { tile -> tile to riseTop(now, tile.enterAt, tile.passNs, tile.screenH, tile.tileH) + tile.offsetY }
        // While turning, the farthest from the eye first, so nearer ones cover them
        val order = if (!spinning) placed else placed.sortedByDescending { (tile, top) ->
            val z = zOf(tile.depth)
            val dx = (tile.x + tile.width / 2f - outW / 2f) * (eye + z) / eye
            pivotZ + dx * sinA + (z - pivotZ) * cosA
        }
        for ((tile, top) in order) {
            if (!spinning && (top >= outH || top + tile.height <= 0)) continue
            val clip = floatArrayOf(tile.x, top, tile.width, tile.height)
            GLES30.glUniform1f(depthAt, zOf(tile.depth))
            GLES30.glUniform4f(spinAt, cosA, sinA, eye, pivotZ)
            val video = videos[tile.videoId]?.takeIf { tile.video && it.hasFrame }
            val texture = video?.texture ?: tile.picture?.let(::pictureTexture)
            GLES30.glUniform1f(backAt, 1f)
            quad(texture, clip, clip)
            val label = label(tile.label, tile.width.roundToInt())
            GLES30.glUniform1f(backAt, 0f)
            quad(label.texture, floatArrayOf(tile.x, top + tile.height - label.height, label.width.toFloat(), label.height.toFloat()), clip)
        }
        if (!EGL14.eglSwapBuffers(display, window)) {
            AppLog.w(TAG, "eglSwapBuffers failed with EGL error 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
        frames++
        if (now - lastCleanup > 2_000_000_000L) {
            lastCleanup = now
            dropUnused(tiles)
        }
        if (now - lastFrameLog > 60_000_000_000L) {
            if (lastFrameLog != 0L) AppLog.d(TAG, "$frames frames in the last minute, ${tiles.size} tiles, ${videos.values.count { it.hasFrame }} videos")
            lastFrameLog = now
            frames = 0
        }
    }

    // [texture] null: solid black
    private fun quad(texture: Int?, rect: FloatArray, clip: FloatArray) {
        GLES30.glUniform4f(GLES30.glGetUniformLocation(drawProgram, "uRect"), rect[0], rect[1], rect[2], rect[3])
        GLES30.glUniform4f(GLES30.glGetUniformLocation(drawProgram, "uClip"), clip[0], clip[1], clip[2], clip[3])
        GLES30.glUniform1f(GLES30.glGetUniformLocation(drawProgram, "uSolid"), if (texture == null) 1f else 0f)
        if (texture != null) GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun newTexture(): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun pictureTexture(bitmap: Bitmap): Int = pictures.getOrPut(bitmap) {
        newTexture().also {
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        }
    }

    // The name on a gradient that darkens towards the picture's bottom, as wide as the picture
    private fun label(text: String, width: Int): Label = labels.getOrPut("$width|$text") {
        val textSize = max(10f, width * LABEL_TEXT_SHARE)
        val height = (textSize * 2.2f).roundToInt()
        val bitmap = Bitmap.createBitmap(max(1, width), height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawRect(
            0f, 0f, width.toFloat(), height.toFloat(),
            Paint().apply { shader = LinearGradient(0f, 0f, 0f, height.toFloat(), 0x00000000, 0xB3000000.toInt(), Shader.TileMode.CLAMP) },
        )
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            this.textSize = textSize
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val padding = textSize * 0.75f
        val shown = TextUtils.ellipsize(text, paint, width - 2 * padding, TextUtils.TruncateAt.END).toString()
        // Centred in the band's lower part, like the app's other camera names
        val baseline = height - (height - textSize) / 2f - paint.descent() / 2f
        canvas.drawText(shown, padding, baseline, paint)
        val texture = newTexture()
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        bitmap.recycle()
        Label(texture, width, height)
    }

    // Pictures and names no tile shows any more
    private fun dropUnused(tiles: List<SceneTile>) {
        val shownPictures = tiles.mapNotNull { it.picture }.toSet()
        pictures.keys.filter { it !in shownPictures }.forEach { GLES30.glDeleteTextures(1, intArrayOf(pictures.remove(it)!!), 0) }
        val shownLabels = tiles.map { "${it.width.roundToInt()}|${it.label}" }.toSet()
        labels.keys.filter { it !in shownLabels }.forEach { GLES30.glDeleteTextures(1, intArrayOf(labels.remove(it)!!.texture), 0) }
    }

    /**
     * A camera's player decodes into [surface]. Each frame, as it comes, is copied into [texture], with
     * mipmaps, so the screen's drawing never reads the decoder's buffers itself.
     */
    private inner class GlVideo(val id: String) : VideoSink {
        // Each frame's colour range as tagged by the decoder, counted by range, and how many log lines are left
        private val ranges = IntArray(8)
        private var lastDataSpace = -1
        private var tagLogs = 40
        // The brightness of the frame before, read back from its smallest copy, a frame late so the GPU never waits
        private val brightnessBuffers = IntArray(2)
        private var smallest = 0
        private var levels = 0
        private var frameCount = 0L
        private var lastBrightness = -1f
        private var lastBrightnessTag = 0
        private var jumpLogs = 60
        private var jumps = 0
        private var lastJumpSummary = 0L

        private val surfaceTexture = SurfaceTexture(false)
        override val surface = Surface(surfaceTexture)
        private var external = 0
        private var framebuffer = 0
        var texture = 0
        private var width = 0
        private var height = 0
        @Volatile private var sourceWidth = 0
        @Volatile private var sourceHeight = 0
        var hasFrame = false
        private val attached = AtomicBoolean(false)
        private val matrix = FloatArray(16)

        init {
            surfaceTexture.setOnFrameAvailableListener({ onFrame() }, gl)
            gl.post { if (ready) attach() }
        }

        fun attach() {
            if (!attached.compareAndSet(false, true)) return
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            external = ids[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, external)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            surfaceTexture.attachToGLContext(external)
        }

        override fun setSourceSize(width: Int, height: Int) {
            sourceWidth = width
            sourceHeight = height
        }

        private fun onFrame() {
            if (!ready || !attached.get()) return
            makeCurrent(current())
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(matrix)
            val dataSpace = if (Build.VERSION.SDK_INT >= 33) surfaceTexture.dataSpace else 0
            noteTag(dataSpace)
            val w0 = if (sourceWidth > 0) sourceWidth else 1280
            val h0 = if (sourceHeight > 0) sourceHeight else 720
            val scale = if (w0 > MAX_VIDEO_WIDTH) MAX_VIDEO_WIDTH.toFloat() / w0 else 1f
            val w = (w0 * scale).roundToInt()
            val h = (h0 * scale).roundToInt()
            if (w != width || h != height) allocate(w, h)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glDisable(GLES30.GL_BLEND)
            bindQuad()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, external)
            YuvConversion.use(copyProgram, yuvProgram, matrix, dataSpace, h0, id)
            if (yuvProgram == 0) {
                val remap = remap(dataSpace)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(copyProgram, "uRemap"), remap.first, remap.second)
            }
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            readBrightness(dataSpace)
            hasFrame = true
        }

        // A frame tagged with another range than the camera's usual one would show darker or lighter, as the GPU
        // converts it by its tag: it's converted back to the usual range. Only between full and limited, both stated.
        private fun remap(dataSpace: Int): Pair<Float, Float> {
            val usual = ranges.indices.maxBy { ranges[it] }
            val range = (dataSpace and RANGE_MASK) ushr 27
            return when {
                range == usual -> 1f to 0f
                // Limited data converted as full: black came out at 16
                usual == RANGE_LIMITED && range == RANGE_FULL -> 255f / 219f to -16f / 219f
                usual == RANGE_FULL && range == RANGE_LIMITED -> 219f / 255f to 16f / 255f
                else -> 1f to 0f
            }
        }

        private fun noteTag(dataSpace: Int) {
            ranges[(dataSpace and RANGE_MASK) ushr 27]++
            if (dataSpace == lastDataSpace) return
            if (lastDataSpace != -1 && tagLogs > 0) {
                tagLogs--
                AppLog.i(TAG, "Camera $id: frame ${frameCount + 1} tagged ${describeDataSpace(dataSpace)}, the one before ${describeDataSpace(lastDataSpace)}; frames by range so far: ${rangeCounts()}")
            } else if (lastDataSpace == -1) {
                AppLog.i(TAG, "Camera $id: frames tagged ${describeDataSpace(dataSpace)}")
            }
            lastDataSpace = dataSpace
        }

        private fun rangeCounts() = ranges.withIndex().filter { it.value > 0 }.joinToString { "${rangeName(it.index)} ${it.value}" }

        private fun readBrightness(dataSpace: Int) {
            frameCount++
            val write = brightnessBuffers[(frameCount % 2).toInt()]
            val read = brightnessBuffers[((frameCount + 1) % 2).toInt()]
            if (frameCount > 1) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, read)
                val mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
                if (mapped != null) {
                    val r = (mapped.get(0).toInt() and 0xff) / 255f
                    val g = (mapped.get(1).toInt() and 0xff) / 255f
                    val b = (mapped.get(2).toInt() and 0xff) / 255f
                    GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                    val brightness = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    if (lastBrightness >= 0f && kotlin.math.abs(brightness - lastBrightness) > BRIGHTNESS_JUMP) {
                        jumps++
                        if (jumpLogs > 0) {
                            jumpLogs--
                            AppLog.i(
                                TAG,
                                "Camera $id: frame ${frameCount - 1} brightness ${"%.3f".format(lastBrightness)} → ${"%.3f".format(brightness)}" +
                                    ", tagged ${describeDataSpace(lastBrightnessTag)}",
                            )
                        }
                    }
                    lastBrightness = brightness
                }
            }
            lastBrightnessTag = dataSpace
            val now = System.nanoTime()
            if (now - lastJumpSummary > 60_000_000_000L) {
                if (lastJumpSummary != 0L && jumps > 0) AppLog.i(TAG, "Camera $id: $jumps brightness jumps in the last minute, of ${frameCount} frames so far; frames by range: ${rangeCounts()}")
                lastJumpSummary = now
                jumps = 0
            }
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, smallest)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, write)
            GLES30.glReadPixels(0, 0, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
        }

        private fun allocate(w: Int, h: Int) {
            if (texture != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
                GLES30.glDeleteFramebuffers(2, intArrayOf(framebuffer, smallest), 0)
            }
            if (brightnessBuffers[0] == 0) {
                GLES30.glGenBuffers(2, brightnessBuffers, 0)
                for (buffer in brightnessBuffers) {
                    GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, buffer)
                    GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, 4, null, GLES30.GL_STREAM_READ)
                }
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            }
            frameCount = 0
            lastBrightness = -1f
            texture = newTexture()
            levels = floor(ln(max(w, h).toDouble()) / ln(2.0)).toInt() + 1
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, levels, GLES30.GL_RGBA8, w, h)
            val ids = IntArray(1)
            GLES30.glGenFramebuffers(1, ids, 0)
            framebuffer = ids[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0)
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) AppLog.e(TAG, "Camera $id: its ${w}×$h frame copy can't be drawn into (framebuffer status 0x${Integer.toHexString(status)})")
            // Its 1×1 copy: the frame's average colour
            GLES30.glGenFramebuffers(1, ids, 0)
            smallest = ids[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, smallest)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, levels - 1)
            width = w
            height = h
            AppLog.i(TAG, "Camera $id: frames copied at ${w}×$h, $levels sizes")
        }

        override fun copy(width: Int, height: Int, handler: Handler, onCopied: (Bitmap?) -> Unit) {
            gl.post {
                if (!ready || !hasFrame) {
                    handler.post { onCopied(null) }
                    return@post
                }
                makeCurrent(current())
                val pixels = ByteBuffer.allocateDirect(this.width * this.height * 4).order(ByteOrder.nativeOrder())
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
                GLES30.glReadPixels(0, 0, this.width, this.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                // Row 0 is the picture's top: copied that way round
                val full = Bitmap.createBitmap(this.width, this.height, Bitmap.Config.ARGB_8888)
                full.copyPixelsFromBuffer(pixels)
                val copy = if (full.width == width && full.height == height) full else Bitmap.createScaledBitmap(full, width, height, true).also { full.recycle() }
                handler.post { onCopied(copy) }
            }
        }

        fun free() {
            if (texture != 0) GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
            if (framebuffer != 0) GLES30.glDeleteFramebuffers(2, intArrayOf(framebuffer, smallest), 0)
            if (brightnessBuffers[0] != 0) GLES30.glDeleteBuffers(2, brightnessBuffers, 0)
            if (attached.get()) surfaceTexture.detachFromGLContext()
            if (external != 0) GLES30.glDeleteTextures(1, intArrayOf(external), 0)
        }

        fun releaseSurface() {
            surface.release()
            surfaceTexture.release()
        }
    }
}

// Decoded frame to an ordinary texture, the picture's top at row 0
internal const val COPY_VERTEX = """
attribute vec2 aPos;
uniform mat4 uTransform;
varying vec2 vUv;
void main() {
    vUv = (uTransform * vec4(aPos.x, 1.0 - aPos.y, 0.0, 1.0)).xy;
    gl_Position = vec4(aPos * 2.0 - 1.0, 0.0, 1.0);
}
"""

internal const val COPY_FRAGMENT = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform vec2 uRemap;
varying vec2 vUv;
void main() {
    gl_FragColor = vec4(clamp(texture2D(uTex, vUv).rgb * uRemap.x + uRemap.y, 0.0, 1.0), 1.0);
}
"""

// A texture over the rectangle [uRect] in screen pixels (top left origin), cut to the rounded rectangle [uClip].
// For the spin, the point is put back in 3D at its plane's depth [uZ], as large as it must be there to look as it does, drawn in
// turned round the
// vertical axis through the screen's centre at depth [uSpin].w by the angle whose cosine and sine are [uSpin].xy,
// and seen in perspective from [uSpin].z away; unturned, it lands exactly where it was. The quad reaches a pixel
// past the rectangle, so a turned edge is smoothed by the rounded rectangle's own edge instead of cut off.
private const val DRAW_VERTEX = """
attribute vec2 aPos;
uniform vec4 uRect;
uniform vec2 uScreen;
uniform vec4 uSpin;
uniform float uZ;
varying vec2 vUv;
varying vec2 vPx;
void main() {
    vec2 px = uRect.xy - vec2(1.0) + aPos * (uRect.zw + vec2(2.0));
    vUv = (px - uRect.xy) / uRect.zw;
    vPx = px;
    vec2 c = uScreen * 0.5;
    float eye = uSpin.z;
    vec2 p = (px - c) * (eye + uZ) / eye;
    float dz = uZ - uSpin.w;
    float x = p.x * uSpin.x - dz * uSpin.y;
    float z = uSpin.w + p.x * uSpin.y + dz * uSpin.x;
    float w = max((eye + z) / eye, 0.05);
    vec2 seen = c + vec2(x, p.y) / w;
    gl_Position = vec4((seen.x / uScreen.x * 2.0 - 1.0) * w, (1.0 - seen.y / uScreen.y * 2.0) * w, 0.0, w);
}
"""

private const val DRAW_FRAGMENT = """
precision highp float;
uniform sampler2D uTex;
uniform vec4 uClip;
uniform float uRadius;
uniform float uSolid;
uniform float uBack;
varying vec2 vUv;
varying vec2 vPx;
void main() {
    // Seen from behind during the spin: a picture shows mirrored, as through glass, its name not at all
    if (!gl_FrontFacing && uBack < 0.5) discard;
    vec2 hs = uClip.zw * 0.5;
    vec2 q = abs(vPx - (uClip.xy + hs)) - hs + vec2(uRadius);
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uRadius;
    float a = clamp(0.5 - d, 0.0, 1.0);
    vec4 color = uSolid > 0.5 ? vec4(0.0, 0.0, 0.0, 1.0) : texture2D(uTex, vUv);
    gl_FragColor = color * a;
}
"""
