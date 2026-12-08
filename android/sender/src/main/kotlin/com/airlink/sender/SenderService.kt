package com.airlink.sender

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.airlink.protocol.*

/** Foreground service owning the whole send pipeline: projection -> encoder -> packetizer -> link, plus audio and the adaptive engine. */
class SenderService : Service(), SenderLink.Listener {
    private var projection: MediaProjection? = null
    private var encoder: ScreenEncoder? = null
    private var audio: AudioCapture? = null
    private var link: SenderLink? = null
    private var caps: DeviceCaps? = null
    private var controller: AdaptiveController? = null
    private var wake: PowerManager.WakeLock? = null
    private lateinit var dm: DisplayManager
    private val lock = Any()
    @Volatile private var configId = 0
    @Volatile private var cfg: StreamConfig? = null
    @Volatile private var manual = false
    private var manualProfile: Profile? = null; private var manualKbps = 0
    private var codec = Wire.CODEC_H264
    private var stopping = false; private var statsThread: Thread? = null
    private var lastSize = 0 to 0; private var lastFrames = 0L; private var lastFb: Feedback? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}; override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { if (id == 0) onRotationMaybe() }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || projection != null) return START_NOT_STICKY
        val pairing = PairingPayload.parse(intent.getStringExtra(EXTRA_URI) ?: "") ?: run { SenderBus.log("Invalid QR code"); stopSelf(); return START_NOT_STICKY }
        val micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        startForeground(1, notification("Starting…"), if (Build.VERSION.SDK_INT >= 29)
            (ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or (if (micOk && Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)) else 0)
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirLink:send").apply { acquire() }
        dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(intent.getIntExtra(EXTRA_CODE, 0), intent.getParcelableExtra<Intent>(EXTRA_DATA)!!)
        proj.registerCallback(object : MediaProjection.Callback() { override fun onStop() { SenderBus.log("Screen capture stopped by system"); shutdown() } }, null)
        projection = proj
        val c = Capabilities.probe(dm); caps = c
        codec = c.autoCodec() ?: run { SenderBus.log("No usable video encoder"); shutdown(); return START_NOT_STICKY }
        SenderBus.update { it.copy(sharing = true, caps = c.describe(), codecs = c.encoders.map { e -> DeviceCaps.codecName(e.codec) }, ladder = c.ladders[codec].orEmpty().map { p -> "${p.width}x${p.height}@${p.fps}" }) }
        SenderBus.log("Device: ${c.describe()}"); SenderBus.log("Auto codec: ${DeviceCaps.codecName(codec)}")
        SenderBus.commandHandler = ::onCommand
        dm.registerDisplayListener(displayListener, null)
        val enc = ScreenEncoder(proj, resources.displayMetrics.densityDpi, ::onEncoded) { SenderBus.log(it) }; encoder = enc
        val a = AudioCapture(proj) { pcm, pts -> link?.packetizer?.let { link?.send(it.audio(pcm, 0, pcm.size, pts)) } }
        if (a.start(micOk)) { audio = a; SenderBus.update { it.copy(audio = if (a.systemAvailable) "Game audio" else "Mic only") } } else SenderBus.update { it.copy(audio = "Unavailable") }
        rebuildController()
        link = SenderLink(pairing, this).also { it.start() }
        statsThread = Thread({ statsLoop() }, "airlink-stats").also { it.start() }
        return START_NOT_STICKY
    }

    // ---- quality management ----
    private fun ladder() = caps!!.ladders[codec].orEmpty()
    private fun orient(p: Profile): Profile { val (w, h) = Capabilities.displaySize(dm); return if (h > w) p.copy(width = p.height, height = p.width) else p }
    private fun encName() = caps!!.encoders.first { it.codec == codec }.name

    private fun rebuildController() {
        val l = ladder(); if (l.isEmpty()) return
        val e = caps!!.encoders.first { it.codec == codec }
        val start = AdaptiveController(l).minBitrateFor(l[0]).coerceIn(4000, 40000).coerceAtMost(e.maxBitrateKbps)
        controller = AdaptiveController(l, AdaptiveConfig(startBitrateKbps = start, maxBitrateKbps = minOf(e.maxBitrateKbps, 150_000)))
    }

    private fun startEncoder(p: Profile, kbps: Int): Boolean = synchronized(lock) {
        val op = orient(p)
        var ok = encoder?.start(op, kbps, encName()) == true
        if (!ok) { // fall back one rung at a time
            val l = ladder(); var i = l.indexOf(p).let { if (it < 0) 0 else it + 1 }
            while (!ok && i < l.size) { ok = encoder?.start(orient(l[i]), kbps.coerceAtMost(20000), encName()) == true; i++ }
        }
        if (ok) { lastSize = Capabilities.displaySize(dm); announce(); SenderBus.update { s -> val q = encoder!!.profile!!; s.copy(width = q.width, height = q.height, fps = q.fps, bitrateKbps = encoder!!.bitrateKbps, codec = DeviceCaps.codecName(codec)) } }
        ok
    }

    private fun announce() {
        val p = encoder?.profile ?: return
        cfg = StreamConfig(++configId and 0xFFFF, codec, 0, p.width, p.height, p.fps, encoder!!.bitrateKbps, AudioCapture.RATE, 2, audio != null)
        sendConfig(); encoder?.requestKeyFrame()
    }
    private fun sendConfig() { val c = cfg ?: return; val pk = link?.packetizer ?: return; link?.send(pk.config(c)) }

    private fun onRotationMaybe() {
        if (stopping || encoder?.profile == null) return
        val (w, h) = Capabilities.displaySize(dm); if ((w > h) == (lastSize.first > lastSize.second)) return
        SenderBus.log("Orientation changed — restarting encoder"); val p = if (manual) manualProfile else controller?.profile
        Thread { p?.let { startEncoder(it, encoder?.bitrateKbps ?: 8000) } }.start()
    }

    private fun onEncoded(data: ByteArray, len: Int, key: Boolean, ptsUs: Long) {
        val pk = link?.packetizer ?: return
        pk.video(data, 0, len, key, ptsUs) { link?.send(it) }
    }

    // ---- SenderLink.Listener ----
    override fun onLinkState(connected: Boolean, detail: String) {
        SenderBus.update { it.copy(connected = connected, status = detail) }; SenderBus.log(detail)
        if (!connected && detail.contains("expired")) shutdown()
    }
    override fun onConnected(packetizer: Packetizer) {
        Thread {
            if (encoder?.profile == null) { val l = ladder(); val first = if (manual) manualProfile ?: l[0] else controller?.profile ?: l[0]; startEncoder(first, if (manual) manualKbps else controller?.bitrateKbps ?: 8000) }
            else announce()
        }.start()
    }
    override fun onPacket(type: Int, payload: ByteArray) {
        when (type) {
            Wire.T_FEEDBACK -> Feedback.decode(payload)?.let { onFeedback(it) }
            Wire.T_CONTROL -> if (payload.isNotEmpty()) when (payload[0].toInt()) {
                Wire.CMD_KEYFRAME -> { encoder?.requestKeyFrame(); sendConfig() }
                Wire.CMD_MUTE -> onCommand(SenderBus.Cmd.Mute(payload.getOrElse(1) { 0 }.toInt() == 1))
                Wire.CMD_MIC -> onCommand(SenderBus.Cmd.Mic(payload.getOrElse(1) { 0 }.toInt() == 1))
                Wire.CMD_SET_MODE -> if (payload.size >= 13) {
                    val bb = java.nio.ByteBuffer.wrap(payload, 1, 12); val m = bb.get().toInt() == 1; val w = bb.short.toInt() and 0xFFFF; bb.short; val f = bb.short.toInt() and 0xFFFF; val k = bb.int; val c = bb.get().toInt()
                    onCommand(SenderBus.Cmd.Manual(m, w, f, k, c))
                }
            }
        }
    }

    private fun onFeedback(fb: Feedback) {
        lastFb = fb; SenderBus.update { it.copy(rttMs = fb.rttUs / 1000.0, lossPermille = fb.lossPermille) }
        if (manual) return
        val ctl = controller ?: return; val thermal = if (Build.VERSION.SDK_INT >= 29) (getSystemService(POWER_SERVICE) as PowerManager).currentThermalStatus else 0
        val frameMs = 1000.0 / (encoder?.profile?.fps ?: 60)
        val d = ctl.onFeedback(fb, thermal, fb.decodeMsX10 / 10.0 > frameMs * 1.2)
        SenderBus.update { it.copy(thermal = thermal, lastReason = d.reason) }
        if (d.profileChanged) { SenderBus.log("Quality: ${d.profile.width}x${d.profile.height}@${d.profile.fps} ${d.bitrateKbps / 1000} Mbps (${d.reason})"); Thread { startEncoder(d.profile, d.bitrateKbps) }.start() }
        else { encoder?.setBitrate(d.bitrateKbps); SenderBus.update { it.copy(bitrateKbps = d.bitrateKbps) } }
    }

    private fun onCommand(c: SenderBus.Cmd) {
        when (c) {
            is SenderBus.Cmd.Stop -> shutdown()
            is SenderBus.Cmd.Mute -> { audio?.muted = c.on; SenderBus.update { it.copy(muted = c.on) } }
            is SenderBus.Cmd.Mic -> { audio?.micEnabled = c.on; SenderBus.update { it.copy(mic = c.on) } }
            is SenderBus.Cmd.Keyframe -> encoder?.requestKeyFrame()
            is SenderBus.Cmd.Manual -> Thread {
                manual = c.on; SenderBus.update { it.copy(manual = c.on) }
                if (!c.on) { rebuildController(); controller?.let { startEncoder(it.profile, it.bitrateKbps) }; return@Thread }
                val cc = caps!!; if (c.codec != 0 && cc.encoders.any { e -> e.codec == c.codec }) { codec = c.codec }
                val l = ladder(); if (l.isEmpty()) return@Thread
                val p = l.filter { it.fps <= (if (c.fps > 0) c.fps else 1000) && Math.max(it.width, it.height) <= (if (c.longSide > 0) c.longSide else Int.MAX_VALUE) }.firstOrNull() ?: l.last()
                manualProfile = p; manualKbps = if (c.kbps > 0) c.kbps else controller?.bitrateKbps ?: 20000
                SenderBus.log("Manual: ${p.width}x${p.height}@${p.fps} ${manualKbps / 1000} Mbps ${DeviceCaps.codecName(codec)} (may drop frames if the link or encoder can't keep up)")
                startEncoder(p, manualKbps)
            }.start()
        }
    }

    private fun statsLoop() {
        var tick = 0
        while (!stopping) {
            try { Thread.sleep(1000) } catch (_: InterruptedException) { return }
            val e = encoder; val f = e?.framesOut ?: 0L; val fps = (f - lastFrames).toInt(); lastFrames = f
            SenderBus.update { it.copy(measuredFps = fps, audioPeak = audio?.peak ?: 0) }
            if (link?.packetizer != null && ++tick % 1 == 0) sendConfig()      // config is re-sent every second (cheap, makes joins/resyncs instant)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(1, notification("${SenderBus.ui.value.width}x${SenderBus.ui.value.height} @ $fps fps"))
        }
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("airlink", "AirLink streaming", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "airlink").setSmallIcon(android.R.drawable.ic_menu_share).setContentTitle("AirLink is mirroring your screen").setContentText(text).setOngoing(true).setContentIntent(pi).build()
    }

    private fun shutdown() {
        if (stopping) return; stopping = true
        SenderBus.commandHandler = null
        try { dm.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        audio?.stop(); encoder?.release(); link?.stop(); try { projection?.stop() } catch (_: Exception) {}
        wake?.let { if (it.isHeld) it.release() }; statsThread?.interrupt()
        SenderBus.update { it.copy(sharing = false, connected = false, status = "Stopped", width = 0, height = 0, fps = 0, measuredFps = 0) }
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    override fun onDestroy() { shutdown(); super.onDestroy() }

    companion object { const val EXTRA_URI = "uri"; const val EXTRA_CODE = "code"; const val EXTRA_DATA = "data" }
}
