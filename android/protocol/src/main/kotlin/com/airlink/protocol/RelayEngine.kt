package com.airlink.protocol

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.*
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class RelayStats {
    val rxPackets = AtomicLong(); val rxBytes = AtomicLong(); val fwdPackets = AtomicLong(); val feedbackPackets = AtomicLong()
    val dropMalformed = AtomicLong(); val dropUnknown = AtomicLong(); val dropUnauth = AtomicLong(); val dropMac = AtomicLong(); val dropInjected = AtomicLong()
}

/**
 * Packet relay for Phone B. Wi-Fi side (hotspot client): UDP data socket for the sender.
 * USB side (tether): TCP control for the PC + UDP socket toward the PC.
 * Never decodes video: it only authenticates and forwards datagrams unchanged.
 */
class RelayEngine(
    private val wifiBind: String, private val usbBind: String,
    private val dataPort: Int = Wire.DEFAULT_DATA_PORT, private val feedbackPort: Int = Wire.DEFAULT_FEEDBACK_PORT,
    private val controlPort: Int = Wire.DEFAULT_CONTROL_PORT,
    private val idleTtlMs: Long = 15 * 60_000L,
    private val testDropPermille: Int = 0,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    private class Session(val id: Int, val token: ByteArray, val pairingDeadlineMs: Long) {
        val tokenKey = Crypto.tokenKey(token)
        @Volatile var key: ByteArray? = null
        @Volatile var sender: InetSocketAddress? = null
        @Volatile var established = false
        @Volatile var lastRxMs = 0L
        var lastSn: String? = null; var lastAck: ByteArray? = null
        val seen = HashSet<String>()
        @Volatile var lostNotified = false
    }

    val stats = RelayStats()
    @Volatile private var running = false
    @Volatile private var session: Session? = null
    @Volatile private var pcAddr: InetSocketAddress? = null
    @Volatile private var ctlOut: PrintWriter? = null
    private var wifiSock: DatagramSocket? = null
    private var usbSock: DatagramSocket? = null
    private var server: ServerSocket? = null
    private val rnd = SecureRandom()
    @Volatile var onEvent: (String) -> Unit = {}
    /** True while the PC has an active control connection (valid OPEN). */
    val pcConnected: Boolean get() = ctlOut != null

    fun start() {
        running = true
        wifiSock = DatagramSocket(null).apply { reuseAddress = true; receiveBufferSize = 4 shl 20; soTimeout = 500; bind(InetSocketAddress(wifiBind, dataPort)) }
        usbSock = DatagramSocket(null).apply { reuseAddress = true; receiveBufferSize = 1 shl 20; sendBufferSize = 4 shl 20; bind(InetSocketAddress(usbBind, feedbackPort)) }
        server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(usbBind, controlPort), 2) }
        log("relay listening wifi=$wifiBind:$dataPort usb=$usbBind:$feedbackPort/$controlPort")
        thread(name = "relay-wifi", isDaemon = true) { wifiLoop() }
        thread(name = "relay-usb", isDaemon = true) { usbLoop() }
        thread(name = "relay-ctl", isDaemon = true) { controlLoop() }
        thread(name = "relay-stats", isDaemon = true) { statsLoop() }
    }

    fun stop() {
        running = false
        runCatching { wifiSock?.close() }; runCatching { usbSock?.close() }; runCatching { server?.close() }
    }

    private fun emit(line: String) { onEvent(line); synchronized(this) { ctlOut?.let { it.print(line + "\n"); it.flush() } } }

    private fun wifiLoop() {
        val buf = ByteArray(Wire.MAX_PACKET + 64); val dp = DatagramPacket(buf, buf.size)
        val sock = wifiSock!!
        while (running) {
            dp.setData(buf, 0, buf.size)
            try { sock.receive(dp) } catch (e: SocketTimeoutException) { checkSenderAlive(); continue } catch (e: Exception) { if (running) log("wifi rx error $e"); break }
            val len = dp.length
            stats.rxPackets.incrementAndGet(); stats.rxBytes.addAndGet(len.toLong())
            val h = Packets.parse(buf, len) ?: run { stats.dropMalformed.incrementAndGet(); null } ?: continue
            val s = session
            if (s == null || h.session != s.id) { stats.dropUnknown.incrementAndGet(); continue }
            val src = InetSocketAddress(dp.address, dp.port)
            if (h.type == Wire.T_HELLO) { handleHello(s, h, buf, len, src); continue }
            val key = s.key
            if (key == null || src != s.sender) { stats.dropUnauth.incrementAndGet(); continue }
            if (!Packets.verify(key, buf, len)) { stats.dropMac.incrementAndGet(); continue }
            s.lastRxMs = now(); s.lostNotified = false
            if (testDropPermille > 0 && h.type == Wire.T_VIDEO && rnd.nextInt(1000) < testDropPermille) { stats.dropInjected.incrementAndGet(); continue }
            val pc = pcAddr ?: continue
            try { usbSock!!.send(DatagramPacket(buf, 0, len, pc)); stats.fwdPackets.incrementAndGet() } catch (e: Exception) { if (running) log("fwd error $e") }
        }
    }

    private fun handleHello(s: Session, h: Header, buf: ByteArray, len: Int, src: InetSocketAddress) {
        if (!Packets.verify(s.tokenKey, buf, len) || h.payloadLen < 8) { stats.dropMac.incrementAndGet(); return }
        val t = now()
        if (!s.established && t > s.pairingDeadlineMs) { log("pairing expired"); emit("EXPIRED"); return }
        if (s.established && t - s.lastRxMs > idleTtlMs) { log("session idle-expired"); emit("EXPIRED"); return }
        val sn = buf.copyOfRange(Wire.HEADER, Wire.HEADER + 8); val snHex = sn.toHex()
        if (snHex == s.lastSn && src == s.sender) { s.lastAck?.let { wifiSock!!.send(DatagramPacket(it, it.size, src)) }; return }
        if (!s.seen.add(snHex)) { stats.dropUnauth.incrementAndGet(); return }   // replayed HELLO
        val rn = ByteArray(8).also { rnd.nextBytes(it) }
        val key = Crypto.sessionKey(s.token, s.id, sn, rn)
        val ack = Packets.build(s.tokenKey, Header(Wire.T_HELLO_ACK, 0, 0, s.id, 0, 0, 0, 1, 0, 8), rn)
        s.lastSn = snHex; s.lastAck = ack; s.key = key; s.sender = src; s.established = true; s.lastRxMs = t; s.lostNotified = false
        emit("ESTABLISHED sn=$snHex rn=${rn.toHex()} sender=${src.address.hostAddress}:${src.port}")
        wifiSock!!.send(DatagramPacket(ack, ack.size, src))
    }

    private fun usbLoop() {
        val buf = ByteArray(Wire.MAX_PACKET + 64); val dp = DatagramPacket(buf, buf.size)
        val sock = usbSock!!
        while (running) {
            dp.setData(buf, 0, buf.size)
            try { sock.receive(dp) } catch (e: SocketTimeoutException) { continue } catch (e: Exception) { if (running) log("usb rx error $e"); break }
            val len = dp.length
            val h = Packets.parse(buf, len) ?: continue
            val s = session ?: continue; val key = s.key ?: continue; val to = s.sender ?: continue
            if (h.session != s.id || !Packets.verify(key, buf, len)) { stats.dropMac.incrementAndGet(); continue }
            try { wifiSock!!.send(DatagramPacket(buf, 0, len, to)); stats.feedbackPackets.incrementAndGet() } catch (e: Exception) { if (running) log("fb error $e") }
        }
    }

    private fun checkSenderAlive() {
        val s = session ?: return
        if (s.established && !s.lostNotified && now() - s.lastRxMs > 3000) { s.lostNotified = true; emit("SENDER_LOST") }
    }

    private fun controlLoop() {
        while (running) {
            val c = try { server!!.accept() } catch (e: Exception) { break }
            thread(name = "relay-ctl-conn", isDaemon = true) { handleControl(c) }
        }
    }

    private fun handleControl(c: Socket) {
        var wrRef: PrintWriter? = null
        try {
            val rd = BufferedReader(InputStreamReader(c.getInputStream()), 1024)
            val wr = PrintWriter(c.getOutputStream(), false); wrRef = wr
            log("control connection from ${c.inetAddress.hostAddress}")
            while (running) {
                val line = rd.readLine() ?: break
                val parts = line.trim().split(' '); val kv = parts.drop(1).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
                when (parts[0]) {
                    "OPEN" -> try {
                        val id = kv.getValue("session").toLong(16).toInt(); val tok = kv.getValue("token").hexToBytes()
                        val ttl = kv.getValue("ttl").toLong(); val udp = kv.getValue("udp").toInt()
                        require(tok.size == 16 && ttl in 1..3600 && udp in 1..65535)
                        val old = session
                        if (old == null || old.id != id || !MessageDigestEq(old.token, tok)) session = Session(id, tok, now() + ttl * 1000)
                        pcAddr = InetSocketAddress(c.inetAddress, udp)
                        synchronized(this) { ctlOut = wr }   // only a valid OPEN claims the event channel (probes can't hijack it)
                        emitDirect(wr, "OK hotspot=$wifiBind port=$dataPort usbip=$usbBind fb=$feedbackPort")
                    } catch (e: Exception) { emitDirect(wr, "ERR bad-open") }
                    "CLOSE" -> { session = null; emitDirect(wr, "OK closed") }
                    else -> emitDirect(wr, "ERR unknown")
                }
            }
        } catch (e: Exception) { log("control closed: $e") } finally {
            synchronized(this) { if (ctlOut === wrRef) ctlOut = null }; runCatching { c.close() }
        }
    }

    @Suppress("FunctionName") private fun MessageDigestEq(a: ByteArray, b: ByteArray) = java.security.MessageDigest.isEqual(a, b)
    private fun emitDirect(wr: PrintWriter, line: String) { synchronized(this) { wr.print(line + "\n"); wr.flush() } }

    private fun statsLoop() {
        while (running) {
            try { Thread.sleep(1000) } catch (e: InterruptedException) { break }
            emit("STATS rx=${stats.rxPackets.get()} fwd=${stats.fwdPackets.get()} fb=${stats.feedbackPackets.get()} bytes=${stats.rxBytes.get()} drop=${stats.dropMalformed.get() + stats.dropUnknown.get() + stats.dropUnauth.get() + stats.dropMac.get()}")
        }
    }
}
