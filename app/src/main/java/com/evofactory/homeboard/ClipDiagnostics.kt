package com.evofactory.homeboard

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.nio.ByteBuffer

private const val TAG = "FrigateClip"

/** How many media loads a clip logs, so a long clip doesn't fill the log */
private const val LOADS_LOGGED = 6

/** How much of a segment or file is read to find its boxes: its `moof`, or a saved clip's `moov` at its start */
private const val INSPECT_BYTES = 512 * 1024

/**
 * Logs what Media3 does with a clip, under tag `FrigateClip`: its tracks and whether this TV can play
 * them, the video decoder and format, the first loads, dropped frames, decoder errors, and the
 * decoder's counters when the video renderer stops. To find out why a clip plays its sound but shows
 * no picture.
 */
@OptIn(UnstableApi::class)
class ClipEvents(private val label: String) : AnalyticsListener {
    private var loads = 0

    override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: Tracks) {
        if (tracks.isEmpty) return
        AppLog.i(TAG, "$label tracks: " + tracks.groups.joinToString("; ") { group ->
            (0 until group.length).joinToString(", ") { i ->
                val support = when (group.getTrackSupport(i)) {
                    C.FORMAT_HANDLED -> "plays"
                    C.FORMAT_EXCEEDS_CAPABILITIES -> "exceeds this TV's decoder"
                    C.FORMAT_UNSUPPORTED_SUBTYPE -> "codec not supported"
                    C.FORMAT_UNSUPPORTED_TYPE -> "type not supported"
                    else -> "not supported"
                }
                "${describe(group.getTrackFormat(i))} ($support${if (group.isTrackSelected(i)) ", selected" else ""})"
            }
        })
    }

    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        AppLog.i(TAG, "$label video decoder $decoderName, ready in $initializationDurationMs ms")
    }

    override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
        AppLog.i(TAG, "$label video format ${describe(format)}")
    }

    override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
        if (loads++ >= LOADS_LOGGED) return
        val what = when (mediaLoadData.dataType) {
            C.DATA_TYPE_MANIFEST -> "playlist"
            C.DATA_TYPE_MEDIA_INITIALIZATION -> "init segment"
            C.DATA_TYPE_MEDIA -> "segment"
            else -> "data type ${mediaLoadData.dataType}"
        }
        val times = if (mediaLoadData.mediaStartTimeMs != C.TIME_UNSET) " for ${mediaLoadData.mediaStartTimeMs}–${mediaLoadData.mediaEndTimeMs} ms" else ""
        AppLog.i(TAG, "$label loaded $what ${loadEventInfo.uri.lastPathSegment}$times, ${loadEventInfo.bytesLoaded} bytes in ${loadEventInfo.loadDurationMs} ms")
    }

    override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, error: IOException, wasCanceled: Boolean) {
        AppLog.w(TAG, "$label couldn't load ${loadEventInfo.uri.lastPathSegment}", error)
    }

    override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        AppLog.i(TAG, "$label dropped $droppedFrames video frames in $elapsedMs ms")
    }

    override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
        AppLog.w(TAG, "$label video decoder error", videoCodecError)
    }

    override fun onVideoDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
        AppLog.i(TAG, "$label video stopped: ${describe(decoderCounters)}")
    }

    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
        AppLog.i(TAG, "$label first picture at ${eventTime.currentPlaybackPositionMs} ms")
    }
}

@OptIn(UnstableApi::class)
private fun describe(format: Format): String = buildString {
    append(format.sampleMimeType ?: format.containerMimeType ?: "unknown")
    format.codecs?.let { append(" $it") }
    if (format.width > 0) append(" ${format.width}×${format.height}")
    if (format.frameRate > 0) append(" ${"%.1f".format(format.frameRate)} fps")
    if (format.sampleRate > 0) append(" ${format.sampleRate} Hz")
}

@OptIn(UnstableApi::class)
fun describe(counters: DecoderCounters): String {
    counters.ensureUpdated()
    return "decoders opened ${counters.decoderInitCount}, frames in ${counters.queuedInputBufferCount}, " +
        "skipped in ${counters.skippedInputBufferCount}, shown ${counters.renderedOutputBufferCount}, " +
        "dropped ${counters.droppedBufferCount}, skipped out ${counters.skippedOutputBufferCount}"
}

/** The video decoder's counters so far, or what's missing */
@OptIn(UnstableApi::class)
fun videoCounters(player: ExoPlayer): String = player.videoDecoderCounters?.let { describe(it) } ?: "no video decoder"

/** What the MP4 boxes say about a clip's tracks and samples, for the log: see [inspectClip] */
class ClipInspection(val summary: String, val videoSamples: Int, val videoKeyframes: Int)

/**
 * Reads a clip's start as the player would, to see what its video is made of: for Frigate's HLS the
 * playlist, the init segment and the start of the first segment (each track's `tfdt` and how many of
 * its samples are marked as keyframes in its `trun`, which is what Media3 goes by: it drops every
 * sample before the first keyframe), and for a saved clip the `moov` at the file's start (each track's
 * samples and `stss` keyframes). Never throws; a failure is part of the summary.
 */
suspend fun inspectClip(http: OkHttpClient, url: String): ClipInspection = withContext(Dispatchers.IO) {
    try {
        if (url.substringBefore('?').endsWith(".m3u8")) inspectHls(http, url) else inspectFile(http, url)
    } catch (e: Exception) {
        ClipInspection("couldn't read the clip: ${e.javaClass.simpleName}: ${e.message}", -1, -1)
    }
}

private fun fetch(http: OkHttpClient, url: String, range: Int? = null): ByteArray {
    val request = Request.Builder().url(url).apply { range?.let { header("Range", "bytes=0-${it - 1}") } }.build()
    http.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw IOException("HTTP ${response.code} for ${url.toHttpUrl().encodedPath.substringAfterLast('/')}")
        val body = response.body ?: throw IOException("no body")
        return if (range == null) body.bytes() else body.source().let { source ->
            source.request(range.toLong())
            source.buffer.readByteArray(minOf(range.toLong(), source.buffer.size))
        }
    }
}

private fun inspectHls(http: OkHttpClient, url: String): ClipInspection {
    val base = url.toHttpUrl()
    val playlist = String(fetch(http, url))
    val lines = playlist.lines()
    val initUri = lines.firstOrNull { it.startsWith("#EXT-X-MAP") }?.let { Regex("URI=\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
    val segments = lines.filter { it.isNotBlank() && !it.startsWith("#") }
    val durations = lines.filter { it.startsWith("#EXTINF:") }.map { it.removePrefix("#EXTINF:").substringBefore(',') }
    val tags = lines.filter { it.startsWith("#EXT-X-") && !it.startsWith("#EXT-X-MAP") }.map { it.substringBefore(':') }.distinct()
    val out = StringBuilder("playlist: ${segments.size} segments (${durations.take(4).joinToString(", ")}${if (durations.size > 4) ", …" else ""} s), tags ${tags.joinToString(" ")}")
    val tracks = mutableMapOf<Int, TrackInfo>()
    var initBytes: ByteArray? = null
    if (initUri != null) {
        val init = fetch(http, base.resolve(initUri).toString())
        initBytes = init
        readBoxes(ByteBuffer.wrap(init), tracks, null)
        out.append("; init ${init.size} bytes: ").append(tracks.values.joinToString(", ") { it.header() })
    } else out.append("; no init segment")
    val first = segments.firstOrNull() ?: return ClipInspection(out.toString(), 0, 0)
    val data = fetch(http, base.resolve(first).toString(), INSPECT_BYTES)
    val runs = mutableMapOf<Int, RunInfo>()
    readBoxes(ByteBuffer.wrap(data), tracks, runs)
    out.append("; first segment: ").append(runs.entries.joinToString(", ") { (id, run) ->
        "${tracks[id]?.handler ?: "track $id"} tfdt ${run.tfdt?.let { t -> tracks[id]?.timescale?.takeIf { it > 0 }?.let { "%.3f s".format(t.toDouble() / it) } ?: t.toString() } ?: "none"}, " +
            "${run.samples} samples"
    })
    val videoId = runs.keys.firstOrNull { tracks[it]?.handler == "vide" }
    var samples = -1
    var keyframes = -1
    if (videoId != null) {
        val frames = videoFrames(data, videoId, tracks[videoId]?.trexFlags ?: 0)
        samples = frames.samples
        keyframes = frames.keyframes
        out.append("; ").append(frames.summary)
    }
    initBytes?.let { out.append("; ").append(hvcc(it)) }
    return ClipInspection(out.toString(), samples, keyframes)
}

private fun hex(buffer: ByteBuffer, from: Int, count: Int): String =
    (from until minOf(from + count, buffer.limit())).joinToString("") { "%02x".format(buffer.get(it)) }

/**
 * The `hvcC` box's parameter sets, as the decoder gets them (Media3 makes its `csd-0` of them): each
 * array's NAL type, and each NAL unit's length and bytes in hex, to compare with what the camera's
 * live stream describes.
 */
private fun hvcc(init: ByteArray): String {
    val buffer = ByteBuffer.wrap(init)
    val at = (4 until init.size - 4).firstOrNull { init[it] == 'h'.code.toByte() && init[it + 1] == 'v'.code.toByte() && init[it + 2] == 'c'.code.toByte() && init[it + 3] == 'C'.code.toByte() }
        ?: return "hvcC: none in the init segment"
    val end = minOf(at - 4 + buffer.getInt(at - 4), init.size)
    var p = at + 4
    val header = hex(buffer, p, 23)
    val lengthSize = (buffer.get(p + 21).toInt() and 3) + 1
    p += 22
    val arrays = buffer.get(p).toInt() and 0xff
    p++
    val parts = mutableListOf<String>()
    repeat(arrays) {
        if (p + 3 > end) return@repeat
        val type = buffer.get(p).toInt() and 0x3f
        val count = buffer.getShort(p + 1).toInt() and 0xffff
        p += 3
        repeat(count) {
            if (p + 2 > end) return@repeat
            val length = buffer.getShort(p).toInt() and 0xffff
            parts += "${nalName(type)} $length bytes ${hex(buffer, p + 2, length)}"
            p += 2 + length
        }
    }
    return "hvcC: header $header, NAL lengths $lengthSize bytes, $arrays arrays: ${parts.joinToString(", ")}"
}

/** H.265 NAL unit types by number, for the log */
private fun nalName(type: Int): String = when (type) {
    0 -> "TRAIL_N"; 1 -> "TRAIL_R"; 2 -> "TSA_N"; 3 -> "TSA_R"; 4 -> "STSA_N"; 5 -> "STSA_R"
    6 -> "RADL_N"; 7 -> "RADL_R"; 8 -> "RASL_N"; 9 -> "RASL_R"
    16 -> "BLA_W_LP"; 17 -> "BLA_W_RADL"; 18 -> "BLA_N_LP"; 19 -> "IDR_W_RADL"; 20 -> "IDR_N_LP"; 21 -> "CRA"
    32 -> "VPS"; 33 -> "SPS"; 34 -> "PPS"; 35 -> "AUD"; 36 -> "EOS"; 37 -> "EOB"; 38 -> "FD"; 39 -> "SEI"; 40 -> "SEI_suffix"
    else -> "type$type"
}

/**
 * What the video frames of a segment really are: the H.265 NAL unit types of its first frames and of
 * those marked as keyframes, read from the `mdat` with the sizes and offsets in the `moof`'s `trun`
 * (4-byte NAL lengths, as in the `hvcC`). A keyframe in the MP4 should start with VPS, SPS, PPS or an
 * IDR or CRA picture; a decoder may never show a picture when its first frame isn't one.
 */
private class Frames(val summary: String, val samples: Int, val keyframes: Int)

private fun videoFrames(data: ByteArray, videoId: Int, trexFlags: Int): Frames {
    val buffer = ByteBuffer.wrap(data)
    var at = 0
    while (at + 8 <= data.size) {
        val size = buffer.getInt(at).toLong() and 0xffffffffL
        val type = String(data, at + 4, 4, Charsets.US_ASCII)
        if (type == "moof") return framesInMoof(buffer, at, minOf(at + size.toInt(), data.size), videoId, trexFlags)
        if (size < 8) break
        at += size.toInt()
    }
    return Frames("video frames: no moof", -1, -1)
}

private fun framesInMoof(buffer: ByteBuffer, moofStart: Int, moofEnd: Int, videoId: Int, trexFlags: Int): Frames {
    // Walk the moof's trafs to the video's tfhd and trun
    fun children(from: Int, to: Int): List<Triple<String, Int, Int>> {
        val list = mutableListOf<Triple<String, Int, Int>>()
        var p = from
        while (p + 8 <= to) {
            val size = buffer.getInt(p)
            if (size < 8) break
            list += Triple(String(buffer.array(), p + 4, 4, Charsets.US_ASCII), p + 8, minOf(p + size, to))
            p += size
        }
        return list
    }
    for ((type, from, to) in children(moofStart + 8, moofEnd)) {
        if (type != "traf") continue
        val boxes = children(from, to)
        val tfhd = boxes.firstOrNull { it.first == "tfhd" } ?: continue
        val tfhdFlags = buffer.getInt(tfhd.second) and 0xffffff
        if (buffer.getInt(tfhd.second + 4) != videoId) continue
        var p = tfhd.second + 8
        val base = if (tfhdFlags and 0x1 != 0) buffer.getLong(p).toInt().also { p += 8 } else moofStart
        if (tfhdFlags and 0x2 != 0) p += 4
        if (tfhdFlags and 0x8 != 0) p += 4
        val defaultSize = if (tfhdFlags and 0x10 != 0) buffer.getInt(p).also { p += 4 } else 0
        val defaultFlags = if (tfhdFlags and 0x20 != 0) buffer.getInt(p) else trexFlags
        val trun = boxes.firstOrNull { it.first == "trun" } ?: return Frames("video frames: no trun", -1, -1)
        val trunVersion = buffer.get(trun.second).toInt()
        val flags = buffer.getInt(trun.second) and 0xffffff
        val count = buffer.getInt(trun.second + 4)
        val timings = mutableListOf<String>()
        var q = trun.second + 8
        val dataOffset = if (flags and 0x1 != 0) buffer.getInt(q).also { q += 4 } else 0
        val firstFlags = if (flags and 0x4 != 0) buffer.getInt(q).also { q += 4 } else null
        var offset = base + dataOffset
        val lines = mutableListOf<String>()
        var keyframesShown = 0
        val keys = mutableListOf<Int>()
        var sliceStart: String? = null
        for (i in 0 until count) {
            val duration = if (flags and 0x100 != 0) buffer.getInt(q).also { q += 4 } else null
            val size = if (flags and 0x200 != 0) buffer.getInt(q).also { q += 4 } else defaultSize
            val sampleFlags = when {
                flags and 0x400 != 0 -> buffer.getInt(q).also { q += 4 }
                i == 0 && firstFlags != null -> firstFlags
                else -> defaultFlags
            }
            // Composition offset: signed in a version 1 trun, unsigned in version 0
            val offsetRaw = if (flags and 0x800 != 0) buffer.getInt(q).also { q += 4 } else null
            if (i < 6) timings += "${duration ?: "default"}/${offsetRaw?.let { if (trunVersion == 1) it.toString() else (it.toLong() and 0xffffffffL).toString() } ?: "-"}"
            val key = (sampleFlags shr 16) and 1 == 0
            if (key) keys += i
            if (i < 3 || (key && keyframesShown < 4)) {
                if (key) keyframesShown++
                val nals = mutableListOf<String>()
                var n = offset
                while (n + 5 <= offset + size && n + 5 <= buffer.limit() && nals.size < 8) {
                    val length = buffer.getInt(n)
                    if (length <= 0) break
                    val nalType = (buffer.get(n + 4).toInt() shr 1) and 0x3f
                    nals += nalName(nalType)
                    // The first picture's slice header: which PPS it uses, and more
                    if (sliceStart == null && nalType < 32) sliceStart = "${nalName(nalType)} starts ${hex(buffer, n + 4, 16)}"
                    // SEI: its payload type and first bytes
                    if (nalType == 39 && i == 0) nals[nals.size - 1] = "SEI(${hex(buffer, n + 6, minOf(length - 2, 12))})"
                    n += 4 + length
                }
                lines += "#$i${if (key) " key" else ""} $size bytes: ${if (offset + size > buffer.limit()) "past the bytes read" else nals.joinToString("+")}"
            }
            offset += size
        }
        return Frames(
            "video frames: trun version $trunVersion flags 0x${Integer.toHexString(flags)}, $count samples, keyframes at ${keys.take(20).joinToString(" ")}${if (keys.size > 20) " …" else ""}, " +
                "duration/composition offset of the first: ${timings.joinToString(" ")}; " +
                lines.joinToString(", ") + (sliceStart?.let { "; $it" } ?: ""),
            count,
            keys.size,
        )
    }
    return Frames("video frames: no traf for track $videoId", -1, -1)
}

private fun inspectFile(http: OkHttpClient, url: String): ClipInspection {
    val data = fetch(http, url, INSPECT_BYTES)
    val tracks = mutableMapOf<Int, TrackInfo>()
    readBoxes(ByteBuffer.wrap(data), tracks, null)
    if (tracks.isEmpty()) return ClipInspection("file: no moov in its first ${data.size} bytes", -1, -1)
    val video = tracks.values.firstOrNull { it.handler == "vide" }
    return ClipInspection(
        "file: " + tracks.values.joinToString(", ") { "${it.header()}, ${it.sampleCount} samples, durations ${it.durations ?: "?"}, composition offsets ${it.compositionOffsets ?: "none"}, " + (it.keyframes?.let { k -> "$k keyframes (stss)" } ?: "no stss: every sample a keyframe") },
        video?.sampleCount ?: -1,
        video?.let { it.keyframes ?: it.sampleCount } ?: -1,
    )
}

private class TrackInfo(val id: Int) {
    var handler: String? = null
    var timescale = 0L
    var entry: String? = null
    var trexFlags: Int? = null
    var editList: String? = null
    var sampleCount = 0
    var keyframes: Int? = null
    var compositionOffsets: String? = null
    var durations: String? = null
    fun header() = "${handler ?: "?"} $entry timescale $timescale" +
        (trexFlags?.let { " trex flags 0x${Integer.toHexString(it)}" } ?: "") + (editList?.let { " edit list $it" } ?: "")
}

private class RunInfo {
    var tfdt: Long? = null
    var samples = 0
}

private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "mvex", "moof", "traf", "edts")

/** Walks the boxes in [buffer], filling [tracks] from `moov` and [runs] from `moof`, as far as the bytes go */
private fun readBoxes(buffer: ByteBuffer, tracks: MutableMap<Int, TrackInfo>, runs: MutableMap<Int, RunInfo>?, track: TrackInfo? = null, run: Pair<Int, RunInfo>? = null) {
    var current = track
    var currentRun = run
    while (buffer.remaining() >= 8) {
        val start = buffer.position()
        var size = buffer.int.toLong() and 0xffffffffL
        val type = ByteArray(4).also { buffer.get(it) }.toString(Charsets.US_ASCII)
        if (size == 1L) size = buffer.long else if (size == 0L) size = (buffer.limit() - start).toLong()
        val payload = buffer.position()
        val end = start + size
        if (size < 8 || end > buffer.limit()) {
            // Cut off by the bytes read: go into containers as far as there is
            if (type in CONTAINERS) readBoxes(buffer.slice().also { it.limit(buffer.limit() - payload) }, tracks, runs, current, currentRun)
            return
        }
        val box = buffer.duplicate().also { it.position(payload); it.limit(end.toInt()) }.slice()
        when (type) {
            "trak" -> readBoxes(box, tracks, runs, null, null)
            "tkhd" -> {
                val version = box.get(0).toInt()
                val id = box.getInt(if (version == 1) 20 else 12)
                current = tracks.getOrPut(id) { TrackInfo(id) }
                // The rest of this trak belongs to it
                buffer.position(end.toInt())
                readBoxes(buffer, tracks, runs, current, null)
                return
            }
            "mdhd" -> current?.timescale = (box.getInt(if (box.get(0).toInt() == 1) 20 else 12).toLong() and 0xffffffffL)
            "hdlr" -> current?.handler = ByteArray(4).also { box.position(8); box.get(it) }.toString(Charsets.US_ASCII)
            "stsd" -> if (box.remaining() >= 16) current?.entry = ByteArray(4).also { box.position(12); box.get(it) }.toString(Charsets.US_ASCII)
            "stsz" -> current?.sampleCount = box.getInt(8)
            "stss" -> current?.keyframes = box.getInt(4)
            // Composition offsets: the first few runs of count and offset (signed in version 1)
            "ctts" -> current?.compositionOffsets = (0 until minOf(box.getInt(4), 4)).joinToString(" ") { i ->
                val offset = box.getInt(12 + i * 8)
                "${box.getInt(8 + i * 8)}×${if (box.get(0).toInt() == 1) offset.toLong() else offset.toLong() and 0xffffffffL}"
            } + if (box.getInt(4) > 4) " … (${box.getInt(4)} runs)" else ""
            "stts" -> current?.durations = (0 until minOf(box.getInt(4), 3)).joinToString(" ") { i -> "${box.getInt(8 + i * 8)}×${box.getInt(12 + i * 8)}" }
            "elst" -> current?.let { t ->
                val version = box.get(0).toInt()
                val count = box.getInt(4)
                t.editList = (0 until minOf(count, 3)).joinToString(" ") { i ->
                    if (version == 1) "${box.getLong(8 + i * 20)}@${box.getLong(16 + i * 20)}" else "${box.getInt(8 + i * 12)}@${box.getInt(12 + i * 12)}"
                } + if (count > 3) " …" else ""
            }
            "trex" -> tracks.getOrPut(box.getInt(4)) { TrackInfo(box.getInt(4)) }.trexFlags = box.getInt(20)
            "traf" -> readBoxes(box, tracks, runs, null, null)
            "tfhd" -> if (runs != null) {
                val id = box.getInt(4)
                currentRun = id to runs.getOrPut(id) { RunInfo() }
            }
            "tfdt" -> currentRun?.second?.tfdt = if (box.get(0).toInt() == 1) box.getLong(4) else box.getInt(4).toLong() and 0xffffffffL
            // Its sample count only: videoFrames reads which are keyframes, along with what the frames are
            "trun" -> currentRun?.let { (_, info) -> info.samples += box.getInt(4) }
            else -> if (type in CONTAINERS) readBoxes(box, tracks, runs, current, currentRun)
        }
        buffer.position(end.toInt())
    }
}
