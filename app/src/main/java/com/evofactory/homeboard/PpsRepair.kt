package com.evofactory.homeboard

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Renderers whose H.265 decoder gets a complete PPS when the stream's `hvcC` has one cut short.
 *
 * The HView camera's clips from Frigate (2026-12-04) carry their parameter sets only in the `hvcC`,
 * and its PPS there is 4 bytes, `44 01 c0 73`: it stops right after `diff_cu_qp_delta_depth`, with no
 * stop bit, so every field after that is missing. The Bedroom TV's MediaTek decoder and Android's
 * software decoder both took every frame and gave back no picture, without an error; the iPad's
 * decoder played them. The camera's usual PPS of this shape is `44 01 c0 73 c0 4c 90`: the missing
 * fields all at their defaults. A PPS cut off at exactly that place gets those fields; any other PPS
 * is left alone.
 */
@OptIn(UnstableApi::class)
class PpsRepairRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
        val index = out.indexOfFirst { it is MediaCodecVideoRenderer }
        if (index < 0) return
        out[index] = PpsRepairVideoRenderer(
            context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs, enableDecoderFallback,
            eventHandler, eventListener, MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
        )
    }
}

@OptIn(UnstableApi::class)
@Suppress("DEPRECATION")
private class PpsRepairVideoRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
    maxDroppedFramesToNotify: Int,
) : MediaCodecVideoRenderer(context, codecAdapterFactory, mediaCodecSelector, allowedJoiningTimeMs, enableDecoderFallback, eventHandler, eventListener, maxDroppedFramesToNotify) {
    override fun getMediaFormat(
        format: Format,
        codecMimeType: String,
        codecMaxValues: CodecMaxValues,
        codecOperatingRate: Float,
        deviceNeedsNoPostProcessWorkaround: Boolean,
        tunnelingAudioSessionId: Int,
    ): MediaFormat {
        val mediaFormat = super.getMediaFormat(format, codecMimeType, codecMaxValues, codecOperatingRate, deviceNeedsNoPostProcessWorkaround, tunnelingAudioSessionId)
        if (codecMimeType != MimeTypes.VIDEO_H265) return mediaFormat
        var i = 0
        while (mediaFormat.containsKey("csd-$i")) {
            val key = "csd-$i"
            val csd = mediaFormat.getByteBuffer(key) ?: break
            val bytes = ByteArray(csd.remaining()).also { csd.duplicate().get(it) }
            repairParameterSets(bytes)?.let { fixed ->
                mediaFormat.setByteBuffer(key, ByteBuffer.wrap(fixed))
                AppLog.i("FrigateClip", "Completed a PPS cut short in the stream's description ($key, ${bytes.size} → ${fixed.size} bytes)")
            }
            i++
        }
        return mediaFormat
    }
}

/** Annex B NAL units with 4-byte start codes, as Media3 writes `csd-0`, with a cut-short PPS completed; null when nothing needed it */
internal fun repairParameterSets(data: ByteArray): ByteArray? {
    val starts = (0..data.size - 4).filter { data[it] == 0.toByte() && data[it + 1] == 0.toByte() && data[it + 2] == 0.toByte() && data[it + 3] == 1.toByte() }
    if (starts.firstOrNull() != 0) return null
    var changed = false
    val out = ByteArrayOutputStream()
    starts.forEachIndexed { n, start ->
        val nal = data.copyOfRange(start + 4, starts.getOrElse(n + 1) { data.size })
        val fixed = if (nal.size >= 2 && (nal[0].toInt() shr 1) and 0x3f == 34) completePps(nal) else null
        if (fixed != null) changed = true
        out.write(byteArrayOf(0, 0, 0, 1))
        out.write(fixed ?: nal)
    }
    return if (changed) out.toByteArray() else null
}

/**
 * An H.265 PPS NAL unit (with its 2-byte header) whose RBSP ends right after `diff_cu_qp_delta_depth`,
 * without its stop bit, completed with the rest at defaults: no chroma QP offsets, no weighted
 * prediction, tiles or wavefronts, no loop filter across slices, deblocking control present but not
 * overridden or disabled with zero offsets, no scaling lists or list modification, the smallest
 * parallel merge level, no extensions, then the stop bit. Null for a PPS that isn't cut off there.
 */
private fun completePps(nal: ByteArray): ByteArray? {
    // The RBSP without emulation prevention bytes; a PPS this short has none
    val rbsp = nal.copyOfRange(2, nal.size)
    if (rbsp.any { it == 0.toByte() }) return null
    val reader = Bits(rbsp)
    try {
        reader.ue() // pps_pic_parameter_set_id
        reader.ue() // pps_seq_parameter_set_id
        reader.bits(7) // dependent_slice_segments_enabled, output_flag_present, num_extra_slice_header_bits (3), sign_data_hiding, cabac_init_present
        reader.ue() // num_ref_idx_l0_default_active_minus1
        reader.ue() // num_ref_idx_l1_default_active_minus1
        reader.se() // init_qp_minus26
        reader.bits(2) // constrained_intra_pred, transform_skip_enabled
        if (reader.bits(1) == 1) reader.ue() // cu_qp_delta_enabled, diff_cu_qp_delta_depth
    } catch (_: IndexOutOfBoundsException) {
        return null
    }
    // Cut off exactly here: nothing after, not even the stop bit
    if (reader.position != rbsp.size * 8) return null
    val writer = BitWriter()
    for (b in 0 until reader.position) writer.bit((rbsp[b / 8].toInt() shr (7 - b % 8)) and 1)
    writer.bit(1); writer.bit(1) // pps_cb_qp_offset 0, pps_cr_qp_offset 0 (se)
    repeat(6) { writer.bit(0) } // slice_chroma_qp_offsets_present, weighted_pred, weighted_bipred, transquant_bypass, tiles, entropy_coding_sync
    writer.bit(0) // pps_loop_filter_across_slices_enabled
    writer.bit(1) // deblocking_filter_control_present
    writer.bit(0); writer.bit(0) // deblocking_filter_override_enabled, pps_deblocking_filter_disabled
    writer.bit(1); writer.bit(1) // pps_beta_offset_div2 0, pps_tc_offset_div2 0 (se)
    writer.bit(0); writer.bit(0) // pps_scaling_list_data_present, lists_modification_present
    writer.bit(1) // log2_parallel_merge_level_minus2 0 (ue)
    writer.bit(0); writer.bit(0) // slice_segment_header_extension_present, pps_extension_present
    writer.bit(1) // rbsp_stop_one_bit
    return nal.copyOfRange(0, 2) + writer.bytes()
}

private class Bits(private val data: ByteArray) {
    var position = 0
        private set

    fun bits(count: Int): Int {
        var value = 0
        repeat(count) {
            if (position >= data.size * 8) throw IndexOutOfBoundsException()
            value = (value shl 1) or ((data[position / 8].toInt() shr (7 - position % 8)) and 1)
            position++
        }
        return value
    }

    fun ue(): Int {
        var zeros = 0
        while (bits(1) == 0) zeros++
        return (1 shl zeros) - 1 + bits(zeros)
    }

    fun se(): Int = ue().let { if (it % 2 == 1) (it + 1) / 2 else -(it / 2) }
}

private class BitWriter {
    private val out = ByteArrayOutputStream()
    private var current = 0
    private var count = 0

    fun bit(value: Int) {
        current = (current shl 1) or (value and 1)
        if (++count == 8) {
            out.write(current)
            current = 0
            count = 0
        }
    }

    // Alignment zeros after the stop bit
    fun bytes(): ByteArray {
        if (count > 0) out.write(current shl (8 - count))
        return out.toByteArray()
    }
}
