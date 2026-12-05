package com.evofactory.homeboard

import android.graphics.Bitmap
import android.os.Bundle
import android.view.KeyEvent
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.MaterialTheme
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

private const val TAG = "Parallax"

/** The screensaver's styles, chosen in the Cameras dialog's Screensaver tab */
enum class ScreensaverStyle(val key: String, val label: String) {
    // One camera full screen after the other
    Rotation("rotation", "Camera Rotation"),

    // All cameras floating up together, at different depths
    Parallax("parallax", "Camera Parallax"),
}

/** One depth: a tile's width as a share of the screen's, how long it takes to rise by the screen's height, and its share of the tiles on screen */
internal class Depth(val widthShare: Float, val secondsPerScreen: Float, val tileShare: Float)

// Far to near: the nearer, the larger and the faster, which gives the depth. No blur or dimming (the user's choice,
// 2026-12-05). Four planes, the nearest larger and the farthest smaller than the first three were (20%, 27%, 36%).
// The farther planes, with smaller tiles, hold more of them.
internal val DEPTHS = listOf(Depth(0.14f, 64f, 0.3f), Depth(0.20f, 48f, 0.3f), Depth(0.28f, 36f, 0.2f), Depth(0.40f, 27f, 0.2f))

// About this many on screen at once, when there are more cameras
private const val TARGET_ON_SCREEN = 6

// A camera connects this long before it rises into view, so it's live by then
internal const val PRELOAD_NS = 3_000_000_000L

// Places tried for a camera that's about to rise, the one overlapping the other planes least kept
private const val PLACES_TRIED = 12

// The least space between two tiles of the same plane, as a share of the screen's width: they never overlap or touch
internal const val PLANE_GAP_SHARE = 0.025f

// Black for this long before the first camera rises into view, then the planes start one after the other
internal const val FIRST_ENTRY_NS = 2_500_000_000L
private const val PLANE_START_STEP_NS = 1_500_000_000L

// How much a plane's pace varies from one camera to the next, either way
private const val PACE_JITTER = 0.15f

/** Where a tile is at [now]: its top edge, in whole pixels, rising from just below the screen to just above it */
internal fun riseTop(now: Long, enterAt: Long, passNs: Long, screenH: Float, tileH: Float): Float {
    val progress = (now - enterAt).toFloat() / passNs
    return Math.round(screenH - progress * (screenH + tileH)).toFloat()
}

/** A camera's tile, rising from below the screen to above it, then waiting to rise again on whichever plane takes it next */
internal class Floater(val camera: Camera) {
    var depth by mutableIntStateOf(0)

    // Left edge, in whole px
    var x = 0f

    // When its top reaches the screen's bottom edge, in frame time (ns)
    var enterAt = 0L

    // From then until its bottom has left the screen's top edge
    var passNs = 1L

    // Taken by a plane, from just before it rises until it has left the top
    var inFlight = false

    // When it last left the top: the camera waiting longest rises next
    var freedAt = 0L

    // Given a decoder
    var live by mutableStateOf(false)

    // In whole pixels, so the picture is never resampled at a fraction of a pixel
    fun width(screenW: Float) = Math.round(screenW * DEPTHS[depth].widthShare).toFloat()
    fun height(screenW: Float) = Math.round(width(screenW) * 9f / 16f).toFloat()

    fun top(now: Long, screenW: Float, screenH: Float) = riseTop(now, enterAt, passNs, screenH, height(screenW))

    // On screen or about to be
    fun soon(now: Long) = inFlight && now >= enterAt - PRELOAD_NS && now - enterAt < passNs
    fun flying(now: Long) = inFlight && now >= enterAt && now - enterAt < passNs
    fun passed(now: Long) = inFlight && now - enterAt >= passNs
}

/**
 * Where every camera is and which ones play. Each plane takes the camera waiting longest at a steady
 * pace, so about as many tiles show on each plane all the time, and the screen never empties while
 * cameras wait. [budget] is how many may play at once: the TV's decoders, or 1 with "Minimize
 * simultaneous video streams" on. With enough for all, every camera's player stays open the whole
 * time, so none reconnects between passes. Otherwise the cameras on screen or about to be get them,
 * the nearest plane first, taking them from farther ones; within a plane a camera keeps its decoder
 * until it has left the screen.
 */
internal class ParallaxField(
    cameras: List<Camera>,
    val screenW: Float,
    val screenH: Float,
    val budget: Int,
    private val log: (String) -> Unit = { AppLog.d(TAG, it) },
) {
    val floaters = cameras.map(::Floater)
    private val random = Random(System.nanoTime())
    private val onScreen = min(cameras.size, TARGET_ON_SCREEN)
    // Cameras without a substream never play
    private val streaming = floaters.filter { it.camera.substreamUrl.isNotEmpty() }
    private val allLive = budget >= streaming.size
    val gap = Math.round(screenW * PLANE_GAP_SHARE).toFloat()

    // When each plane takes its next camera: its top reaches the screen's bottom edge then
    private val nextEntry = LongArray(DEPTHS.size)
    private var started = false

    private fun passNs(depth: Int): Long {
        val d = DEPTHS[depth]
        val distance = 1f + d.widthShare * 9f / 16f * screenW / screenH
        return (distance * d.secondsPerScreen * 1e9).toLong()
    }

    // A plane's time between two cameras, for its share of the tiles on screen
    private fun paceNs(depth: Int): Long {
        val tiles = max(0.2f, onScreen * DEPTHS[depth].tileShare)
        return (passNs(depth) / tiles * (1f + (random.nextFloat() * 2f - 1f) * PACE_JITTER)).toLong()
    }

    /** From a black screen: the planes start one after the other, then keep their pace */
    fun start(now: Long) {
        floaters.shuffled(random).forEachIndexed { i, f -> f.freedAt = now - floaters.size + i }
        DEPTHS.indices.shuffled(random).forEachIndexed { i, depth -> nextEntry[depth] = now + FIRST_ENTRY_NS + i * PLANE_START_STEP_NS }
        started = true
        tick(now)
    }

    fun tick(now: Long) {
        if (!started) return start(now)
        for (f in floaters) {
            if (f.passed(now)) {
                f.inFlight = false
                f.freedAt = now
            }
        }
        // The planes whose next camera should be connecting by now, the one due first first
        for (depth in DEPTHS.indices.sortedBy { nextEntry[it] }) {
            if (now < nextEntry[depth] - PRELOAD_NS) continue
            // None waiting: the plane takes the next one freed, as soon as it has had time to connect
            val f = floaters.filter { !it.inFlight }.minByOrNull { it.freedAt } ?: continue
            val enterAt = launch(f, depth, max(nextEntry[depth], now + PRELOAD_NS))
            nextEntry[depth] = enterAt + paceNs(depth)
        }
        assignDecoders(now)
    }

    /**
     * The places along the bottom edge where [f] may rise at [enterAt] without coming within [gap] of a
     * tile of its own plane. Tiles of one plane all rise at the same speed, so two that are clear of
     * each other as one enters stay clear the whole way up. Null when there's none.
     */
    private fun freePlaces(f: Floater, enterAt: Long, clearNs: Long): List<ClosedFloatingPointRange<Float>>? {
        val w = f.width(screenW)
        var free = listOf(0f..max(0f, screenW - w))
        for (o in floaters) {
            if (o === f || !o.inFlight || o.depth != f.depth || abs(o.enterAt - enterAt) >= clearNs) continue
            val from = o.x - w - gap
            val to = o.x + o.width(screenW) + gap
            free = free.flatMap { r ->
                listOfNotNull(
                    (r.start..min(r.endInclusive, from)).takeIf { r.start < from },
                    (max(r.start, to)..r.endInclusive).takeIf { r.endInclusive > to },
                )
            }
            if (free.isEmpty()) return null
        }
        return free
    }

    /** Sends [f] up on [depth] at [enterAt], or later when the bottom edge is full there; returns when */
    private fun launch(f: Floater, depth: Int, enterAt: Long): Long {
        f.depth = depth
        f.passNs = passNs(depth)
        val w = f.width(screenW)
        val h = f.height(screenW)
        // How far apart in time two tiles of this plane must enter to be clear of each other vertically
        val clearNs = ((h + gap) / (screenH + h) * f.passNs).toLong()
        var at = enterAt
        var free = freePlaces(f, at, clearNs)
        while (free == null) {
            at = floaters.filter { it !== f && it.inFlight && it.depth == depth && abs(it.enterAt - at) < clearNs }.maxOf { it.enterAt } + clearNs
            free = freePlaces(f, at, clearNs)
        }
        f.enterAt = at
        f.inFlight = true
        // At a few moments of its pass, how much it would cover the other planes' tiles in flight then
        fun overlap(x: Float): Float {
            var total = 0f
            for (step in 0..6) {
                val t = at + f.passNs * step / 6
                val top = f.top(t, screenW, screenH)
                for (o in floaters) {
                    if (o === f || !o.flying(t)) continue
                    val ox = min(x + w, o.x + o.width(screenW)) - max(x, o.x)
                    val otop = o.top(t, screenW, screenH)
                    val oy = min(top + h, otop + o.height(screenW)) - max(top, otop)
                    if (ox > 0 && oy > 0) total += ox * oy
                }
            }
            return total
        }
        val total = free.sumOf { (it.endInclusive - it.start).toDouble() }.toFloat()
        val candidates = (0 until PLACES_TRIED).map {
            // Anywhere in the free places, each as likely as its width
            var pick = random.nextFloat() * total
            val range = free.firstOrNull { r -> (pick <= r.endInclusive - r.start).also { if (!it) pick -= r.endInclusive - r.start } } ?: free.last()
            // Whole pixels, rounded inwards, so the gap is never less
            ceil(min(range.start + pick, range.endInclusive)).let { x -> if (x > range.endInclusive) floor(range.endInclusive) else x }
        }
        f.x = candidates.minBy(::overlap)
        return at
    }

    private fun assignDecoders(now: Long) {
        if (allLive) {
            for (f in streaming) if (!f.live) f.live = true
            return
        }
        // The nearest plane first: a nearer camera takes the decoder from a farther one, even halfway up.
        // Within a plane, one playing keeps it until it has left the screen, so cameras don't take turns.
        val keep = streaming.filter { it.soon(now) }
            .sortedWith(
                compareByDescending<Floater> { it.depth }
                    .thenByDescending { it.live }
                    // The one with the longest still to show
                    .thenByDescending { it.enterAt },
            )
            .take(budget)
            .toSet()
        for (f in streaming) {
            if (f.live && f !in keep) {
                f.live = false
                log("${f.camera.name} at depth ${f.depth} " + if (f.soon(now)) "gave its decoder to a nearer camera" else "left, decoder released")
            }
        }
        for (f in keep) {
            if (!f.live) {
                f.live = true
                log("${f.camera.name} given a decoder, at depth ${f.depth}")
            }
        }
    }
}

/** Asks the parallax screensaver showing for one vortex spin: OK in the screensaver and its test */
object ParallaxSpin {
    var requests by mutableIntStateOf(0)
        private set

    fun request() {
        requests++
    }
}

/** What the composition knows of a camera, for the renderer */
private class CameraLook(val aspect: Float, val picture: Bitmap?, val label: String, val video: Boolean)

/**
 * The cameras floating up from the bottom of the screen to the top, at four depths: the nearer, the
 * larger and the faster, nearer ones passing over farther ones, never two of one plane overlapping.
 * It starts black, the cameras rising into view one after the other. Drawn by [ParallaxRenderer] with
 * OpenGL: every video frame is copied into a texture with mipmaps, so pictures shrink smoothly, and
 * the tiles move by whole pixels, so the same pixels show from one frame to the next. Cameras without
 * a decoder, or without a substream, show their last picture.
 */
@Composable
fun CameraParallax(cameras: List<Camera>, minimizeStreams: Boolean, showProgress: Boolean) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (cameras.isEmpty()) {
            NoScreensaverCameras(Modifier.align(Alignment.Center))
            return@Box
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val screenW = constraints.maxWidth.toFloat()
            val screenH = constraints.maxHeight.toFloat()
            val budget = remember(minimizeStreams) { if (minimizeStreams) 1 else maxLiveVideos() }
            val field = remember(cameras, screenW, screenH, budget) { ParallaxField(cameras, screenW, screenH, budget) }
            val cornerPx = with(LocalDensity.current) { 8.dp.toPx() }
            val renderer = remember { ParallaxRenderer(cornerPx) }
            DisposableEffect(renderer) { onDispose { renderer.release() } }
            // Only those asked for from now on
            val spinsSeen = remember(renderer) { intArrayOf(ParallaxSpin.requests) }
            LaunchedEffect(ParallaxSpin.requests) {
                if (ParallaxSpin.requests != spinsSeen[0]) {
                    spinsSeen[0] = ParallaxSpin.requests
                    renderer.spin()
                }
            }
            AndroidView(
                factory = { context ->
                    TextureView(context).apply {
                        isOpaque = true
                        surfaceTextureListener = renderer
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            val statuses = remember(field) { mutableStateMapOf<String, CameraStreamStatus>() }
            val aspects = remember(field) { mutableStateMapOf<String, Float>() }
            val looks = HashMap<String, CameraLook>()
            for (f in field.floaters) {
                val camera = f.camera
                key(camera.id) {
                    val hasSubstream = camera.substreamUrl.isNotEmpty()
                    val substreamPicture = if (hasSubstream) cameraSnapshot(camera.substreamUrl) else null
                    val picture = substreamPicture ?: cameraSnapshot(camera.url)
                    val stretched = if (substreamPicture != null || hasSubstream) camera.stretchSubstream else camera.stretch
                    val status = statuses[camera.id]
                    val streamAspect = aspects[camera.id] ?: 0f
                    // The picture's shape: a tile shrinks to it, so neither its corners nor its name sit on black bars
                    val aspect = when {
                        stretched -> STRETCHED_ASPECT
                        streamAspect > 0f -> streamAspect
                        picture != null -> picture.bitmap.width.toFloat() / picture.bitmap.height
                        else -> STRETCHED_ASPECT
                    }
                    val note = status?.text?.takeIf { f.live && (showProgress || status.failing) }
                    looks[camera.id] = CameraLook(aspect, picture?.bitmap, if (note != null) "${camera.name} · $note" else camera.name, f.live && status?.live == true)
                    if (f.live && hasSubstream) {
                        val sink = remember { renderer.video(camera.id, camera.name) }
                        DisposableEffect(Unit) { onDispose { statuses.remove(camera.id) } }
                        CameraStream(
                            url = camera.substreamUrl,
                            fallbackUrl = camera.substreamFallbackUrl,
                            viaRelay = camera.substreamIsRelay,
                            useTcp = camera.useTcp,
                            sink = sink,
                            minimizeStreams = minimizeStreams,
                            useAudio = camera.useSubstreamAudio,
                            stretch = camera.stretchSubstream,
                            waitForOtherPlayers = minimizeStreams,
                            onStatus = { statuses[camera.id] = it },
                            onVideoAspect = { aspects[camera.id] = it },
                        )
                    }
                }
            }
            val latestLooks by rememberUpdatedState(looks)
            LaunchedEffect(field) {
                AppLog.i(
                    TAG,
                    "${cameras.size} cameras, ${cameras.count { it.substreamUrl.isNotEmpty() }} with a substream, " +
                        "up to $budget live at once${if (minimizeStreams) " (minimizing video streams)" else ""}",
                )
                while (true) {
                    val now = System.nanoTime()
                    field.tick(now)
                    renderer.scene = field.floaters
                        .filter { it.soon(now) }
                        .sortedBy { it.depth }
                        .mapNotNull { f -> latestLooks[f.camera.id]?.let { look -> sceneTile(f, field, look) } }
                    delay(50)
                }
            }
        }
    }
}

private fun sceneTile(f: Floater, field: ParallaxField, look: CameraLook): SceneTile {
    val tileW = f.width(field.screenW)
    val tileH = f.height(field.screenW)
    val pictureW = if (look.aspect >= STRETCHED_ASPECT) tileW else Math.round(tileH * look.aspect).toFloat()
    val pictureH = if (look.aspect >= STRETCHED_ASPECT) Math.round(tileW / look.aspect).toFloat() else tileH
    return SceneTile(
        videoId = f.camera.id,
        enterAt = f.enterAt,
        passNs = f.passNs,
        screenH = field.screenH,
        tileH = tileH,
        x = f.x + Math.round((tileW - pictureW) / 2f),
        offsetY = Math.round((tileH - pictureH) / 2f).toFloat(),
        width = pictureW,
        height = pictureH,
        depth = f.depth,
        video = look.video,
        picture = look.picture,
        label = look.label,
    )
}

/**
 * The screensaver as chosen, in an activity of its own, so it can be seen without waiting for the TV:
 * Android doesn't let an app start its own screensaver. The launcher is stopped meanwhile, as under the
 * real one, so its players release. Any button ends it, on release, so the press doesn't reach the launcher;
 * OK spins the parallax instead. The Test button opens it, and so does the remote's Exit in the launcher.
 */
class ScreensaverTestActivity : ComponentActivity() {
    private var pressed = false
    private var style = ScreensaverStyle.Rotation

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fromExit = intent.getBooleanExtra(FROM_EXIT, false)
        // A test stays on; shown with Exit, the TV's own timers go on, so it still goes to sleep in time
        if (!fromExit) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = LauncherPrefs(this)
        DebugOverlay.shown = prefs.showDebugInfo
        val config = ScreensaverConfig.read(prefs)
        style = config.style
        AppLog.i(TAG, "${if (fromExit) "Showing the screensaver (Exit)" else "Testing the screensaver"}: ${config.style.label}, ${config.cameras.size} cameras")
        setContent {
            MaterialTheme(colorScheme = AppColorScheme) { ScreensaverContent(config) }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> return super.dispatchKeyEvent(event)
        }
        // Only a press that began here: the OK that opened it may still be let go
        if (event.action == KeyEvent.ACTION_DOWN) {
            pressed = true
        } else if (event.action == KeyEvent.ACTION_UP && pressed) {
            pressed = false
            if (style == ScreensaverStyle.Parallax && event.keyCode.isOk()) {
                ParallaxSpin.request()
            } else {
                AppLog.i(TAG, "Screensaver test ended")
                finish()
            }
        }
        return true
    }

    companion object {
        /** Opened with the remote's Exit rather than the Test button */
        const val FROM_EXIT = "from_exit"
    }

    override fun onStop() {
        super.onStop()
        // Never left behind the launcher
        finish()
    }
}

/** The remote's OK, or a keyboard's Enter */
internal fun Int.isOk() = this == KeyEvent.KEYCODE_DPAD_CENTER || this == KeyEvent.KEYCODE_ENTER || this == KeyEvent.KEYCODE_NUMPAD_ENTER
