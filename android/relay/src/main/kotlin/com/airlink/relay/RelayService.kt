
package com.airlink.relay

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.airlink.protocol.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RelayUi(
    val running: Boolean = false,
    val wifiIp: String? = null,
    val usbIp: String? = null,
    val pcConnected: Boolean = false,
    val senderConnected: Boolean = false,
    val senderAddr: String = "",
    val rxMbps: Double = 0.0,
    val fwdPackets: Long = 0,
    val feedbackPackets: Long = 0,
    val drops: Long = 0,
    val interfaces: String = "",
    val log: List<String> = emptyList()
)

object RelayBus {
    private val _ui = MutableStateFlow(RelayUi())
    val ui = _ui.asStateFlow()

    fun update(f: (RelayUi) -> RelayUi) {
        _ui.value = f(_ui.value)
    }

    fun log(m: String) = update {
        it.copy(
            log = (
                it.log +
                "${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())}  $m"
            ).takeLast(80)
        )
    }
}

class RelayService : Service() {

    private var engine: RelayEngine? = null
    private var plan: NetPlan? = null

    private var supervisor: Thread? = null

    @Volatile
    private var stop = false

    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }

        if (supervisor != null) return START_STICKY

        // Android 10+ supports the typed foreground service overload.
        // Android 9 must use the two-argument overload.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                1,
                notification("Waiting for network…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(
                1,
                notification("Waiting for network…")
            )
        }

        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AirLink:relay"
            ).apply {
                acquire()
            }

        wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createWifiLock(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "AirLink:relay"
            ).apply {
                acquire()
            }

        stop = false

        RelayBus.update {
            it.copy(running = true)
        }

        supervisor = Thread(
            { supervise() },
            "airlink-relay-sup"
        ).also {
            it.start()
        }

        return START_STICKY
    }

    private fun supervise() {

        var lastBytes = 0L
        var lastT = System.nanoTime()

        while (!stop) {

            val p = try {
                NetDiscovery.discoverSystem()
            } catch (e: Exception) {
                NetPlan(null, null, "error ${e.message}")
            }

            if (
                p.ready &&
                (
                    engine == null ||
                    p.wifiIp != plan?.wifiIp ||
                    p.usbIp != plan?.usbIp
                )
            ) {

                engine?.stop()
                engine = null

                try {
                    val e = RelayEngine(
                        p.wifiIp!!,
                        p.usbIp!!,
                        log = { RelayBus.log(it) }
                    )

                    e.onEvent = ::onEvent
                    e.start()

                    engine = e
                    plan = p
                    lastBytes = 0

                    RelayBus.log(
                        "Relay up: hotspot side ${p.wifiIp}, USB side ${p.usbIp}"
                    )

                } catch (ex: Exception) {
                    RelayBus.log(
                        "Cannot start relay: ${ex.message}"
                    )
                    plan = null
                }

            } else if (!p.ready && engine != null) {

                engine?.stop()
                engine = null
                plan = null

                RelayBus.log(
                    "Network changed (${p.details}) — relay paused"
                )
            }

            val e = engine
            val now = System.nanoTime()

            val bytes = e?.stats?.rxBytes?.get() ?: 0L

            val mbps =
                if (e != null && now > lastT) {
                    (bytes - lastBytes) * 8.0 /
                        ((now - lastT) / 1e9) / 1e6
                } else {
                    0.0
                }

            lastBytes = bytes
            lastT = now

            RelayBus.update {
                it.copy(
                    wifiIp = p.wifiIp,
                    usbIp = p.usbIp,
                    interfaces = p.details,
                    pcConnected = e?.pcConnected == true,
                    rxMbps = mbps.coerceAtLeast(0.0),
                    fwdPackets = e?.stats?.fwdPackets?.get() ?: 0,
                    feedbackPackets = e?.stats?.feedbackPackets?.get() ?: 0,
                    drops = e?.stats?.let { s ->
                        s.dropMalformed.get() +
                            s.dropUnknown.get() +
                            s.dropUnauth.get() +
                            s.dropMac.get()
                    } ?: 0
                )
            }

            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(
                    1,
                    notification(
                        if (!p.ready) {
                            "Waiting: ${
                                if (p.wifiIp == null)
                                    "join Phone A's hotspot"
                                else ""
                            } ${
                                if (p.usbIp == null)
                                    "enable USB tethering"
                                else ""
                            }".trim()
                        } else {
                            "%.1f Mbps relayed".format(mbps)
                        }
                    )
                )

            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun onEvent(line: String) {

        when {

            line.startsWith("ESTABLISHED") -> {
                RelayBus.update {
                    it.copy(
                        senderConnected = true,
                        senderAddr = line.substringAfter("sender=", "")
                    )
                }

                RelayBus.log("Phone A connected")
            }

            line == "SENDER_LOST" -> {
                RelayBus.update {
                    it.copy(senderConnected = false)
                }

                RelayBus.log("Phone A stopped sending")
            }

            line == "EXPIRED" -> {
                RelayBus.log(
                    "Rejected an expired pairing attempt"
                )
            }
        }
    }

    private fun notification(text: String): Notification {

        val nm = getSystemService(NOTIFICATION_SERVICE)
                as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    "relay",
                    "AirLink relay",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopPi = PendingIntent.getService(
            this,
            1,
            Intent(this, RelayService::class.java)
                .setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, "relay")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("AirLink relay")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun shutdown() {

        stop = true

        supervisor?.interrupt()
        supervisor = null

        engine?.stop()
        engine = null
        plan = null

        wake?.let {
            if (it.isHeld) it.release()
        }
        wake = null

        wifiLock?.let {
            if (it.isHeld) it.release()
        }
        wifiLock = null

        RelayBus.update {
            RelayUi(log = it.log)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }

        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.airlink.relay.STOP"
    }
}
