package com.evofactory.homeboard

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.drawText
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * A dashboard's history graph card: its [entities] over the last [hours]. [minY] and [maxY] bound
 * its charts' scale, which grows past them to fit the data only with [fitY].
 */
class HaGraph(val entities: List<GraphEntity>, val hours: Double, val minY: Double?, val maxY: Double?, val fitY: Boolean)

/** An entity of a history graph, with the name and color the card gives it, if any */
class GraphEntity(val id: String, val name: String?, val color: Color?)

/** A state an entity took at [time], in milliseconds */
data class HaHistoryPoint(val time: Long, val state: String)

/** A history graph's place among a card's entities: see [SensorCard.graphs] */
fun isGraphKey(id: String) = id.startsWith("graph:")

/** Reads a history graph card: its entities (as strings or { entity, name, color } rows), hours_to_show and y axis */
fun parseGraph(card: JSONObject): HaGraph {
    val rows = card.optJSONArray("entities")
    val entities = (0 until (rows?.length() ?: 0)).mapNotNull { index ->
        when (val row = rows?.opt(index)) {
            is String -> GraphEntity(row, null, null)
            is JSONObject -> row.text("entity")?.let { GraphEntity(it, row.text("name"), cssColor(row.text("color"))) }
            else -> null
        }
    }.filter { it.id.contains('.') }.distinctBy { it.id }
    return HaGraph(
        entities,
        hours = card.optDouble("hours_to_show").takeIf { it > 0 } ?: 24.0,
        minY = card.optDouble("min_y_axis").takeUnless { it.isNaN() },
        maxY = card.optDouble("max_y_axis").takeUnless { it.isNaN() },
        fitY = card.optBoolean("fit_y_data"),
    )
}

private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }

// History is read again this often; changes in between are added as they come
private const val HISTORY_REFRESH_MS = 5 * 60_000L

/** A graph's states as read from Home Assistant, with the changes since, and [now], the graph's right edge */
private class HistoryState(
    val now: Long,
    private val history: Map<String, List<HaHistoryPoint>>,
    private val live: Map<String, List<HaHistoryPoint>>,
    // Whether Home Assistant has sent the history yet, and why it didn't the last time it was asked
    val loaded: Boolean,
    val failure: String?,
) {
    /** [id]'s states from [start] on, each change once, the first its state at [start] */
    fun series(id: String, start: Long): List<HaHistoryPoint> {
        val points = (history[id].orEmpty() + live[id].orEmpty()).sortedBy { it.time }
        val changes = points.filterIndexed { index, point -> index == 0 || points[index - 1].state != point.state }
        val before = changes.lastOrNull { it.time <= start }?.copy(time = start)
        return listOfNotNull(before) + changes.filter { it.time > start }
    }
}

/**
 * A graph's states: read from Home Assistant every 5 minutes while connected, with the changes
 * since added as they come
 */
@Composable
private fun rememberHistory(connection: HaConnection, graph: HaGraph): HistoryState {
    val session = connection.session
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var history by remember(graph) { mutableStateOf<Map<String, List<HaHistoryPoint>>?>(null) }
    var failure by remember(graph) { mutableStateOf<String?>(null) }
    // Changes since the history was read
    val live = remember(graph) { mutableStateMapOf<String, List<HaHistoryPoint>>() }
    LaunchedEffect(session, graph) {
        if (session == null) return@LaunchedEffect
        while (true) {
            val since = System.currentTimeMillis() - (graph.hours * 3_600_000).roundToLong()
            try {
                history = session.history(graph.entities.map { it.id }, since)
                live.clear()
                failure = null
            } catch (e: HaException) {
                // Logged by the exception; what was read stays
                failure = e.message
            }
            delay(HISTORY_REFRESH_MS)
        }
    }
    LaunchedEffect(graph) {
        snapshotFlow { graph.entities.map { connection.entities[it.id]?.state } }.collect { states ->
            val time = System.currentTimeMillis()
            graph.entities.forEachIndexed { index, entity ->
                val state = states[index] ?: return@forEachIndexed
                val changes = live[entity.id].orEmpty()
                if (changes.lastOrNull()?.state != state) live[entity.id] = changes + HaHistoryPoint(time, state)
            }
        }
    }
    // The right edge is now
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            now = System.currentTimeMillis()
        }
    }

    return HistoryState(now, history.orEmpty(), live, history != null, failure)
}

/** What a history graph shows from [start] to [end]: lines in charts by unit, the others as bars */
private class HistoryLayout(
    val start: Long,
    val end: Long,
    val series: Map<String, List<HaHistoryPoint>>,
    val charts: List<Chart>,
    val bars: List<GraphEntity>,
) {
    /** Every time a state was recorded in the window, each once, in order: where the cursor stops */
    val stops: List<Long> = series.values.flatten().map { it.time }.filter { it in start..end }.distinct().sorted()
}

private fun historyLayout(history: HistoryState, graph: HaGraph, connection: HaConnection): HistoryLayout {
    val now = history.now
    val start = now - (graph.hours * 3_600_000).roundToLong()
    val series = graph.entities.associate { it.id to history.series(it.id, start) }
    // As Home Assistant: a line for what has a unit and a number, a bar for the rest
    val (lineEntities, barEntities) = graph.entities.partition { entity ->
        val state = connection.entities[entity.id]
        (state?.unit != null || state?.attributes?.has("state_class") == true) &&
            series[entity.id].orEmpty().any { it.state.toDoubleOrNull() != null }
    }
    // One chart per unit, each line in the color the card gives it, or the next of Home Assistant's
    var colorIndex = 0
    val charts = lineEntities.groupBy { connection.entities[it.id]?.unit }.map { (unit, entities) ->
        val lines = entities.map { it to (it.color ?: GraphColors[colorIndex++ % GraphColors.size]) }
        Chart(unit, lines, lines.map { (entity, color) -> color to series[entity.id].orEmpty() }, graph)
    }
    return HistoryLayout(start, now, series, charts, barEntities)
}

/** The scales' values as wide as the widest, so the charts line up */
@Composable
private fun scaleWidth(charts: List<Chart>): Dp {
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall
    return with(LocalDensity.current) {
        (charts.flatMap { listOf(it.highLabel, it.midLabel, it.lowLabel) }.maxOfOrNull { measurer.measure(it, labelStyle).size.width } ?: 0).toDp()
    }
}

/**
 * A history graph, as Home Assistant draws it: entities with a unit as lines, one chart per unit,
 * each with its entities below in their line's color; the others (on and off, open and closed,
 * states in words) as a bar per entity, colored by state over time. Selected, it shows on a raised
 * background, and OK opens it large with a cursor ([HistoryGraphDialog]).
 */
@Composable
fun HistoryGraph(connection: HaConnection, graph: HaGraph, names: Map<String, String>, title: String = "History", modifier: Modifier = Modifier) {
    val history = rememberHistory(connection, graph)
    val layout = historyLayout(history, graph, connection)
    val labelWidth = scaleWidth(layout.charts)
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    Surface(
        onClick = { open = true },
        // Within its place: a card's scrolling clips anything past it, which squared the corners
        modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = colors.onSurface,
            focusedContainerColor = HigherSurface,
            focusedContentColor = colors.onSurface,
        ),
    ) {
        Column(Modifier.padding(GraphInset), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            layout.charts.forEach { chart ->
                LineChart(chart, layout.start, layout.end, labelWidth)
                // How long the chart covers, and its scale's unit, which the scale leaves out
                Row(Modifier.fillMaxWidth()) {
                    Text("Last ${duration(graph.hours)}", style = MaterialTheme.typography.bodySmall, color = FaintText, maxLines = 1, modifier = Modifier.weight(1f))
                    chart.unit?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = FaintText, maxLines = 1) }
                }
                // Which line is which: the entity's icon in the line's color and its name, two per
                // line, a long name cut short
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    chart.entities.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            pair.forEach { (entity, color) ->
                                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    MdiIcon(connection.entities[entity.id]?.icon ?: "", color = color, size = 14.dp, fallback = "mdi:circle-medium")
                                    Text(
                                        entityName(entity, names, connection),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            layout.bars.forEach { entity ->
                Column {
                    SensorReading(entity.id, connection.entities[entity.id], entity.name ?: names[entity.id], modifier = Modifier.heightIn(min = CardRow))
                    val current = connection.entities[entity.id]
                    // Each state in words, as the entity's reading would say it, e.g. "Open" for a door
                    TimelineBar(layout.series[entity.id].orEmpty(), layout.start, layout.end, colors.onSurface.copy(alpha = 0.12f)) { state ->
                        HaEntity(entity.id, state, current?.attributes ?: JSONObject()).reading
                    }
                }
            }
            // Under the charts' legends already
            if (layout.charts.isEmpty()) {
                Text("Last ${duration(graph.hours)}", style = MaterialTheme.typography.bodySmall, color = FaintText)
            }
        }
    }
    if (open) HistoryGraphDialog(connection, graph, layout, names, title) { open = false }
}

private fun entityName(entity: GraphEntity, names: Map<String, String>, connection: HaConnection) =
    entity.name ?: names[entity.id] ?: connection.entities[entity.id]?.name ?: entity.id

/**
 * A history graph over the whole width of the screen and the height a dialog leaves, with a cursor
 * on the last state recorded: Left and Right move it to the one before or after (a line's sample, a
 * bar's change), more at a time while held; ⏪ and ⏩ move it to the 5 minutes on the clock before or
 * after, ⏮ and ⏭ to the half hour. Each entity's
 * state then shows by its name, with the time above. Up goes to the X.
 */
@Composable
private fun HistoryGraphDialog(connection: HaConnection, graph: HaGraph, cardLayout: HistoryLayout, names: Map<String, String>, title: String, onDismiss: () -> Unit) {
    val focus = remember { FocusRequester() }
    // The period shown: the card's at first, or one of the buttons'
    var hours by remember { mutableStateOf(graph.hours) }
    val period = remember(hours) { if (hours == graph.hours) graph else HaGraph(graph.entities, hours, graph.minY, graph.maxY, graph.fitY) }
    val periodHistory = if (period === graph) null else rememberHistory(connection, period)
    // The period before stays until Home Assistant has sent the new one
    var lastShown by remember { mutableStateOf(cardLayout) }
    val layout = when {
        periodHistory == null -> cardLayout
        periodHistory.loaded -> historyLayout(periodHistory, period, connection)
        else -> lastShown
    }
    SideEffect { lastShown = layout }
    val reading = periodHistory?.loaded == false
    val labelWidth = scaleWidth(layout.charts)
    // Where the cursor is, or null on the last state recorded, which follows new ones as they come
    var cursor by remember { mutableStateOf<Long?>(null) }
    val time = (cursor ?: layout.stops.lastOrNull() ?: layout.end).coerceIn(layout.start, layout.end)
    val colors = MaterialTheme.colorScheme
    // The dialog's frame, padding and top row
    val height = (LocalConfiguration.current.screenHeightDp - 160).coerceAtLeast(240).dp
    // From the longest to the shortest, so the shortest is next to the X
    val buttons = HistoryPeriods.map { (label, periodHours) ->
        DialogButton(label, selected = hours == periodHours) { hours = periodHours }
    }
    TopDialog(title = title, onDismiss = onDismiss, fullWidth = true, buttons = buttons, contentFocus = { focus }) {
        Column(Modifier.fillMaxWidth().height(height).padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // The cursor's time, then each entity with its state then
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(cursorTime(time), style = MaterialTheme.typography.titleMedium, color = colors.onSurface, modifier = Modifier.weight(1f))
                val note = when {
                    reading -> "Reading the last ${duration(hours)} from Home Assistant…"
                    periodHistory?.failure != null -> "Home Assistant didn't send the last ${duration(hours)}: ${periodHistory.failure}"
                    else -> null
                }
                note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (reading) FaintText else ErrorColor, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            val entries = layout.charts.flatMap { chart -> chart.entities.map { (entity, color) -> entity to color } } + layout.bars.map { it to null }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                entries.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        row.forEach { (entity, color) ->
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                MdiIcon(connection.entities[entity.id]?.icon ?: "", color = color ?: colors.onSurfaceVariant, size = 16.dp, fallback = "mdi:circle-medium")
                                Text(
                                    entityName(entity, names, connection),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Spacer(Modifier.weight(0.01f))
                                val point = layout.series[entity.id].orEmpty().lastOrNull { it.time <= time }
                                val attributes = connection.entities[entity.id]?.attributes ?: JSONObject()
                                Text(point?.let { HaEntity(entity.id, it.state, attributes).reading } ?: "—", style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1)
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            val trailing = if (layout.charts.isEmpty()) 0.dp else labelWidth + 8.dp
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .focusRequester(focus)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        // ⏪ ⏩ to the 5 minutes before or after (14:35, 14:40…), ⏮ ⏭ to the half hour, on the
                        // clock: from between two, the first press goes to the nearer one that way. Past the
                        // last state recorded it follows new ones again.
                        val jump = when (event.key) {
                            Key.MediaRewind -> -5
                            Key.MediaFastForward -> 5
                            Key.MediaPrevious -> -30
                            Key.MediaNext -> 30
                            else -> null
                        }
                        if (jump != null) {
                            val step = abs(jump) * 60_000L
                            // On the TV's clock, not UTC's
                            val offset = java.time.ZoneId.systemDefault().rules.getOffset(java.time.Instant.ofEpochMilli(time)).totalSeconds * 1000L
                            val local = time + offset
                            val target = (if (jump > 0) Math.floorDiv(local, step) * step + step else Math.floorDiv(local - 1, step) * step) - offset
                            val last = layout.stops.lastOrNull() ?: layout.end
                            cursor = if (target >= last) null else target.coerceAtLeast(layout.start)
                            return@onPreviewKeyEvent true
                        }
                        val direction = when (event.key) {
                            Key.DirectionLeft -> -1
                            Key.DirectionRight -> 1
                            else -> return@onPreviewKeyEvent false
                        }
                        val stops = layout.stops
                        if (stops.isEmpty()) return@onPreviewKeyEvent true
                        // A press to the next state recorded, a sample of a line or a change of a bar; held,
                        // faster and faster, up to 10 at a time
                        val repeats = event.nativeKeyEvent.repeatCount
                        val count = 1 + (repeats / 3).coerceAtMost(9)
                        // Each step at least 30 s on, so states recorded close together don't take a press each
                        var target = time
                        repeat(count) {
                            target = if (direction > 0) {
                                stops.firstOrNull { it >= target + MIN_CURSOR_STEP_MS } ?: stops.last()
                            } else {
                                stops.lastOrNull { it <= target - MIN_CURSOR_STEP_MS } ?: stops.first()
                            }
                        }
                        // On the last one it follows new ones again
                        cursor = if (target >= stops.last()) null else target
                        true
                    }
                    .focusable(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val barHeight = 28.dp
                    val axisHeight = 18.dp
                    val count = layout.charts.size
                    BoxWithConstraints(Modifier.weight(1f)) {
                        val barsHeight = (barHeight + 22.dp) * layout.bars.size
                        val chartHeight = if (count == 0) 0.dp else ((maxHeight - barsHeight - 10.dp * count) / count).coerceAtLeast(60.dp)
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            layout.charts.forEach { chart -> LineChart(chart, layout.start, layout.end, labelWidth, chartHeight, time) }
                            layout.bars.forEach { entity ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(entityName(entity, names, connection), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1)
                                    val attributes = connection.entities[entity.id]?.attributes ?: JSONObject()
                                    Box(Modifier.padding(end = trailing)) {
                                        TimelineBar(layout.series[entity.id].orEmpty(), layout.start, layout.end, colors.onSurface.copy(alpha = 0.12f), barHeight) { state ->
                                            HaEntity(entity.id, state, attributes).reading
                                        }
                                    }
                                }
                            }
                        }
                        // The cursor, across every chart and bar
                        Canvas(Modifier.matchParentSize().padding(end = trailing)) {
                            val x = (time - layout.start).toFloat() / (layout.end - layout.start).coerceAtLeast(1) * size.width
                            drawLine(colors.onSurface.copy(alpha = 0.8f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.5.dp.toPx())
                        }
                    }
                    Box(Modifier.padding(end = trailing)) { TimeAxis(layout.start, layout.end, axisHeight) }
                }
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}

// The least a press of Left or Right moves a large graph's cursor
private const val MIN_CURSOR_STEP_MS = 30_000L

// A large graph's periods, as its buttons show them, longest first
private val HistoryPeriods = listOf(
    "15 days" to 360.0,
    "7 days" to 168.0,
    "5 days" to 120.0,
    "3 days" to 72.0,
    "48 h" to 48.0,
    "36 h" to 36.0,
    "24 h" to 24.0,
)

/** "Today 14:32", "Yesterday 09:10", else the weekday and date with the time */
private fun cursorTime(time: Long): String {
    val zone = java.time.ZoneId.systemDefault()
    val moment = java.time.Instant.ofEpochMilli(time).atZone(zone)
    val clock = moment.format(java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT))
    val today = java.time.LocalDate.now(zone)
    return when (moment.toLocalDate()) {
        today -> "Today $clock"
        today.minusDays(1) -> "Yesterday $clock"
        else -> "${moment.format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM"))} $clock"
    }
}

/** The times under a large graph: about one every 120 dp, on whole hours when they're an hour or more apart */
@Composable
private fun TimeAxis(start: Long, end: Long, height: Dp) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelSmall.copy(color = FaintText)
    val formatter = remember { java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT) }
    val dayFormatter = remember { java.time.format.DateTimeFormatter.ofPattern("EEE d") }
    Canvas(Modifier.fillMaxWidth().height(height)) {
        val span = (end - start).coerceAtLeast(1)
        val count = (size.width / 120.dp.toPx()).toInt().coerceAtLeast(2)
        val raw = span / count
        // Steps people read: minutes, then hours, then days
        val steps = listOf(1, 5, 10, 15, 30, 60, 120, 180, 360, 720, 1440, 2880, 4320, 10080).map { it * 60_000L }
        val step = steps.firstOrNull { it >= raw } ?: raw
        val zone = java.time.ZoneId.systemDefault()
        // Whole hours in the TV's time zone, not UTC's
        val offset = zone.rules.getOffset(java.time.Instant.ofEpochMilli(start)).totalSeconds * 1000L
        var tick = Math.floorDiv(start + offset + step - 1, step) * step - offset
        while (tick <= end) {
            val moment = java.time.Instant.ofEpochMilli(tick).atZone(zone)
            // Midnight by its day, since over several days the times alone don't say which
            val label = if (span > 86_400_000L && moment.toLocalTime() == java.time.LocalTime.MIDNIGHT) moment.format(dayFormatter) else moment.format(formatter)
            val text = measurer.measure(label, style)
            val x = (tick - start).toFloat() / span * size.width
            val left = (x - text.size.width / 2).coerceIn(0f, (size.width - text.size.width).coerceAtLeast(0f))
            drawText(text, topLeft = Offset(left, (size.height - text.size.height) / 2))
            tick += step
        }
    }
}

/**
 * A tile with a trend graph, as Home Assistant's tile card draws its trend-graph feature: the
 * entity's reading, then its values over the last hours as a line, filled faintly below, from the
 * lowest to the highest, without a scale. Points are averages over about 5 dp of width each, joined
 * by curves.
 */
@Composable
fun TrendReading(connection: HaConnection, id: String, name: String?, trend: HaTrend) {
    val graph = remember(id, trend.hours) { HaGraph(listOf(GraphEntity(id, null, null)), trend.hours, null, null, false) }
    val history = rememberHistory(connection, graph)
    val start = history.now - (trend.hours * 3_600_000).roundToLong()
    val points = history.series(id, start)
    val end = history.now
    val color = trend.color ?: SwitchOn
    val greyed = connection.session == null
    Column(Modifier.padding(bottom = CardBlockPad), verticalArrangement = Arrangement.spacedBy(CardUnderGap)) {
        SensorReading(id, connection.entities[id], name, modifier = Modifier.padding(top = CardRowInset))
        Canvas(Modifier.fillMaxWidth().height(TrendHeight).alpha(if (greyed) 0.5f else 1f)) {
            // As Home Assistant's detailed trend: a point per 5 dp of width, at least 10 and one an hour
            val count = maxOf(10, (size.width / 5.dp.toPx()).toInt(), kotlin.math.ceil(trend.hours).toInt())
            val values = trendValues(points, start, end, count)
            val numbers = values.filterNotNull()
            var low = numbers.minOrNull() ?: return@Canvas
            var high = numbers.maxOrNull() ?: return@Canvas
            if (high - low < 1e-9) {
                low -= 1
                high += 1
            }
            val stroke = 2.dp.toPx()
            // The lowest value a little above the bottom, so the fill shows under it
            val top = stroke
            val bottom = size.height * 0.85f
            fun place(index: Int, value: Double) = Offset(
                index.toFloat() / (count - 1) * size.width,
                top + (1 - ((value - low) / (high - low)).toFloat()) * (bottom - top),
            )
            // A line for each run of values: none where the entity had no number
            val run = mutableListOf<Offset>()
            fun draw() {
                if (run.isEmpty()) return
                val first = run.first()
                val last = run.last()
                val line = smoothPath(if (run.size == 1) listOf(first, first.copy(x = first.x + 1)) else run)
                val fill = Path().apply {
                    addPath(line)
                    lineTo(last.x, size.height)
                    lineTo(first.x, size.height)
                    close()
                }
                drawPath(fill, color.copy(alpha = 0.15f))
                drawPath(line, color.copy(alpha = 0.8f), style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
                run.clear()
            }
            values.forEachIndexed { index, value -> if (value != null) run += place(index, value) else draw() }
            draw()
        }
    }
}

/**
 * Through [points], curving at each one: straight to the first midpoint, then a curve through each
 * point to the next midpoint, as Home Assistant's graphs
 */
private fun smoothPath(points: List<Offset>): Path = Path().apply {
    moveTo(points[0].x, points[0].y)
    for (index in 1 until points.size) {
        val previous = points[index - 1]
        val point = points[index]
        val middle = Offset((previous.x + point.x) / 2, (previous.y + point.y) / 2)
        if (index == 1) lineTo(middle.x, middle.y) else quadraticTo(previous.x, previous.y, middle.x, middle.y)
    }
    lineTo(points.last().x, points.last().y)
}

/**
 * The average of the states' values over each of [count] equal stretches from [start] to [end],
 * weighted by how long each lasted; null for a stretch without any number. The last state lasts until [end].
 */
private fun trendValues(points: List<HaHistoryPoint>, start: Long, end: Long, count: Int): List<Double?> {
    val span = (end - start).coerceAtLeast(1).toDouble()
    val step = span / count
    val sums = DoubleArray(count)
    val weights = DoubleArray(count)
    points.forEachIndexed { index, point ->
        val value = point.state.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return@forEachIndexed
        val from = (point.time - start).coerceAtLeast(0).toDouble()
        val to = minOf(points.getOrNull(index + 1)?.let { (it.time - start).toDouble() } ?: span, span)
        if (to <= from) return@forEachIndexed
        var bucket = minOf((from / step).toInt(), count - 1)
        while (bucket < count) {
            val bucketStart = bucket * step
            val overlap = minOf(to, bucketStart + step) - maxOf(from, bucketStart)
            if (overlap > 0) {
                sums[bucket] += value * overlap
                weights[bucket] += overlap
            }
            if (bucketStart + step >= to) break
            bucket++
        }
    }
    return (0 until count).map { if (weights[it] > 0) sums[it] / weights[it] else null }
}

private val TrendHeight = 40.dp

/**
 * A chart of a graph: its [entities] with their color, and their [lines]' points. Its scale goes
 * from the lowest value to the highest, or the graph's own bounds.
 */
private class Chart(
    val unit: String?,
    val entities: List<Pair<GraphEntity, Color>>,
    val lines: List<Pair<Color, List<HaHistoryPoint>>>,
    graph: HaGraph,
) {
    val low: Double
    val high: Double

    init {
        val numbers = lines.flatMap { (_, points) -> points.mapNotNull { it.state.toDoubleOrNull() } }
        var low = numbers.minOrNull() ?: 0.0
        var high = numbers.maxOrNull() ?: 1.0
        graph.minY?.let { low = if (graph.fitY) minOf(it, low) else it }
        graph.maxY?.let { high = if (graph.fitY) maxOf(it, high) else it }
        if (high - low < 1e-9) {
            low -= 1
            high += 1
        }
        this.low = low
        this.high = high
    }

    // Numbers only: the legend under the chart gives the unit
    val highLabel = axisValue(high)
    val midLabel = axisValue((high + low) / 2)
    val lowLabel = axisValue(low)
}

/** A chart's lines from [start] to [end], with its scale at the right, [labelWidth] wide: a value at each grid line */
@Composable
private fun LineChart(chart: Chart, start: Long, end: Long, labelWidth: Dp, height: Dp = ChartHeight, cursor: Long? = null) {
    val low = chart.low
    val high = chart.high
    val lines = chart.lines
    val grid = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val ring = MaterialTheme.colorScheme.surfaceVariant
    Row(Modifier.fillMaxWidth().height(height), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            val stroke = 2.dp.toPx()
            val inset = stroke / 2
            fun x(time: Long) = (time - start).toFloat() / (end - start).coerceAtLeast(1) * size.width
            fun y(value: Double) = inset + (1 - ((value - low) / (high - low)).toFloat().coerceIn(0f, 1f)) * (size.height - 2 * inset)
            listOf(inset, size.height / 2, size.height - inset).forEach { lineY ->
                drawLine(grid, Offset(0f, lineY), Offset(size.width, lineY), strokeWidth = 1.dp.toPx())
            }
            midnights(start, end).forEach { midnight ->
                drawLine(grid, Offset(x(midnight), 0f), Offset(x(midnight), size.height), strokeWidth = 1.dp.toPx())
            }
            lines.forEach { (color, points) ->
                val path = Path()
                var drawing = false
                points.forEach { point ->
                    val value = point.state.toDoubleOrNull()
                    // No value, e.g. unavailable: a gap in the line
                    if (value == null) {
                        drawing = false
                    } else {
                        if (drawing) path.lineTo(x(point.time), y(value)) else path.moveTo(x(point.time), y(value))
                        drawing = true
                    }
                }
                // The last value lasts until now
                points.lastOrNull()?.state?.toDoubleOrNull()?.let { if (drawing) path.lineTo(size.width, y(it)) }
                drawPath(path, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            // Large, a dot on each line where the cursor crosses it
            if (cursor != null) {
                lines.forEach { (color, points) ->
                    val value = lineValue(points, cursor) ?: return@forEach
                    val center = Offset(x(cursor), y(value))
                    drawCircle(color, radius = 5.dp.toPx(), center = center)
                    drawCircle(ring, radius = 5.dp.toPx(), center = center, style = Stroke(width = 2.dp.toPx()))
                }
            }
        }
        Box(Modifier.width(labelWidth).fillMaxHeight()) {
            Text(chart.highLabel, style = MaterialTheme.typography.labelSmall, color = FaintText, maxLines = 1, modifier = Modifier.align(Alignment.TopStart))
            Text(chart.midLabel, style = MaterialTheme.typography.labelSmall, color = FaintText, maxLines = 1, modifier = Modifier.align(Alignment.CenterStart))
            Text(chart.lowLabel, style = MaterialTheme.typography.labelSmall, color = FaintText, maxLines = 1, modifier = Modifier.align(Alignment.BottomStart))
        }
    }
}

/** Where a line is at [time], between the points it joins, for the cursor's dot; null where it has a gap */
private fun lineValue(points: List<HaHistoryPoint>, time: Long): Double? {
    val index = points.indexOfLast { it.time <= time }
    if (index < 0) return null
    val value = points[index].state.toDoubleOrNull() ?: return null
    val next = points.getOrNull(index + 1) ?: return value
    val nextValue = next.state.toDoubleOrNull() ?: return value
    val span = next.time - points[index].time
    if (span <= 0) return value
    return value + (nextValue - value) * (time - points[index].time) / span
}

/**
 * An entity's states from [start] to [end] as colored stretches of a bar, each with its [label]
 * where it fits; nothing where it had no state
 */
@Composable
private fun TimelineBar(points: List<HaHistoryPoint>, start: Long, end: Long, track: Color, height: Dp = TimelineHeight, label: (String) -> String) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelSmall
    Canvas(Modifier.fillMaxWidth().height(height)) {
        val round = CornerRadius(4.dp.toPx())
        val padding = 4.dp.toPx()
        fun x(time: Long) = ((time - start).toFloat() / (end - start).coerceAtLeast(1) * size.width).coerceIn(0f, size.width)
        drawRoundRect(track, cornerRadius = round)
        val outline = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, round)) }
        clipPath(outline) {
            points.forEachIndexed { index, point ->
                val color = stateColor(point.state) ?: return@forEachIndexed
                val from = x(point.time)
                val to = points.getOrNull(index + 1)?.let { x(it.time) } ?: size.width
                if (to <= from) return@forEachIndexed
                drawRect(color, Offset(from, 0f), Size(to - from, size.height))
                val text = measurer.measure(label(point.state), style, maxLines = 1)
                if (text.size.width + 2 * padding <= to - from) {
                    drawText(
                        text,
                        color = if (color.luminance() > 0.5f) Color.Black else Color.White,
                        topLeft = Offset(from + padding, (size.height - text.size.height) / 2),
                    )
                }
            }
            // Dark, to show on the states' colors
            midnights(start, end).forEach { midnight ->
                drawLine(Color.Black.copy(alpha = 0.35f), Offset(x(midnight), 0f), Offset(x(midnight), size.height), strokeWidth = 1.dp.toPx())
            }
        }
    }
}

/** The midnights between [start] and [end], in the TV's time zone, for the graphs' vertical grid lines */
private fun midnights(start: Long, end: Long): List<Long> {
    val zone = java.time.ZoneId.systemDefault()
    var day = java.time.Instant.ofEpochMilli(start).atZone(zone).toLocalDate().plusDays(1)
    val result = mutableListOf<Long>()
    while (true) {
        val midnight = day.atStartOfDay(zone).toInstant().toEpochMilli()
        if (midnight >= end) return result
        result += midnight
        day = day.plusDays(1)
    }
}

/** A state's color on a bar: amber when on, grey when off, none without a state, else one of the graph colors */
private fun stateColor(state: String): Color? = when (state) {
    "unavailable", "unknown", "" -> null
    in ActiveStates -> Color(0xFFFFC107)
    in InactiveStates -> Color(0xFF616161)
    else -> GraphColors[abs(state.hashCode()) % GraphColors.size]
}

private val ActiveStates = setOf("on", "open", "home", "playing", "detected", "unlocked", "heat", "cool", "heat_cool", "auto", "cleaning")
private val InactiveStates = setOf("off", "closed", "not_home", "idle", "standby", "paused", "locked", "docked", "clear")

// Home Assistant's graph colors, in its order
private val GraphColors = listOf(
    Color(0xFF4285F4), Color(0xFFDB4437), Color(0xFFF4B400), Color(0xFF0F9D58), Color(0xFFAB47BC), Color(0xFF00ACC1),
    Color(0xFFFF7043), Color(0xFF9E9D24), Color(0xFF5C6BC0), Color(0xFFF06292), Color(0xFF00796B), Color(0xFFC2185B),
)

private val ChartHeight = 80.dp
private val TimelineHeight = 20.dp
// How far a selected graph's background reaches out around it
private val GraphInset = 4.dp

/** A scale's value: whole from 100 on, else to one decimal, without a trailing ".0" */
private fun axisValue(value: Double): String =
    if (abs(value) >= 100) value.roundToInt().toString() else ((value * 10).roundToInt() / 10.0).toString().removeSuffix(".0")

/** "24 hours", "1 hour", "30 minutes" */
private fun duration(hours: Double): String = when {
    hours < 1 -> "${(hours * 60).roundToInt()} minutes"
    hours == 1.0 -> "hour"
    hours >= 72 && hours % 24 == 0.0 -> "${(hours / 24).toInt()} days"
    hours % 1 == 0.0 -> "${hours.toInt()} hours"
    else -> "$hours hours"
}
