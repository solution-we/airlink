package com.airlink.sender

import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import com.airlink.protocol.Profile
import com.airlink.protocol.Wire

data class EncoderInfo(val codec: Int, val mime: String, val name: String, val hardware: Boolean, val maxBitrateKbps: Int, val widthAlign: Int, val heightAlign: Int)

/** What this particular phone can actually do. Everything offered in the UI/ladder is filtered through the encoder's own capability queries. */
data class DeviceCaps(
    val nativeLong: Int, val nativeShort: Int, val maxRefreshHz: Int, val refreshRates: List<Int>,
    val encoders: List<EncoderInfo>, val ladders: Map<Int, List<Profile>>
) {
    fun describe(): String = "native ${nativeLong}x$nativeShort @${maxRefreshHz}Hz; encoders: " +
        encoders.joinToString { "${codecName(it.codec)}${if (it.hardware) "(hw)" else "(sw)"}" }
    /** Best automatic codec: hardware HEVC, then hardware H.264. AV1 is manual-only until verified on the device. */
    fun autoCodec(): Int? = listOf(Wire.CODEC_HEVC, Wire.CODEC_H264).firstOrNull { c -> encoders.any { it.codec == c && it.hardware } }
        ?: encoders.firstOrNull { it.codec == Wire.CODEC_H264 }?.codec
    companion object {
        fun codecName(c: Int) = when (c) { Wire.CODEC_H264 -> "H.264"; Wire.CODEC_HEVC -> "HEVC"; Wire.CODEC_AV1 -> "AV1"; else -> "?" }
        fun mime(c: Int) = when (c) { Wire.CODEC_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC; Wire.CODEC_AV1 -> "video/av01"; else -> MediaFormat.MIMETYPE_VIDEO_AVC }
    }
}

object Capabilities {
    fun displaySize(dm: DisplayManager): Pair<Int, Int> {
        val m = DisplayMetrics(); @Suppress("DEPRECATION") dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m); return m.widthPixels to m.heightPixels
    }

    fun probe(dm: DisplayManager): DeviceCaps {
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val (w, h) = displaySize(dm); val long = maxOf(w, h); val short = minOf(w, h)
        val rates = display.supportedModes.map { Math.round(it.refreshRate) }.distinct().sortedDescending()
        val maxHz = rates.maxOrNull() ?: Math.round(display.refreshRate)
        val encs = ArrayList<EncoderInfo>(); val ladders = HashMap<Int, List<Profile>>()
        for (codec in listOf(Wire.CODEC_H264, Wire.CODEC_HEVC, Wire.CODEC_AV1)) {
            val mime = DeviceCaps.mime(codec)
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
            val best = infos.sortedByDescending { if (isHw(it)) 1 else 0 }.firstOrNull() ?: continue
            val vc = best.getCapabilitiesForType(mime).videoCapabilities ?: continue
            encs.add(EncoderInfo(codec, mime, best.name, isHw(best), vc.bitrateRange.upper / 1000, vc.widthAlignment, vc.heightAlignment))
            ladders[codec] = buildLadder(vc, codec, long, short, maxHz)
        }
        return DeviceCaps(long, short, maxHz, rates, encs, ladders)
    }

    private fun isHw(i: MediaCodecInfo) = if (Build.VERSION.SDK_INT >= 29) i.isHardwareAccelerated && !i.isSoftwareOnly
        else !i.name.startsWith("OMX.google.") && !i.name.startsWith("c2.android.")

    /** All (resolution, fps) points the encoder confirms, best first, with near-duplicates pruned. */
    fun buildLadder(vc: MediaCodecInfo.VideoCapabilities, codec: Int, long: Int, short: Int, maxHz: Int): List<Profile> {
        val longs = listOf(long, 2560, 1920, 1600, 1280, 960).filter { it <= long }.distinct()
        val fpsList = listOf(maxHz, 144, 120, 90, 60, 45, 30).filter { it <= maxHz }.distinct()
        val out = ArrayList<Profile>()
        for (l in longs) {
            val s = alignDown(Math.round(l.toFloat() * short / long), maxOf(2, vc.heightAlignment)); val ll = alignDown(l, maxOf(2, vc.widthAlignment))
            for (f in fpsList) if (vc.isSizeSupported(ll, s) && vc.areSizeAndRateSupported(ll, s, f.toDouble())) out.add(Profile(ll, s, f, codec))
        }
        out.sortByDescending { it.pixelRate }
        val pruned = ArrayList<Profile>()
        for (p in out) if (pruned.isEmpty() || p.pixelRate < pruned.last().pixelRate * 0.85) pruned.add(p)
        return pruned
    }

    fun alignDown(v: Int, a: Int) = v - v % a
}
