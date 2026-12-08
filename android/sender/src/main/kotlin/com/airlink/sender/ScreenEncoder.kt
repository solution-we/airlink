package com.airlink.sender

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.airlink.protocol.Profile

/**
 * MediaProjection -> VirtualDisplay -> hardware MediaCodec (Surface input) -> Annex-B access units.
 * Every key frame is emitted with the codec config (SPS/PPS/VPS) prepended so a late-joining/resyncing decoder can always start.
 */
class ScreenEncoder(
    private val projection: MediaProjection, private val dpi: Int,
    private val onFrame: (data: ByteArray, len: Int, key: Boolean, ptsUs: Long) -> Unit,
    private val onError: (String) -> Unit
) {
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var csd: ByteArray = ByteArray(0)
    var profile: Profile? = null; private set
    var bitrateKbps = 0; private set
    @Volatile var framesOut = 0L; @Volatile var bytesOut = 0L

    /** (Re)start with a profile. Safe to call repeatedly: tears down the old encoder and re-attaches the VirtualDisplay to the new input surface. */
    @Synchronized fun start(p: Profile, kbps: Int, name: String): Boolean {
        stopCodecOnly()
        val format = MediaFormat.createVideoFormat(DeviceCaps.mime(p.codec), p.width, p.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, p.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PRIORITY, 0)                       // real-time
            setInteger(MediaFormat.KEY_OPERATING_RATE, p.fps)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= 30) { setInteger(MediaFormat.KEY_LATENCY, 1); setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / minOf(p.fps, 30))   // keep a static screen alive
        }
        return try {
            val c = MediaCodec.createByCodecName(name)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val s = c.createInputSurface(); c.start()
            codec = c; surface = s; profile = p; bitrateKbps = kbps; csd = ByteArray(0)
            val dm = display
            if (dm == null) display = projection.createVirtualDisplay("AirLink", p.width, p.height, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC, s, null, null)
            else { dm.resize(p.width, p.height, dpi); dm.surface = s }
            running = true; thread = Thread({ drain(c) }, "airlink-encoder").also { it.priority = Thread.MAX_PRIORITY; it.start() }
            true
        } catch (e: Exception) { Log.e(TAG, "encoder start failed for $name $p", e); stopCodecOnly(); onError("Encoder ${p.width}x${p.height}@${p.fps} failed: ${e.message}"); false }
    }

    fun setBitrate(kbps: Int) {
        val c = codec ?: return; if (kbps == bitrateKbps) return
        try { c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000) }); bitrateKbps = kbps } catch (e: Exception) { Log.w(TAG, "bitrate change failed", e) }
    }

    fun requestKeyFrame() { try { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (e: Exception) { Log.w(TAG, "sync frame failed", e) } }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo(); var buf = ByteArray(1 shl 20)
        while (running) {
            val idx = try { c.dequeueOutputBuffer(info, 10_000) } catch (e: Exception) { if (running) onError("Encoder stopped: ${e.message}"); return }
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat; val parts = ArrayList<ByteArray>()
                    for (k in listOf("csd-0", "csd-1", "csd-2")) f.getByteBuffer(k)?.let { b -> val a = ByteArray(b.remaining()); b.duplicate().get(a); parts.add(a) }
                    if (parts.isNotEmpty()) csd = parts.fold(ByteArray(0)) { acc, x -> acc + x }
                }
                idx >= 0 -> {
                    val out = c.getOutputBuffer(idx)
                    if (out != null && info.size > 0) {
                        out.position(info.offset); out.limit(info.offset + info.size)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) { csd = ByteArray(info.size).also { out.get(it) } }
                        else {
                            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            val extra = if (key && csd.isNotEmpty()) csd.size else 0; val total = extra + info.size
                            if (buf.size < total) buf = ByteArray(total * 2)
                            if (extra > 0) System.arraycopy(csd, 0, buf, 0, extra)
                            out.get(buf, extra, info.size)
                            framesOut++; bytesOut += total
                            onFrame(buf, total, key, info.presentationTimeUs)
                        }
                    }
                    c.releaseOutputBuffer(idx, false)
                }
            }
        }
    }

    private fun stopCodecOnly() {
        running = false; thread?.join(500); thread = null
        try { codec?.stop() } catch (_: Exception) {}; try { codec?.release() } catch (_: Exception) {}
        try { surface?.release() } catch (_: Exception) {}
        codec = null; surface = null
    }

    @Synchronized fun release() { stopCodecOnly(); try { display?.release() } catch (_: Exception) {}; display = null }
    companion object { private const val TAG = "AirLink/Enc" }
}
