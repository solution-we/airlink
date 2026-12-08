package com.airlink.protocol

/** A capture/encode operating point that the device has been verified to support. */
data class Profile(val width: Int, val height: Int, val fps: Int, val codec: Int) {
    val pixelRate: Long get() = width.toLong() * height * fps
}

data class AdaptiveConfig(
    val minBitrateKbps: Int = 1500,
    val maxBitrateKbps: Int = 120_000,
    val startBitrateKbps: Int = 8000,
    val rttBaselineMarginUs: Long = 40_000,
    val lossBackoffPermille: Int = 15,
    val stepUpAfterTicks: Int = 6,
    val profileDownAfterTicks: Int = 4,
    val profileUpAfterTicks: Int = 16,
    val profileChangeCooldownTicks: Int = 24,
)

data class Decision(val profile: Profile, val bitrateKbps: Int, val profileChanged: Boolean, val reason: String)

/**
 * Adaptive Maximum controller. Ladder is sorted best -> worst and must contain only
 * profiles the device encoder reported as supported. Tick once per feedback report (~500 ms).
 * Bitrate: AIMD with loss/RTT gates. Profile: moves down when bitrate cannot sustain the profile
 * at a minimum bits-per-pixel, moves up only after sustained headroom. Thermal state clamps both.
 */
class AdaptiveController(private val ladder: List<Profile>, private val cfg: AdaptiveConfig = AdaptiveConfig()) {
    init { require(ladder.isNotEmpty()) }
    private var idx = 0
    private var bitrate = cfg.startBitrateKbps.coerceIn(cfg.minBitrateKbps, cfg.maxBitrateKbps)
    private var ceiling = cfg.maxBitrateKbps
    private var baseRtt = Long.MAX_VALUE
    private var stable = 0; private var lowTicks = 0; private var headroomTicks = 0; private var cooldown = 0
    private var lastRtt = 0L

    val profile get() = ladder[idx]
    val bitrateKbps get() = bitrate

    /** bits per pixel needed for acceptable game-content quality (codec dependent). */
    fun minBitrateFor(p: Profile): Int {
        val bpp = when (p.codec) { Wire.CODEC_AV1 -> 0.035; Wire.CODEC_HEVC -> 0.045; else -> 0.07 }
        return (p.pixelRate * bpp / 1000).toInt().coerceAtLeast(cfg.minBitrateKbps)
    }

    fun onFeedback(fb: Feedback, thermalStatus: Int = 0, encoderOverloaded: Boolean = false): Decision {
        if (cooldown > 0) cooldown--
        if (fb.rttUs > 0) { baseRtt = minOf(baseRtt, fb.rttUs) }
        val rttBad = baseRtt != Long.MAX_VALUE && fb.rttUs > 0 && fb.rttUs > baseRtt * 2 + cfg.rttBaselineMarginUs
        val lossBad = fb.lossPermille > cfg.lossBackoffPermille
        var reason = "stable"
        when {
            lossBad || rttBad -> {
                val f = if (fb.lossPermille > 60) 0.7 else 0.85
                bitrate = (bitrate * f).toInt().coerceAtLeast(cfg.minBitrateKbps)
                // remember that this rate caused trouble; probe less aggressively above it
                ceiling = maxOf(cfg.minBitrateKbps, minOf(ceiling, (bitrate * 1.5).toInt().coerceAtLeast((bitrate / f).toInt())))
                stable = 0; reason = if (lossBad) "loss ${fb.lossPermille}‰" else "rtt rise"
            }
            else -> {
                stable++
                if (stable >= cfg.stepUpAfterTicks) {
                    val sentBelowCap = bitrate < ceiling
                    if (sentBelowCap) { bitrate = minOf(ceiling, (bitrate * 1.08 + 200).toInt()); reason = "probe up" }
                    else if (stable % 20 == 0) ceiling = minOf(cfg.maxBitrateKbps, (ceiling * 1.25).toInt())   // slowly re-open ceiling
                }
            }
        }
        // thermal clamp
        val thermalCap = when { thermalStatus >= 5 -> 0.35; thermalStatus >= 4 -> 0.5; thermalStatus >= 3 -> 0.7; else -> 1.0 }
        val effCap = (ceiling * thermalCap).toInt().coerceAtLeast(cfg.minBitrateKbps)
        if (bitrate > effCap) { bitrate = effCap; reason = "thermal $thermalStatus" }

        // profile selection
        var changed = false
        val need = minBitrateFor(ladder[idx])
        val thermalForcedIdx = when { thermalStatus >= 5 -> 3; thermalStatus >= 4 -> 2; thermalStatus >= 3 -> 1; else -> 0 }
        if ((bitrate < need * 0.8 || encoderOverloaded) && idx < ladder.size - 1) lowTicks++ else lowTicks = 0
        if (idx > 0 && bitrate >= minBitrateFor(ladder[idx - 1]) * 1.1 && idx > thermalForcedIdx && !lossBad && !rttBad) headroomTicks++ else headroomTicks = 0
        if (idx < thermalForcedIdx.coerceAtMost(ladder.size - 1)) { idx = thermalForcedIdx.coerceAtMost(ladder.size - 1); changed = true; reason = "thermal profile" }
        else if (lowTicks >= cfg.profileDownAfterTicks) { idx++; changed = true; reason = "profile down"; lowTicks = 0 }
        else if (headroomTicks >= cfg.profileUpAfterTicks && cooldown == 0) { idx--; changed = true; reason = "profile up"; headroomTicks = 0 }
        if (changed) { cooldown = cfg.profileChangeCooldownTicks; stable = 0 }
        return Decision(ladder[idx], bitrate, changed, reason)
    }
}
