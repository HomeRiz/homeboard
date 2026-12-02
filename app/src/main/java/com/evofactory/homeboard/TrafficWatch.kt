package com.evofactory.homeboard

import android.net.TrafficStats
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import java.util.Locale

/**
 * The TV's traffic, one sample a second, the latest last, for the last [SECONDS] seconds. Android gives
 * apps only the whole TV's bytes ([TrafficStats.getTotalRxBytes]): no app reads another interface's
 * counters, nor `/proc/net/dev`, since Android 10. Runs from the app's start while the TV is interactive,
 * so the graph has its history when Network status opens.
 */
object TrafficWatch {
    data class Sample(val bitsIn: Double, val bitsOut: Double)

    const val SECONDS = 120
    private const val TAG = "Traffic"

    var samples by mutableStateOf(emptyList<Sample>())
        private set

    /** False where Android doesn't count traffic (TrafficStats.UNSUPPORTED) */
    var supported by mutableStateOf(true)
        private set

    private var handler: Handler? = null
    private var mark: Triple<Long, Long, Long>? = null

    fun start() {
        if (handler != null) return
        val thread = HandlerThread("TrafficWatch").apply { start() }
        handler = Handler(thread.looper).also { it.post(::sample) }
    }

    private fun sample() {
        val handler = handler ?: return
        handler.postDelayed(::sample, 1_000)
        if (!ScreenState.interactive) {
            // Asleep: start a new history on waking, rather than one sample averaged over the night
            if (mark != null) samples = emptyList()
            mark = null
            return
        }
        val bytesIn = TrafficStats.getTotalRxBytes()
        val bytesOut = TrafficStats.getTotalTxBytes()
        if (bytesIn == TrafficStats.UNSUPPORTED.toLong() || bytesOut == TrafficStats.UNSUPPORTED.toLong()) {
            if (supported) AppLog.w(TAG, "Android doesn't count this TV's traffic (TrafficStats unsupported)")
            supported = false
            return
        }
        val now = SystemClock.elapsedRealtime()
        val last = mark
        mark = Triple(now, bytesIn, bytesOut)
        if (last == null) return
        val seconds = (now - last.first) / 1000.0
        if (seconds < 0.5) return
        // Counters that went down started over (e.g. an interface went away): count from zero
        fun rate(new: Long, old: Long) = (if (new >= old) new - old else new) * 8 / seconds
        samples = (samples + Sample(rate(bytesIn, last.second), rate(bytesOut, last.third))).takeLast(SECONDS)
    }

    /** e.g. "11.4 Mbit/s", "850 kbit/s" */
    fun rate(bitsPerSecond: Double): String = when {
        bitsPerSecond >= 100_000_000 -> String.format(Locale.ROOT, "%.0f Mbit/s", bitsPerSecond / 1_000_000)
        bitsPerSecond >= 1_000_000 -> String.format(Locale.ROOT, "%.1f Mbit/s", bitsPerSecond / 1_000_000)
        else -> String.format(Locale.ROOT, "%.0f kbit/s", bitsPerSecond / 1000)
    }
}

private val TrafficIn = Color(0xFF60A5FA)
private val TrafficOut = Color(0xFFFFB74D)

/**
 * The last two minutes of the TV's traffic: the current rate in and out, and a small graph of both,
 * scaled to the busiest second shown (at least 1 Mbit/s), as the iPad's TrafficGraph
 */
@Composable
fun TrafficGraph(modifier: Modifier = Modifier) {
    val samples = TrafficWatch.samples
    val latest = samples.lastOrNull()
    val peak = maxOf(samples.maxOfOrNull { maxOf(it.bitsIn, it.bitsOut) } ?: 0.0, 1_000_000.0)
    Column(modifier.padding(horizontal = 12.dp, vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TrafficLegend("In", latest?.let { TrafficWatch.rate(it.bitsIn) } ?: "–", TrafficIn)
            TrafficLegend("Out", latest?.let { TrafficWatch.rate(it.bitsOut) } ?: "–", TrafficOut)
            Spacer(Modifier.weight(1f))
            Text("peak ${TrafficWatch.rate(peak)}", style = MaterialTheme.typography.bodySmall, color = FaintText, maxLines = 1)
        }
        Canvas(Modifier.fillMaxWidth().padding(top = 4.dp).height(48.dp)) {
            val step = size.width / (TrafficWatch.SECONDS - 1)
            val start = TrafficWatch.SECONDS - samples.size
            fun line(value: (TrafficWatch.Sample) -> Double) = Path().apply {
                samples.forEachIndexed { i, sample ->
                    val x = (start + i) * step
                    val y = size.height - (value(sample) / peak).toFloat() * (size.height - 1) - 0.5f
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
            }
            drawRect(RaisedSurface, style = Stroke(1.dp.toPx()))
            drawPath(line { it.bitsOut }, TrafficOut, style = Stroke(1.5.dp.toPx()))
            drawPath(line { it.bitsIn }, TrafficIn, style = Stroke(1.5.dp.toPx()))
        }
    }
}

@Composable
private fun TrafficLegend(label: String, value: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp, 3.dp).background(color, RoundedCornerShape(1.dp)))
        Text("$label $value", style = MaterialTheme.typography.bodyMedium, maxLines = 1, modifier = Modifier.padding(start = 6.dp))
    }
}
