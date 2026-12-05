package com.evofactory.homeboard

import android.text.format.DateUtils
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.tv.material3.Button
import androidx.tv.material3.Card
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.compose.ui.text.font.FontWeight
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import kotlin.math.ceil
import kotlin.math.floor
import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

// How often the list refreshes while it's on screen
private const val ALERTS_REFRESH_MS = 30_000L
private const val SOCKET_REFRESH_GAP_MS = 1_000L
private const val SOCKET_FIRST_RETRY_MS = 5_000L
private const val SOCKET_LAST_RETRY_MS = 300_000L

// How soon to try again when Frigate can't be reached
private const val ALERTS_UNREACHABLE_RETRY_MS = 5_000L

private const val CLIP_PROGRESS_INTERVAL_MS = 200L
private val CLIP_SPEEDS = listOf(1f, 2f, 4f)
// One press of Left or Right in seek mode: one of Frigate's HLS segments
private const val CLIP_SEEK_STEP_MS = 10_000L
// Held, each key repeat (about every 50 ms) moves a 60th of the clip, at least this
private const val CLIP_HOLD_STEPS = 60L
private const val CLIP_HOLD_STEP_MIN_MS = 500L
// In seek mode, this close to the end, Right widens the clip instead of moving the head
private const val CLIP_EDGE_MS = 1_000L
// How long a wider clip may take to be ready
private const val CLIP_WIDEN_TIMEOUT_MS = 15_000L
// Playing this long without a picture: the clip says why instead of "Buffering…", and the log says what its video is made of
private const val CLIP_NO_PICTURE_MS = 3_000L
private val CLIP_PROGRESS_HEIGHT = 6.dp
// Room left at each side of a message in the middle of a clip: the chevrons (36 and 4 on each side) and a gap
private val CLIP_MESSAGE_SIDES = 64.dp

/**
 * The latest Frigate alerts, for the Alerts tab and the row above the app tiles. Keeps refreshing
 * while the launcher is on screen, so up from the tiles knows whether there's anything to show.
 * After a failed refresh the last list stays, with what went wrong in [error].
 */
class FrigateFeed(val client: FrigateClient) {
    var alerts by mutableStateOf<List<FrigateAlert>?>(null)
    var error by mutableStateOf<String?>(null)

    // Ids of the alerts Frigate has no recordings for
    var noVideo by mutableStateOf(emptySet<String>())

    // Refused login or changed certificate: only the settings can fix it
    var settingsNeeded by mutableStateOf(false)

    // A certificate refused for not being the one this TV knows: the dialog offers to accept it
    var changedCertificate by mutableStateOf<String?>(null)
    var playing by mutableStateOf<FrigateAlert?>(null)

    // For the network status: when a query last worked, and how many failed since
    var lastQueryAt by mutableStateOf<Long?>(null)
    var failedQueries by mutableIntStateOf(0)

    // Frigate's version, asked once after the first query that worked
    var version by mutableStateOf<String?>(null)
    /** Frigate's pre_capture and post_capture per camera, by "alert/driveway", for the Frigate dialog; null until read */
    var captureTimes by mutableStateOf<Map<String, FrigateCapture>?>(null)

    // The live connection: when it was made, or else why there's none
    var socketConnectedAt by mutableStateOf<Long?>(null)
    var socketProblem by mutableStateOf<String?>(null)

    // Goes up when the socket says an alert changed, to refresh without waiting
    val refreshRequests = MutableStateFlow(0)

    // The alert watched last, for the list on screen to select once the player has closed
    var returnTo by mutableStateOf<String?>(null)

    // The Clips tab's other lists, newest first, asked for while they show; null until Frigate answered
    var detections by mutableStateOf<List<FrigateAlert>?>(null)
    var exports by mutableStateOf<List<FrigateAlert>?>(null)

    // Why the last asking for one of them failed
    var listErrors by mutableStateOf(emptyMap<FrigateKind, String>())

    // The Clips tab shows only this camera's clips; null for every camera's. Not kept: every start
    // shows them all. The alerts row isn't filtered. Change it with chooseCamera.
    var camera by mutableStateOf<String?>(null)
        private set

    // The alerts of [camera], asked for while the Clips tab shows them; the row keeps [alerts]
    var cameraAlerts by mutableStateOf<List<FrigateAlert>?>(null)

    // Alerts and detections come a page at a time (see loadMore): whether Frigate may have older ones,
    // which it hasn't once a page comes short, by pagingKey; the lists whose older page is being asked
    // for; and why asking for one failed
    private var moreToLoad = emptyMap<String, Boolean>()
    var loadingMore by mutableStateOf(emptySet<FrigateKind>())
    var moreErrors by mutableStateOf(emptyMap<FrigateKind, String>())

    /** Clips being saved at Frigate, by the id of the alert or detection they're cut from (see [save]) */
    var saving by mutableStateOf(emptyMap<String, FrigateSaving>())
        private set

    // Follows the saves' jobs, whatever happens to the clip or the dialog
    private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * Saves the clip of [alert] from [start] to [end] (seconds since 1970) at Frigate, as its Export
     * dialog does: named [name] (empty, Frigate names it by camera and times), in the case [caseId],
     * or a new case named [newCase], or none. Throws [FrigateException] for what Frigate refused at once,
     * for the dialog to show; once Frigate has queued it, follows its job until it's done, says so in a
     * toast, and asks for the saved clips again.
     */
    suspend fun save(context: Context, alert: FrigateAlert, start: Long, end: Long, name: String, caseId: String?, newCase: String?) {
        if (settingsNeeded) throw FrigateException("Frigate isn't connected: check its settings in HomeBoard settings → Frigate.")
        var filed = caseId
        if (newCase != null) {
            val made = client.createCase(newCase)
            AppLog.i("Frigate", "Made the case \"${made.name}\" (${made.id})")
            filed = made.id
        }
        val exportId = client.startExport(alert.camera, start, end, name, filed)
        AppLog.i("Frigate", "Saving ${alert.camera} $start–$end (${end - start} s) from ${alert.id} as \"$name\"" +
            (filed?.let { " in case $it" } ?: "") + ": export $exportId")
        saving = saving + (alert.id to FrigateSaving.Working(null))
        val app = context.applicationContext
        saveScope.launch { follow(app, exportId, alert.id, name) }
    }

    /** Asks Frigate how saving the clip goes until it's done. Frigate keeps a finished job for a while only: if it no longer knows it, the saved clips say whether it was saved. */
    private suspend fun follow(context: Context, exportId: String, alertId: String, name: String) {
        val started = System.currentTimeMillis()
        val shown = if (name.isEmpty()) "the clip" else "\"$name\""
        var failures = 0
        fun done(state: FrigateSaving, message: String) {
            saving = saving + (alertId to state)
            if (state == FrigateSaving.Failed) AppLog.w("Frigate", "Export $exportId: $message")
            else AppLog.i("Frigate", "Export $exportId: saved in ${(System.currentTimeMillis() - started) / 1000} s")
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
        while (true) {
            delay(1_500)
            try {
                val job = client.exportJob(exportId)
                failures = 0
                when (job.status) {
                    "success" -> {
                        done(FrigateSaving.Saved, "Saved $shown in Frigate")
                        load(FrigateKind.Export)
                        return
                    }
                    "failed" -> {
                        done(FrigateSaving.Failed, "Frigate couldn't save $shown: ${job.error ?: "its export failed without saying why; Frigate's log has the reason"}.")
                        return
                    }
                    "cancelled" -> {
                        done(FrigateSaving.Failed, "Saving $shown was cancelled in Frigate.")
                        return
                    }
                    else -> saving = saving + (alertId to FrigateSaving.Working(job.percent))
                }
            } catch (e: FrigateException) {
                failures++
                // No longer known, or Frigate too old to say: the saved clips tell
                load(FrigateKind.Export)
                if (exports?.any { it.id == "export-$exportId" } == true) {
                    done(FrigateSaving.Saved, "Saved $shown in Frigate")
                    return
                }
                if (failures >= 5 || System.currentTimeMillis() - started > 30 * 60_000L) {
                    done(FrigateSaving.Failed, "Lost track of saving $shown: Frigate didn't say how its export $exportId went (${e.message}). It may still show in Saved.")
                    return
                }
            }
        }
    }

    /** What the Clips tab shows of a kind, for [camera] */
    fun list(kind: FrigateKind): List<FrigateAlert>? = when (kind) {
        FrigateKind.Alert -> if (camera == null) alerts else cameraAlerts
        FrigateKind.Detection -> detections
        FrigateKind.Export -> camera?.let { name -> exports?.filter { it.camera == name } } ?: exports
    }

    private fun setList(kind: FrigateKind, list: List<FrigateAlert>) {
        when (kind) {
            FrigateKind.Alert -> if (camera == null) alerts = list else cameraAlerts = list
            FrigateKind.Detection -> detections = list
            FrigateKind.Export -> exports = list
        }
    }

    private fun pagingKey(kind: FrigateKind) = "${kind.api}/${camera ?: ""}"

    /** The cameras the Clips tab can be narrowed to: those in Frigate's configuration, and any with clips, by name */
    val cameraChoices: List<String>
        get() {
            val names = captureTimes.orEmpty().keys.mapTo(HashSet()) { it.substringAfterLast('/') }
            listOf(alerts, cameraAlerts, detections, exports).forEach { list -> list?.forEach { names += it.camera } }
            return names.sortedBy { frigateCameraName(it).lowercase() }
        }

    fun chooseCamera(chosen: String?) {
        if (chosen == camera) return
        AppLog.i("Frigate", "Clips tab: " + (chosen?.let { "only $it" } ?: "every camera"))
        camera = chosen
        cameraAlerts = null
        detections = null
        listErrors = emptyMap()
        moreErrors = emptyMap()
    }

    fun error(kind: FrigateKind): String? = if (kind == FrigateKind.Alert) error else listErrors[kind]

    /** Asks Frigate for the detections or the saved clips; the alerts follow on their own */
    suspend fun load(kind: FrigateKind) {
        if ((kind == FrigateKind.Alert && camera == null) || settingsNeeded) return
        val asked = camera
        try {
            val list = if (kind == FrigateKind.Export) client.exports() else client.reviews(kind, camera = asked)
            // Another camera chosen meanwhile
            if (camera != asked) return
            if (kind == FrigateKind.Export) exports = list else setList(kind, newestPage(list, list(kind), pagingKey(kind)))
            listErrors = listErrors - kind
        } catch (e: FrigateException) {
            listErrors = listErrors + (kind to (e.message ?: "Frigate didn't answer"))
        }
    }

    /** The page before the oldest in the list, added at its end: the Clips tab asks for it as it nears the end, as do the clips full screen */
    suspend fun loadMore(kind: FrigateKind) {
        val key = pagingKey(kind)
        val asked = camera
        if (kind == FrigateKind.Export || settingsNeeded || moreToLoad[key] != true || kind in loadingMore) return
        val oldest = list(kind)?.lastOrNull() ?: return
        loadingMore = loadingMore + kind
        val older = try {
            val page = client.reviews(kind, before = oldest.startTime, camera = asked)
            if (camera != asked) return
            val current = list(kind) ?: return
            val known = current.mapTo(HashSet()) { it.id }
            val older = page.filter { it.id !in known }
            setList(kind, current + older)
            moreToLoad = moreToLoad + (key to (page.size >= ALERTS_PAGE))
            moreErrors = moreErrors - kind
            AppLog.i("Frigate", "${older.size} older ${kind.api}s" + (older.lastOrNull()?.let { ", back to " + java.time.Instant.ofEpochMilli((it.startTime * 1000).toLong()).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().withSecond(0).withNano(0) } ?: "") +
                if (page.size < ALERTS_PAGE) ": all Frigate has" else "")
            older
        } catch (e: FrigateException) {
            moreErrors = moreErrors + (kind to (e.message ?: "Frigate didn't answer"))
            return
        } finally {
            // Before the recordings are checked, which takes a while: the next page can come meanwhile
            loadingMore = loadingMore - kind
        }
        if (kind == FrigateKind.Alert) {
            // One at a time, as for the newest
            for (alert in older) {
                val found = try { client.hasVideo(alert) } catch (_: FrigateException) { break }
                when {
                    found == true && alert.id in noVideo -> noVideo -= alert.id
                    found == false && alert.id !in noVideo -> noVideo += alert.id
                }
            }
        }
    }

    /** The newest page, then the older ones already loaded past it in [previous], which a refresh keeps */
    fun newestPage(page: List<FrigateAlert>, previous: List<FrigateAlert>?, key: String = pagingKey(FrigateKind.Alert)): List<FrigateAlert> {
        val oldest = page.lastOrNull()
        if (page.size < ALERTS_PAGE || oldest == null) {
            // A short page is all Frigate has
            moreToLoad = moreToLoad + (key to false)
            return page
        }
        val ids = page.mapTo(HashSet()) { it.id }
        val older = previous.orEmpty().filter { it.startTime < oldest.startTime && it.id !in ids }
        // Unless the same page already turned out to be the last
        if (moreToLoad[key] == null || (older.isEmpty() && !(moreToLoad[key] == false && previous?.lastOrNull()?.id == oldest.id))) {
            moreToLoad = moreToLoad + (key to true)
        }
        return page + older
    }
}

/** Where saving a clip at Frigate is (see [FrigateFeed.save]) */
sealed interface FrigateSaving {
    data class Working(val percent: Double?) : FrigateSaving
    data object Saved : FrigateSaving
    data object Failed : FrigateSaving
}

/** Null while Frigate isn't set up */
@Composable
fun rememberFrigateFeed(server: FrigateServer, onCertificateAccepted: (String) -> Unit): FrigateFeed? {
    if (!server.isSet && !server.trustsFirstCertificate) return null
    val feed = remember(server) { FrigateFeed(FrigateClient(server)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    LaunchedEffect(feed, feed.playing == null) {
        if (feed.playing != null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Each start reads Frigate's pre_capture and post_capture again
            feed.client.forgetCaptureTimes()
            while (true) {
                var nextTry = ALERTS_REFRESH_MS
                val requested = feed.refreshRequests.value
                try {
                    val latest = feed.client.alerts()
                    // The unfiltered alerts, for the row; the Clips tab asks for a camera's itself
                    feed.alerts = feed.newestPage(latest, feed.alerts, "${FrigateKind.Alert.api}/")
                    feed.error = null
                    feed.lastQueryAt = System.currentTimeMillis()
                    feed.failedQueries = 0
                    if (server.certPin.isEmpty() && feed.client.seenCertPin.isNotEmpty()) onCertificateAccepted(feed.client.seenCertPin)
                    feed.settingsNeeded = false
                    if (feed.version == null) {
                        // Only for the settings: alerts carry on without it (the exception logs itself)
                        try {
                            feed.version = feed.client.version().takeIf { it.isNotEmpty() }
                            AppLog.i("Frigate", "Version ${feed.version}")
                        } catch (_: FrigateException) {
                        }
                        // Once per start, for the Frigate dialog and the log
                        feed.client.loadCaptureTimes().takeIf { it.isNotEmpty() }?.let { feed.captureTimes = it }
                    }
                    // One at a time: if the login stops working, it's only tried once
                    for (alert in latest) {
                        // A newer list is waiting
                        if (feed.refreshRequests.value != requested) break
                        when (feed.client.hasVideo(alert)) {
                            true -> feed.noVideo -= alert.id
                            false -> feed.noVideo += alert.id
                            null -> Unit
                        }
                    }
                } catch (e: FrigateException) {
                    feed.error = e.message
                    feed.failedQueries++
                    feed.settingsNeeded = e.stopRetrying
                    feed.changedCertificate = feed.client.changedCertPin
                    // Asking again with a refused login could get it locked out
                    if (e.stopRetrying) break
                    if (e.unreachable) nextTry = ALERTS_UNREACHABLE_RETRY_MS
                }
                val requestedNow = withTimeoutOrNull(nextTry) { feed.refreshRequests.first { it != requested } }
                // Changes come in bursts while an alert goes on
                if (requestedNow != null) delay(SOCKET_REFRESH_GAP_MS)
            }
        }
    }

    // Only once a query has worked: it has logged in, so a refused login isn't tried again here
    val canConnect = feed.lastQueryAt != null && !feed.settingsNeeded
    LaunchedEffect(feed, canConnect) {
        if (!canConnect) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var wait = SOCKET_FIRST_RETRY_MS
            try {
                while (true) {
                    val problem = feed.client.watchAlerts(
                        onConnected = {
                            wait = SOCKET_FIRST_RETRY_MS
                            feed.socketConnectedAt = System.currentTimeMillis()
                            feed.socketProblem = null
                            AppLog.i("Frigate", "Live connection made")
                            // Anything that happened while it was down
                            feed.refreshRequests.update { it + 1 }
                        },
                        onAlertChanged = { feed.refreshRequests.update { it + 1 } },
                    )
                    feed.socketConnectedAt = null
                    feed.socketProblem = problem
                    AppLog.w("Frigate", "Live connection lost: $problem")
                    delay(wait)
                    wait = (wait * 2).coerceAtMost(SOCKET_LAST_RETRY_MS)
                }
            } finally {
                feed.socketConnectedAt = null
            }
        }
    }
    return feed
}

/**
 * The Clips tab: Frigate's latest alerts, its detections, or the clips saved in Frigate (its
 * exports), chosen in a row under the top bar's tabs when more than one of [kinds] is on, newest
 * first. Alerts and detections get a titled row per day, older ones coming as the rows near their
 * end; saved clips filed in cases a row per case; the rows scroll sideways, and up and down. Other
 * saved clips are on two rows that scroll sideways. OK plays a clip.
 */
@Composable
fun FrigateClipsTab(
    feed: FrigateFeed?,
    kinds: List<FrigateKind>,
    kind: FrigateKind,
    onKindChange: (FrigateKind) -> Unit,
    onSetUp: () -> Unit,
    tabFocus: FocusRequester,
    modifier: Modifier = Modifier,
) {
    if (feed == null) {
        SettingsPrompt(null, "Set up Frigate", onSetUp, modifier)
        return
    }
    if (feed.settingsNeeded) {
        SettingsPrompt(feed.error, if (feed.changedCertificate != null) "Review the certificate" else "Open Frigate settings", onSetUp, modifier)
        return
    }
    // Asked again every 30 s while it shows, like the alerts
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(feed, kind, feed.camera) {
        if (kind == FrigateKind.Alert && feed.camera == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                feed.load(kind)
                delay(ALERTS_REFRESH_MS)
            }
        }
    }
    val kindTabs = remember(kinds.size) { List(kinds.size) { FocusRequester() } }
    Column(
        modifier = modifier
            // Down from the top bar lands on the lists' names, which are to one side, rather than on a tile
            .focusProperties {
                onEnter = {
                    if (kinds.size > 1 && requestedFocusDirection == FocusDirection.Down) {
                        kindTabs.getOrNull(kinds.indexOf(kind))?.requestFocus()
                    }
                }
            }
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // The lists' names, if more than one, and at the right the camera filter
        SubTabRow(
            titles = if (kinds.size > 1) kinds.map { it.title } else emptyList(),
            selected = kinds.indexOf(kind).coerceAtLeast(0),
            onSelect = { onKindChange(kinds[it]) },
            inset = EdgePadding,
            // Room to move to a name without landing on a tile: 20 in all, with the column's 8
            below = 12.dp,
            itemModifier = { index -> Modifier.focusRequester(kindTabs[index]).focusProperties { up = tabFocus } },
            trailing = { CameraFilter(feed, Modifier.focusProperties { up = tabFocus }) },
        )
        val shown = feed.list(kind)
        val problem = feed.error(kind)
        val content = Modifier.weight(1f).fillMaxWidth()
        when {
            shown == null -> AlertsMessage(problem ?: "Loading…", content, isError = problem != null)
            shown.isEmpty() && problem == null -> AlertsMessage(emptyText(kind, feed.camera), content)
            else -> Column(modifier = content) {
                if (problem != null) {
                    Text(
                        problem,
                        style = MaterialTheme.typography.bodySmall,
                        color = ErrorColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = PanelItemSpacing),
                    )
                }
                if (kind != FrigateKind.Export) {
                    SectionRows(feed, kind, daySections(shown), byDay = true, Modifier.weight(1f).fillMaxWidth())
                } else if (shown.any { it.caseName != null }) {
                    SectionRows(feed, kind, caseSections(shown), byDay = false, Modifier.weight(1f).fillMaxWidth())
                } else {
                    TwoRowGrid(
                        items = shown,
                        key = { it.id },
                        onSelect = { feed.playing = it },
                        selectKey = feed.returnTo,
                        onSelected = { feed.returnTo = null },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    ) { alert -> AlertTile(feed.client, alert, hasNoVideo = alert.id in feed.noVideo) }
                }
            }
        }
    }
}

private fun emptyText(kind: FrigateKind, camera: String?): String {
    val from = camera?.let { " from ${frigateCameraName(it)}" } ?: ""
    return when (kind) {
        FrigateKind.Alert -> "No alerts$from kept in Frigate"
        FrigateKind.Detection -> "No detections$from kept in Frigate"
        FrigateKind.Export -> if (camera == null) "No clips saved in Frigate. Clips exported in Frigate's Export page show here." else "No clips$from saved in Frigate"
    }
}

/**
 * After the Clips tab's list names, a dimmed button: every camera's clips, or one camera's, chosen in
 * a menu that OK opens. Brighter while it narrows the lists, so it's seen.
 */
@Composable
private fun CameraFilter(feed: FrigateFeed, modifier: Modifier) {
    var menu by remember { mutableStateOf(false) }
    val choices = feed.cameraChoices
    Box {
        val colors = MaterialTheme.colorScheme
        Surface(
            onClick = { menu = true },
            modifier = modifier.fillMaxHeight(),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = RaisedSurface,
                contentColor = if (feed.camera != null) colors.onSurface else FaintText,
                focusedContainerColor = colors.onSurface,
                focusedContentColor = colors.inverseOnSurface,
            ),
        ) {
            Box(Modifier.fillMaxHeight().padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                Text(
                    (feed.camera?.let { frigateCameraName(it) } ?: "All cameras") + " ▾",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Normal),
                )
            }
        }
        if (menu) {
            val all = listOf<String?>(null) + choices
            ContextMenu(
                title = null,
                actions = all.map { camera ->
                    val name = camera?.let { frigateCameraName(it) } ?: "All cameras"
                    MenuAction(if (camera == feed.camera) "✓  $name" else name) { feed.chooseCamera(camera) }
                },
                onDismiss = { menu = false },
                placement = MenuPlacement.Below,
                initialIndex = all.indexOf(feed.camera).coerceAtLeast(0),
            )
        }
    }
}

private val DayTitleHeight = 24.dp

// Between a day's title and its tiles
private val DayTilesGap = 4.dp

/** A titled run of clips in a list's order: a day's alerts or detections, or a case's saved clips */
private class ClipSection(val key: String, val title: String?, val clips: List<FrigateAlert>)

/** Runs of clips in the same case, in the list's order (see FrigateClient.exports); those in none come first, untitled */
private fun caseSections(clips: List<FrigateAlert>): List<ClipSection> =
    runs(clips) { it.caseName }.map { ClipSection("case-" + (it.first().caseName ?: ""), it.first().caseName, it) }

/** Runs of clips that started on the same day, in the TV's time zone */
private fun daySections(clips: List<FrigateAlert>): List<ClipSection> =
    runs(clips) { it.day }.map { ClipSection("day-" + it.first().day, null, it) }

private fun <K> runs(clips: List<FrigateAlert>, by: (FrigateAlert) -> K): List<List<FrigateAlert>> =
    clips.fold(mutableListOf<MutableList<FrigateAlert>>()) { runs, clip ->
        val run = runs.lastOrNull()
        if (run != null && by(run.last()) == by(clip)) run.add(clip) else runs.add(mutableListOf(clip))
        runs
    }

/** The day a clip started on, in the TV's time zone */
private val FrigateAlert.day: LocalDate
    get() = Instant.ofEpochMilli((startTime * 1000).toLong()).atZone(ZoneId.systemDefault()).toLocalDate()

/** "Today", "Yesterday", then e.g. "Monday, November 30" in the TV's language, with the year when it isn't this one */
@Composable
private fun dayTitle(day: LocalDate): String {
    val today = LocalDate.now()
    return when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> DateUtils.formatDateTime(
            LocalContext.current,
            day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE,
        )
    }
}

/**
 * Clips in sections, one row per section that scrolls sideways, each titled: a day's alerts or
 * detections ([byDay], their tiles giving only the time), or a case's saved clips, those in no case
 * first, untitled. The rows scroll up and down, two showing at a time. Near the end of alerts or
 * detections, the next page is asked for; under the last row, what's happening with it.
 */
@Composable
private fun SectionRows(feed: FrigateFeed, kind: FrigateKind, sections: List<ClipSection>, byDay: Boolean, modifier: Modifier) {
    val listState = rememberLazyListState()
    // Each row keeps its place while scrolled out of view
    val rowStates = remember { mutableMapOf<String, LazyListState>() }
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    val nearEnd = remember(sections) { sections.flatMap { it.clips }.takeLast(10).mapTo(HashSet()) { it.id } }
    // Back from a clip, the selection goes to the tile watched last, as on the two rows
    LaunchedEffect(feed.returnTo) {
        val id = feed.returnTo ?: return@LaunchedEffect
        val sectionIndex = sections.indexOfFirst { section -> section.clips.any { it.id == id } }
        if (sectionIndex >= 0) {
            val section = sections[sectionIndex]
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == section.key }) listState.scrollToItem(sectionIndex)
            withFrameNanos { }
            rowStates[section.key]?.let { row ->
                if (row.layoutInfo.visibleItemsInfo.none { it.key == id }) row.scrollToItem(section.clips.indexOfFirst { it.id == id })
            }
            withFrameNanos { } // let the row lay out, so the tile is composed and focusable
            runCatching { requesters[id]?.requestFocus() }
        }
        feed.returnTo = null
    }
    BoxWithConstraints(modifier) {
        // Two rows fit exactly, with the gap between them: each its title, then its tiles, close
        // under the title, with room for the selected one to grow below
        val tileHeight = (maxHeight - PanelItemSpacing) / 2 - DayTitleHeight - DayTilesGap - TileGrowRoom
        androidx.compose.foundation.lazy.LazyColumn(
            state = listState,
            // Rows cut off show into half of the margin above and below, fading out, as the cards do
            modifier = Modifier
                .extendVertically(CardPeek, CardPeek)
                .fillMaxSize()
                .fadingEdges(up = { listState.canScrollBackward }, down = { listState.canScrollForward })
                .focusRestorer(),
            contentPadding = PaddingValues(vertical = CardPeek),
            verticalArrangement = Arrangement.spacedBy(PanelItemSpacing),
        ) {
            sections.forEach { section ->
                item(key = section.key) {
                    // The last row in view, or the one before it: the next page is asked for. Sideways, a
                    // long day's last tiles wouldn't be reached, so moving down to it is enough
                    if (byDay && section === sections.last()) LaunchedEffect(section.key, section.clips.size) { feed.loadMore(kind) }
                    Column {
                        val title = if (byDay) dayTitle(section.clips.first().day) else section.title
                        if (title != null) {
                            Text(
                                title,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.padding(start = EdgePadding).height(DayTitleHeight),
                            )
                        }
                        LazyRow(
                            state = rowStates.getOrPut(section.key) { LazyListState() },
                            // A row clips only sideways, so the selected tile, 10% larger, grows over the gap above
                            modifier = Modifier.fillMaxWidth().height(DayTilesGap + tileHeight + TileGrowRoom).focusRestorer(),
                            contentPadding = PaddingValues(start = EdgePadding, end = EdgePadding, top = DayTilesGap, bottom = TileGrowRoom),
                            horizontalArrangement = Arrangement.spacedBy(TileSpacing / 2),
                        ) {
                            itemsIndexed(section.clips, key = { _, clip -> clip.id }) { _, clip ->
                                if (clip.id in nearEnd) LaunchedEffect(clip.id) { feed.loadMore(kind) }
                                Card(
                                    onClick = { feed.playing = clip },
                                    modifier = Modifier
                                        .height(tileHeight)
                                        .aspectRatio(16f / 9f)
                                        .focusRequester(requesters.getOrPut(clip.id) { FocusRequester() }),
                                ) {
                                    AlertTile(feed.client, clip, hasNoVideo = clip.id in feed.noVideo, timeOnly = byDay)
                                }
                            }
                        }
                    }
                }
            }
            if (kind != FrigateKind.Export && (kind in feed.loadingMore || feed.moreErrors[kind] != null)) {
                item(key = "end") {
                    Text(
                        feed.moreErrors[kind] ?: "Loading older ${kind.api}s…",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (kind in feed.loadingMore) MaterialTheme.colorScheme.onSurfaceVariant else ErrorColor,
                        modifier = Modifier.padding(horizontal = EdgePadding),
                    )
                }
            }
        }
    }
}

/** The clip picked in the grid or the row, full screen. With [minimizeStreams], it waits for the cameras' players to release first. */
@Composable
fun FrigateClipPlayer(feed: FrigateFeed, minimizeStreams: Boolean) {
    feed.playing?.let { alert ->
        // The list it came from
        val alerts = feed.list(alert.kind).orEmpty()
        val index = alerts.indexOfFirst { it.id == alert.id }
        // Going through the clips goes on past the last page
        LaunchedEffect(alert.id) { if (index >= alerts.size - 5) feed.loadMore(alert.kind) }
        ClipPlayer(
            feed = feed,
            client = feed.client,
            alert = alert,
            // Newest first, as in the row and the grid
            newer = alerts.getOrNull(index - 1).takeIf { index >= 0 },
            older = alerts.getOrNull(index + 1).takeIf { index >= 0 },
            minimizeStreams = minimizeStreams,
            onOpen = { feed.playing = it },
            onDismiss = {
                feed.returnTo = alert.id
                feed.playing = null
            },
        )
    }
}

/** What the row above the app tiles shows, the alerts of the last days; empty if there's nothing to go up to */
val FrigateFeed.rowAlerts: List<FrigateAlert>
    get() {
        if (settingsNeeded) return emptyList()
        val since = System.currentTimeMillis() / 1000.0 - ALERTS_WITHIN_DAYS * 24 * 3600
        return alerts.orEmpty().filter { (it.endTime ?: Double.MAX_VALUE) > since }
    }

/** Frigate answered and has nothing in the last days: not while it's unreachable, when there's no knowing */
val FrigateFeed.noRecentAlerts: Boolean get() = alerts != null && rowAlerts.isEmpty() && error == null && !settingsNeeded

/** The same alerts as the Alerts tab, in one row the size of the app tiles. */
@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
fun FrigateAlertsRow(
    feed: FrigateFeed,
    // On screen, whether or not the remote is on it
    shown: Boolean,
    // Up from an app tile comes here: the first card, the newest alert
    firstCardFocus: FocusRequester,
    // Where up goes from the card on screen in this 0-based slot
    upFocus: (slot: Int) -> FocusRequester,
    // Down from any card: the app tiles, which wait below this row while it shows
    downFocus: FocusRequester,
    onEnter: () -> Unit,
    // Go back to the app tiles: Back, or nothing left in the row
    onLeave: () -> Unit,
) {
    val items = feed.rowAlerts
    val listState = rememberLazyListState()
    ScrollBackOnHomePress(listState)
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    var focusedId by remember { mutableStateOf<String?>(null) }
    var focusedIndex by remember { mutableIntStateOf(0) }
    var pendingFocus by remember { mutableStateOf<String?>(null) }

    // Starts from the newest next time, including one that arrived while hidden
    val newestId = items.firstOrNull()?.id
    LaunchedEffect(shown, newestId) { if (!shown) listState.scrollToItem(0) }
    // On screen, the row would keep to the card it starts on, with a new alert out of sight before it
    val wasAtStart = remember(newestId) {
        Snapshot.withoutReadObservation { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
    }
    LaunchedEffect(newestId) { if (wasAtStart) listState.scrollToItem(0) }

    // Worked out before the card is removed, when focus is still known to be on it
    val lostFocus = remember(items) { focusedId != null && items.none { it.id == focusedId } }
    LaunchedEffect(items) {
        if (!lostFocus) return@LaunchedEffect
        val next = items.getOrNull(focusedIndex) ?: items.lastOrNull()
        if (next != null) pendingFocus = next.id else onLeave()
    }

    LaunchedEffect(feed.returnTo) {
        val id = feed.returnTo ?: return@LaunchedEffect
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) {
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == id }) {
                listState.scrollToItem((index - LastFocusSlot).coerceAtLeast(0))
            }
            pendingFocus = id
        }
        feed.returnTo = null
    }

    LaunchedEffect(pendingFocus, items) {
        val id = pendingFocus ?: return@LaunchedEffect
        withFrameNanos { } // let the row lay out, so the card is composed and focusable
        runCatching { requesters[id]?.requestFocus() }
        pendingFocus = null
    }

    if (items.isEmpty()) return

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val cardWidth = tileWidth(maxWidth)
        val firstPositionPx = with(LocalDensity.current) { (EdgePadding + (cardWidth + TileSpacing) * FocusSlot).toPx() }
        val lastPositionPx = with(LocalDensity.current) { (EdgePadding + (cardWidth + TileSpacing) * LastFocusSlot).toPx() }
        val scrollSpec = remember(firstPositionPx, lastPositionPx) { scrollOutsideOf(firstPositionPx, lastPositionPx) }

        CompositionLocalProvider(LocalBringIntoViewSpec provides scrollSpec) {
            LazyRow(
                state = listState,
                modifier = Modifier
                    // Coming back down from the camera or the side panel lands on the card that was left
                    .focusRestorer()
                    .onPreviewKeyEvent { event ->
                        if (event.key != Key.Back && event.key != Key.Escape) return@onPreviewKeyEvent false
                        if (event.type == KeyEventType.KeyUp) onLeave()
                        true
                    },
                // The same height as the app tiles, so the rows take turns in one space
                contentPadding = PaddingValues(horizontal = EdgePadding, vertical = TileGrowRoom),
                horizontalArrangement = Arrangement.spacedBy(TileSpacing),
            ) {
                itemsIndexed(items, key = { _, alert -> alert.id }) { index, alert ->
                    val requester = requesters.getOrPut(alert.id) { FocusRequester() }
                    Card(
                        onClick = { feed.playing = alert },
                        modifier = Modifier
                            .width(cardWidth)
                            .aspectRatio(16f / 9f)
                            .then(if (index == 0) Modifier.focusRequester(firstCardFocus) else Modifier)
                            .focusRequester(requester)
                            .focusProperties {
                                up = upFocus(listState.slotOnScreen(alert.id))
                                down = downFocus
                                if (index == 0) left = FocusRequester.Cancel
                                if (index == items.lastIndex) right = FocusRequester.Cancel
                            }
                            .onFocusChanged { state ->
                                if (state.hasFocus) {
                                    focusedId = alert.id
                                    focusedIndex = index
                                    onEnter()
                                } else if (focusedId == alert.id) {
                                    focusedId = null
                                }
                            },
                    ) {
                        AlertTile(feed.client, alert, hasNoVideo = alert.id in feed.noVideo)
                    }
                }
            }
        }
    }
}

/** A button to a tab's settings in the middle of the tab, under what went wrong, if anything */
@Composable
fun SettingsPrompt(
    problem: String?,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier,
    buttonModifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (problem != null) {
                Text(
                    problem,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ErrorColor,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = EdgePadding),
                )
            }
            Button(onClick = onClick, modifier = buttonModifier) { Text(label) }
        }
    }
}

@Composable
private fun AlertsMessage(text: String, modifier: Modifier, isError: Boolean = false) {
    // An error in the middle, larger, under the disconnected icon: it's all the tab has to show
    if (isError) {
        Box(modifier.padding(horizontal = EdgePadding), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                MdiIcon("mdi:lan-disconnect", size = 48.dp, color = ErrorColor)
                Text(text, style = MaterialTheme.typography.titleMedium, color = ErrorColor, textAlign = TextAlign.Center)
            }
        }
        return
    }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (isError) ErrorColor else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = EdgePadding),
    )
}

@Composable
private fun AlertTile(client: FrigateClient, alert: FrigateAlert, hasNoVideo: Boolean, timeOnly: Boolean = false) {
    val thumbnail by produceState<ImageBitmap?>(null, alert.id) { value = client.thumbnail(alert) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        thumbnail?.let {
            Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        // On a shade at the bottom, readable over any picture
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.8f))))
                // Long text stops before the red X
                .padding(start = 10.dp, end = if (hasNoVideo) 36.dp else 10.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Text(
                alert.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                alertTime(alert, timeOnly),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (hasNoVideo) NotLiveMark(Modifier.align(Alignment.BottomEnd).padding(6.dp))
    }
}

/** e.g. "14:32" today, "Oct 30, 14:32" before, only the time with [timeOnly]; in the TV's language and 12 or 24-hour clock */
@Composable
private fun alertTime(alert: FrigateAlert, timeOnly: Boolean = false): String {
    val context = LocalContext.current
    val millis = (alert.startTime * 1000).toLong()
    val flags = DateUtils.FORMAT_SHOW_TIME or
        if (timeOnly || DateUtils.isToday(millis)) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
    val time = DateUtils.formatDateTime(context, millis, flags)
    return if (alert.endTime == null) "$time · going on" else time
}

/**
 * An alert's clip, full screen, with its sound if it was recorded. Left opens the newer alert and
 * right the older one, Back closes. OK or Up opens seek mode: there OK pauses and plays, Left and
 * Right move the play head 10 s and the clip goes there, holding them moves it on until they're let
 * go, and Back or Down leaves it. A press of Left that would go past the clip's start asks Frigate for
 * the recording before it and goes back as far as there is; Right at the end adds up to 10 s of the
 * recording after it and goes on from where it is. Where Frigate has nothing more, a red mark shows
 * at that end of the bar. ⏩ and ⏪ change the speed, 1×, 2× or 4×, and ⏯ pauses, in either.
 * In seek mode, Up selects Save at the top right (alerts and detections only), and OK there opens
 * "Save clip" (see [FrigateSaveClipDialog]); Down or Back goes back to the bar. The remote's ⏺
 * (`KEYCODE_MEDIA_RECORD`) opens it at once, in either mode.
 */
@OptIn(UnstableApi::class)
@Composable
private fun ClipPlayer(
    feed: FrigateFeed,
    client: FrigateClient,
    alert: FrigateAlert,
    newer: FrigateAlert?,
    older: FrigateAlert?,
    minimizeStreams: Boolean,
    onOpen: (FrigateAlert) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    // What went wrong, or what it waits for; nothing while it starts (see ClipStarting)
    var status by remember { mutableStateOf<String?>(null) }
    var ended by remember { mutableStateOf(false) }
    // Until the clip's first picture, black hides the last picture of the alert before
    var showingVideo by remember { mutableStateOf(false) }
    // Why there's no picture while the clip plays (its sound, say), once that has lasted CLIP_NO_PICTURE_MS
    var noPicture by remember { mutableStateOf<String?>(null) }
    var seeking by remember { mutableStateOf(false) }
    // Where Left or Right holds the play head, in ms, until the key is let go and the clip goes there
    var head by remember { mutableStateOf<Long?>(null) }
    var speed by remember { mutableFloatStateOf(1f) }
    var playing by remember { mutableStateOf(true) }
    // The times the clip covers at Frigate, in seconds since 1970, which Left at its start and Right at
    // its end widen in seek mode; null for saved clips, which are files
    var window by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    // Frigate has no recording before the clip's start, or past its end: a red mark at that end of the bar
    var noneBefore by remember { mutableStateOf(false) }
    var noneAfter by remember { mutableStateOf(false) }
    // Asking Frigate for a wider clip, until it plays
    var extending by remember { mutableStateOf(false) }
    // "Adding 8 seconds to the beginning": while the wider clip comes, and 1.5 s after it plays
    var widening by remember { mutableStateOf<String?>(null) }
    var wideningShown by remember { mutableStateOf<Job?>(null) }
    // In seek mode, Up selects Save, and OK there opens "Save clip"
    var saveSelected by remember { mutableStateOf(false) }
    var savingClip by remember { mutableStateOf(false) }
    val canSave = alert.kind != FrigateKind.Export && window != null
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val frame = remember { AspectRatioFrameLayout(context).apply { resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT } }
    val video = remember {
        SurfaceView(context).also {
            frame.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }
    val player = remember {
        // A PPS that Frigate's clips of some cameras have cut short is completed for the decoder
        ExoPlayer.Builder(context, PpsRepairRenderersFactory(context))
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(client.http)))
            .build()
            .apply {
                // Other apps' sound pauses meanwhile
                setAudioAttributes(
                    AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                    true,
                )
                setVideoSurfaceView(video)
            }
    }
    val playerWatch = remember(player) { PlayerWatch(player, "Clip player") }

    LaunchedEffect(player, alert.id) {
        AppLog.i("FrigateClip", "${alert.camera} ${alert.id}: opening, minimize streams ${if (minimizeStreams) "on" else "off"}")
        ended = false
        showingVideo = false
        noPicture = null
        seeking = false
        head = null
        noneBefore = false
        noneAfter = false
        extending = false
        // The cameras stop for the clip, but on older TVs their decoders are only free once their
        // players have finished releasing, which can take longer than Media3 waits
        if (minimizeStreams) playerWatch.awaitOthersGone { status = "Waiting for other decoders to release…" }
        status = null
        val padding = if (alert.kind == FrigateKind.Export) FrigateCapture.None else LauncherPrefs(context).clipPadding
        window = if (alert.videoPath == null) client.clipWindow(alert, padding) else null
        player.setMediaItem(MediaItem.fromUri(window?.let { client.clipUrl(alert, it.first, it.second) } ?: client.clipUrl(alert, padding)))
        player.playWhenReady = true
        player.prepare()
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                ended = state == Player.STATE_ENDED
                when (state) {
                    Player.STATE_READY -> status = null
                    Player.STATE_ENDED -> status = "Clip ended · OK plays it again"
                    else -> Unit
                }
            }

            override fun onRenderedFirstFrame() {
                showingVideo = true
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                playing = playWhenReady
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) frame.setAspectRatio(size.width.toFloat() / size.height)
            }

            override fun onPlayerError(error: PlaybackException) {
                status = describeClipError(error, alert)
                AppLog.w("FrigateClip", "${alert.camera} ${alert.id}: ${error.errorCodeName}", error)
            }
        }
        player.addListener(listener)
        onDispose { playerWatch.release() }
    }
    LifecycleStartEffect(player) { onStopOrDispose { player.pause() } }
    // What Media3 does with this clip, in the log
    DisposableEffect(player, alert.id) {
        val events = ClipEvents("${alert.camera} ${alert.id}")
        player.addAnalyticsListener(events)
        onDispose { player.removeAnalyticsListener(events) }
    }
    // Playing without a picture: say so instead of "Buffering…", and log what the clip's video is made of
    LaunchedEffect(player, alert.id, showingVideo) {
        if (showingVideo) return@LaunchedEffect
        var playedMs = 0L
        while (playedMs < CLIP_NO_PICTURE_MS) {
            delay(250)
            if (player.isPlaying) playedMs += 250
        }
        val url = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: return@LaunchedEffect
        val format = player.videoFormat
        val video = format?.let { f -> "${f.sampleMimeType?.substringAfter('/')?.uppercase() ?: "video"}${if (f.width > 0) " ${f.width}×${f.height}" else ""}" }
        val decoder = player.videoDecoderCounters?.let { "the decoder took ${it.queuedInputBufferCount} frames and returned none" } ?: "no decoder opened"
        AppLog.w("FrigateClip", "${alert.camera} ${alert.id}: playing for ${playedMs / 1000.0} s at ${player.currentPosition} ms without a picture; " +
            "video ${video ?: "none selected"}; ${videoCounters(player)}")
        val inspection = inspectClip(client.http, url)
        AppLog.w("FrigateClip", "${alert.camera} ${alert.id}: ${inspection.summary}")
        if (showingVideo) return@LaunchedEffect
        noPicture = when {
            format == null -> "This clip has no video the TV can play, only its sound."
            inspection.videoSamples > 0 && inspection.videoKeyframes == 0 ->
                "This clip's $video video has no frame marked as a keyframe, so the TV's player skips all of it and only the sound plays."
            else -> "The sound plays, but no picture came from this clip's $video video: $decoder. The log (tag FrigateClip) has what the clip is made of."
        }
    }

    fun leaveSeekMode() {
        seeking = false
        saveSelected = false
        head = null
        AppLog.i("FrigateClip", "${alert.id}: seek mode off")
    }
    fun togglePlay() {
        if (ended) player.seekTo(0)
        player.playWhenReady = ended || !player.playWhenReady
    }
    // Plays the clip of these times instead from [at] (ms into it), playing if it was. The player
    // starts there, so it never shows the clip's start on the way
    suspend fun widenTo(start: Long, end: Long, at: Long) {
        val wasPlaying = player.playWhenReady
        AppLog.i("FrigateClip", "${alert.id}: widened to $start–$end, " + window.let { "${(it?.first ?: start) - start} s before and ${end - (it?.second ?: end)} s after" })
        window?.let { (from, to) ->
            val before = from - start
            val added = if (before > 0) before else end - to
            wideningShown?.cancel()
            widening = "Adding $added second${if (added == 1L) "" else "s"} to the ${if (before > 0) "beginning" else "end"}"
        }
        window = start to end
        player.playWhenReady = false
        player.setMediaItem(MediaItem.fromUri(client.clipUrl(alert, start, end)), at)
        player.prepare()
        // Ready once its length is known
        withTimeoutOrNull(CLIP_WIDEN_TIMEOUT_MS) {
            while (player.playerError == null && (player.playbackState != Player.STATE_READY || player.duration == C.TIME_UNSET)) delay(20)
        }
        wideningShown = scope.launch {
            delay(1_500)
            widening = null
        }
        val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        if (at > length) player.seekTo(length)
        player.playWhenReady = wasPlaying
    }
    // A press past the start, [step] back from [at]: as much of it as Frigate has before the clip, landing at its start
    fun widenBefore(at: Long, step: Long) {
        val (start, end) = window ?: run {
            // A saved clip's file has nothing before it
            noneBefore = true
            player.seekTo(0)
            return
        }
        val wanted = start - ceil((step - at) / 1000.0).toLong()
        extending = true
        scope.launch {
            try {
                val found = try {
                    client.recordings(alert.camera, wanted.toDouble(), start.toDouble())
                } catch (_: FrigateException) {
                    player.seekTo(0)
                    return@launch
                }
                val earliest = found.filter { it.second > wanted }.minOfOrNull { it.first }
                if (earliest == null || earliest >= start - 0.5) {
                    AppLog.i("FrigateClip", "${alert.id}: Frigate has no recording in the ${start - wanted} s before the clip")
                    noneBefore = true
                    player.seekTo(0)
                    return@launch
                }
                noneBefore = earliest > wanted + 0.5
                // At the wider clip's start, whatever Frigate added: it starts on a keyframe, so the
                // step's exact place can be a second or two in, which looks like a failed step
                widenTo(maxOf(wanted, floor(earliest).toLong()), end, at = 0L)
            } finally {
                extending = false
            }
        }
    }
    // A press at the end: up to [step] of the recording after the clip, never past now, going on from [at]
    fun widenAfter(at: Long, step: Long) {
        val (start, end) = window ?: run {
            noneAfter = true
            return
        }
        val wanted = minOf(end + step / 1000, System.currentTimeMillis() / 1000)
        extending = true
        scope.launch {
            try {
                val found = if (wanted > end) {
                    try {
                        client.recordings(alert.camera, end.toDouble(), wanted.toDouble())
                    } catch (_: FrigateException) {
                        return@launch
                    }
                } else emptyList()
                val latest = found.filter { it.first < wanted }.maxOfOrNull { it.second }
                if (latest == null || latest <= end + 0.5) {
                    AppLog.i("FrigateClip", "${alert.id}: Frigate has no recording after the clip yet")
                    noneAfter = true
                    return@launch
                }
                noneAfter = latest < wanted - 0.5
                // The same start: the same place
                widenTo(start, minOf(wanted, ceil(latest).toLong()), at)
            } finally {
                extending = false
            }
        }
    }
    fun changeSpeed(step: Int) {
        val next = CLIP_SPEEDS.getOrElse(CLIP_SPEEDS.indexOf(speed) + step) { return }
        speed = next
        player.setPlaybackSpeed(next)
        AppLog.i("FrigateClip", "${alert.id}: speed ${next.toInt()}×")
    }

    CloseOnHomePress(onDismiss)
    Dialog(
        // Back leaves Save, then seek mode, first
        onDismissRequest = { if (saveSelected) saveSelected = false else if (seeking) leaveSeekMode() else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        // Again once "Save clip" closes
        LaunchedEffect(savingClip) { if (!savingClip) runCatching { focus.requestFocus() } }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    val down = event.type == KeyEventType.KeyDown
                    val first = down && event.nativeKeyEvent.repeatCount == 0
                    // Save selected: OK opens "Save clip", Down or Back go back to the bar, the rest wait
                    if (saveSelected) {
                        when (event.key) {
                            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> if (!down) {
                                AppLog.i("FrigateClip", "${alert.id}: Save clip")
                                savingClip = true
                            }
                            Key.MediaRecord -> if (first) savingClip = true
                            Key.DirectionDown -> if (first) saveSelected = false
                            Key.Escape -> if (!down) saveSelected = false
                            Key.Back -> return@onPreviewKeyEvent false
                            else -> Unit
                        }
                        return@onPreviewKeyEvent true
                    }
                    when (event.key) {
                        // On release, like Back
                        Key.Escape -> { if (!down) { if (seeking) leaveSeekMode() else onDismiss() }; true }
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                            if (!down) {
                                if (seeking || ended) togglePlay() else {
                                    seeking = true
                                    AppLog.i("FrigateClip", "${alert.id}: seek mode on")
                                }
                            }
                            true
                        }
                        Key.DirectionUp -> {
                            if (first && !seeking) {
                                seeking = true
                                AppLog.i("FrigateClip", "${alert.id}: seek mode on")
                            } else if (first && canSave) {
                                head = null
                                saveSelected = true
                            }
                            true
                        }
                        Key.DirectionDown -> { if (first && seeking) leaveSeekMode(); true }
                        Key.DirectionLeft, Key.DirectionRight -> {
                            val forward = event.key == Key.DirectionRight
                            val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
                            val next = if (forward) older else newer
                            val at = head ?: player.currentPosition
                            when {
                                !seeking -> if (down) next?.let(onOpen)
                                length == null || extending -> Unit
                                // A fresh press past the start widens the clip back; at the end, on. Held, the head stops there.
                                first && !forward && at < CLIP_SEEK_STEP_MS -> {
                                    head = null
                                    widenBefore(at, CLIP_SEEK_STEP_MS)
                                }
                                first && forward && (ended || at >= length - CLIP_EDGE_MS) -> {
                                    head = null
                                    widenAfter(at, CLIP_SEEK_STEP_MS)
                                }
                                // A press moves 10 s; held, every repeat moves on, crossing the clip in about 3 s
                                down -> {
                                    val step = if (first) CLIP_SEEK_STEP_MS else maxOf(CLIP_HOLD_STEP_MIN_MS, length / CLIP_HOLD_STEPS)
                                    head = ((head ?: player.currentPosition) + if (forward) step else -step).coerceIn(0L, length)
                                }
                                else -> head?.let { target ->
                                    head = null
                                    AppLog.i("FrigateClip", "${alert.id}: seek to ${target / 1000.0} s of ${length / 1000.0}")
                                    player.seekTo(target)
                                    // Again from there, if it had ended
                                    player.playWhenReady = player.playWhenReady || ended
                                }
                            }
                            true
                        }
                        // The remote's ⏺ opens "Save clip" at once, in either mode
                        Key.MediaRecord -> {
                            if (first && canSave) {
                                AppLog.i("FrigateClip", "${alert.id}: Save clip, from the record button")
                                savingClip = true
                            }
                            true
                        }
                        Key.MediaFastForward -> { if (first) changeSpeed(1); true }
                        Key.MediaRewind -> { if (first) changeSpeed(-1); true }
                        Key.MediaPlayPause -> { if (first) togglePlay(); true }
                        Key.MediaPlay -> { if (first && (!player.playWhenReady || ended)) togglePlay(); true }
                        Key.MediaPause -> { if (first) player.playWhenReady = false; true }
                        else -> false
                    }
                }
                .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = {
                    frame.apply {
                        // Display only: the keys are handled above
                        isFocusable = false
                        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (!showingVideo) Box(Modifier.fillMaxSize().background(Color.Black))
            ClipLabel(
                "${alert.title} · ${alertTime(alert)}",
                Modifier.align(Alignment.TopStart).padding(EdgePadding),
            )
            // In the middle, clear of the chevrons at the sides
            (status ?: noPicture)?.let { ClipLabel(it, Modifier.padding(horizontal = CLIP_MESSAGE_SIDES), centered = true) }
            // What a press past an end is adding, instead of "Buffering…"
            if (status == null && noPicture == null) widening?.let { ClipLabel(it, Modifier.padding(horizontal = CLIP_MESSAGE_SIDES), centered = true) }
            if (status == null && noPicture == null && widening == null && (!showingVideo || extending)) ClipStarting()
            if (status == null && showingVideo && !playing && !ended) {
                MdiIcon("mdi:play", size = 72.dp, color = Color.White)
            }
            Row(
                Modifier.align(Alignment.TopEnd).padding(EdgePadding),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Shown in seek mode, and while saving, to say how it goes
                val saving = feed.saving[alert.id]
                if (canSave && (seeking || saving is FrigateSaving.Working)) SaveClipButton(saving, saveSelected)
                // Clips always play on the TV's hardware video pipeline
                if (DebugOverlay.shown) PipelineLabel(gpu = false)
            }
            // In seek mode, Left and Right move the play head instead
            if (newer != null && !seeking) SwitchChevron("mdi:chevron-left", Modifier.align(Alignment.CenterStart))
            if (older != null && !seeking) SwitchChevron("mdi:chevron-right", Modifier.align(Alignment.CenterEnd))
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(), horizontalAlignment = Alignment.End) {
                if (speed != 1f) {
                    ClipLabel("${speed.toInt()}×", Modifier.padding(horizontal = EdgePadding, vertical = 12.dp))
                }
                if (ended && !seeking) NotLiveMark(Modifier.padding(EdgePadding), size = 36.dp)
                if (showingVideo) {
                    if (seeking) ClipSeekBar(player, alert, head, noneBefore, noneAfter) else ClipProgress(player, alert)
                }
            }
        }
        if (savingClip) {
            window?.let { (start, end) ->
                FrigateSaveClipDialog(feed, alert, start, end) {
                    savingClip = false
                    saveSelected = false
                }
            }
        }
    }
}

/** Save at the top right of a clip in seek mode, which Up selects; then how saving goes: "Saving 40%", "Saved" */
@Composable
private fun SaveClipButton(state: FrigateSaving?, selected: Boolean) {
    val (icon, label) = when (state) {
        is FrigateSaving.Working -> "mdi:content-save-move" to (state.percent?.let { "Saving ${it.toInt()}%" } ?: "Saving…")
        FrigateSaving.Saved -> "mdi:content-save-check" to "Saved"
        else -> "mdi:content-save" to "Save"
    }
    val content = if (selected) MaterialTheme.colorScheme.inverseOnSurface else Color.White
    Row(
        Modifier
            .background(if (selected) MaterialTheme.colorScheme.onSurface else Color.Black.copy(alpha = 0.7f), RoundedCornerShape(50))
            .padding(horizontal = 18.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MdiIcon(icon, size = 24.dp, color = content)
        Text(label, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"), color = content)
    }
}

/**
 * While a clip starts: it streams, playing once its first segment has come, so a spinner with
 * "Buffering…" shows only once that has taken 0.3 s, and no "Loading" that sounds like the whole clip
 * comes first.
 */
@Composable
private fun ClipStarting() {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(300)
        shown = true
    }
    val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(200), label = "clip starting")
    val angle by rememberInfiniteTransition(label = "clip starting")
        .animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "clip starting turn")
    Column(
        Modifier
            .graphicsLayer { this.alpha = alpha }
            .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Canvas(Modifier.size(48.dp).graphicsLayer { rotationZ = angle }) {
            drawArc(Color.White, startAngle = 0f, sweepAngle = 270f, useCenter = false,
                style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round))
        }
        Text("Buffering…", style = MaterialTheme.typography.titleMedium, color = Color.White)
    }
}

/** Seek mode's bar along the bottom: the time, the play head, and the clip's length. [head] is where Left or Right holds it, else it's where the clip is. */
@Composable
private fun ClipSeekBar(player: Player, alert: FrigateAlert, head: Long?, noneBefore: Boolean, noneAfter: Boolean, modifier: Modifier = Modifier) {
    val position by produceState(player.currentPosition to player.duration, player, alert.id) {
        while (true) {
            value = player.currentPosition to player.duration
            delay(CLIP_PROGRESS_INTERVAL_MS)
        }
    }
    // While a wider clip loads, its length isn't known yet: the old one's, so the head stays where it is
    // instead of going to the start
    var known by remember(alert.id) { mutableStateOf(0L) }
    val length = position.second.takeIf { it != C.TIME_UNSET && it > 0 }?.also { known = it } ?: known
    // Asked now, not taken from the last poll: once a key is let go, the poll still had the place from
    // before the seek, and the head flashed back there before jumping to where it was let go
    val shown = head ?: player.currentPosition
    val fraction = if (length > 0) (shown.toFloat() / length).coerceIn(0f, 1f) else 0f
    val digits = MaterialTheme.typography.titleMedium.copy(color = Color.White, fontFeatureSettings = "tnum")
    Row(
        modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.7f))))
            .padding(start = EdgePadding, end = EdgePadding, top = 48.dp, bottom = EdgePadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(clipTime(shown), style = digits, modifier = Modifier.widthIn(min = 56.dp))
        BoxWithConstraints(Modifier.weight(1f).height(24.dp), contentAlignment = Alignment.CenterStart) {
            Box(Modifier.fillMaxWidth().height(6.dp).background(Color.White.copy(alpha = 0.25f), RoundedCornerShape(3.dp)))
            Box(Modifier.fillMaxWidth(fraction).height(6.dp).background(Color.White, RoundedCornerShape(3.dp)))
            Box(Modifier.offset(x = maxWidth * fraction - 11.dp).size(22.dp).background(Color.White, CircleShape))
            // Frigate has no recording past this end: over the head, which stops there
            if (noneBefore) NoMoreMark(Modifier.offset(x = (-2).dp))
            if (noneAfter) NoMoreMark(Modifier.offset(x = maxWidth - 3.dp))
        }
        Text(clipTime(length), style = digits, textAlign = TextAlign.End, modifier = Modifier.widthIn(min = 56.dp))
    }
}

@Composable
private fun NoMoreMark(modifier: Modifier) {
    Box(modifier.size(width = 5.dp, height = 30.dp).background(ErrorColor, RoundedCornerShape(1.5.dp)))
}

/** "0:12", "1:02:03" */
private fun clipTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val (h, m, s) = Triple(total / 3600, total / 60 % 60, total % 60)
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** How far the clip has played, along the bottom of the screen */
@Composable
private fun ClipProgress(player: Player, alert: FrigateAlert, modifier: Modifier = Modifier) {
    val progress by produceState(0f, player, alert.id) {
        // While a wider clip loads, the old length, so the bar doesn't jump
        var known: Long? = null
        while (true) {
            player.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.let { known = it }
            value = clipProgress(player, alert, known)
            delay(CLIP_PROGRESS_INTERVAL_MS)
        }
    }
    Box(modifier.fillMaxWidth().height(CLIP_PROGRESS_HEIGHT).background(Color.White.copy(alpha = 0.3f))) {
        Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(MaterialTheme.colorScheme.onSurface))
    }
}

/**
 * 0 to 1. Until the player knows the clip's length, it's how long the alert lasted, up to now if
 * it's still going on.
 */
private fun clipProgress(player: Player, alert: FrigateAlert, known: Long?): Float {
    if (player.playbackState == Player.STATE_ENDED) return 1f
    val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: known
        ?: (((alert.endTime ?: (System.currentTimeMillis() / 1000.0)) - alert.startTime) * 1000).toLong()
    return if (length > 0) (player.currentPosition.toFloat() / length).coerceIn(0f, 1f) else 0f
}

/** A chip over the video, readable over any picture */
@Composable
private fun ClipLabel(text: String, modifier: Modifier = Modifier, centered: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = if (centered) TextAlign.Center else null,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
            .padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@OptIn(UnstableApi::class)
private fun describeClipError(error: PlaybackException, alert: FrigateAlert): String {
    val http = generateSequence(error.cause) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    return when {
        (http?.responseCode == 400 || http?.responseCode == 404) && alert.kind == FrigateKind.Export ->
            "Frigate no longer has this saved clip's file (HTTP ${http.responseCode}): it was deleted from Frigate's exports."
        http?.responseCode == 400 || http?.responseCode == 404 ->
            "Frigate kept no video of this ${alert.kind.api}: recording is off for this camera in Frigate (record: enabled), or the video is older than Frigate keeps it (record: retain)."
        http != null -> "Frigate answered HTTP ${http.responseCode} when asked for this clip"
        error.errorCode in PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED..PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            "The clip's download from Frigate stopped: the network connection failed (${error.errorCodeName})"
        error.errorCode in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
            "This clip's file is damaged or not an MP4 file this TV can read (${error.errorCodeName})"
        error.errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ->
            "This TV can't decode this clip's video, or has no free video decoder for it (${error.errorCodeName})"
        else -> "The TV's player refused this clip (${error.errorCodeName}). The log has the details."
    }
}
