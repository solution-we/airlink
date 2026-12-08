package com.airlink.sender

import com.airlink.protocol.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * Sender's UDP link to the relay (Phone B). Performs the token-authenticated HELLO handshake, derives the session key,
 * dispatches feedback/NACK/ping/control packets, and transparently re-handshakes when the path goes silent (hotspot blip, USB re-plug).
 */
class SenderLink(private val pairing: PairingPayload, private val listener: Listener) {
    interface Listener {
        fun onLinkState(connected: Boolean, detail: String)
        fun onConnected(packetizer: Packetizer)          // called after every (re)handshake
        fun onPacket(type: Int, payload: ByteArray)
    }

    @Volatile private var running = false
    @Volatile private var sock: DatagramSocket? = null
    @Volatile var packetizer: Packetizer? = null; private set
    private val relay = InetSocketAddress(pairing.host, pairing.port)
    private var thread: Thread? = null
    @Volatile var txBytes = 0L

    fun start() { running = true; thread = Thread({ run() }, "airlink-link").also { it.start() } }
    fun stop() { running = false; try { packetizer?.simple(Wire.T_BYE, ByteArray(0))?.let { send(it) } } catch (_: Exception) {}; sock?.close(); thread?.join(500) }

    fun send(b: ByteArray) { val s = sock ?: return; try { s.send(DatagramPacket(b, b.size, relay)); txBytes += b.size } catch (_: Exception) {} }

    private fun open(): DatagramSocket {
        val s = DatagramSocket(null)
        // Bind to our address on the hotspot subnet so Android routes via the hotspot interface rather than cellular.
        val local = NetDiscovery.localAddressNear(pairing.host)
        s.reuseAddress = true; s.bind(InetSocketAddress(local?.let { java.net.InetAddress.getByName(it) }, 0))
        s.soTimeout = 250; s.sendBufferSize = 2 shl 20; s.receiveBufferSize = 1 shl 20
        return s
    }

    private fun run() {
        val buf = ByteArray(Wire.MAX_PACKET + 64); val rnd = SecureRandom(); var attempt = 0
        while (running) {
            if (pairing.isExpired(System.currentTimeMillis() / 1000) && attempt == 0 && packetizer == null) { listener.onLinkState(false, "QR code expired — scan a new one"); running = false; return }
            try { sock?.close(); sock = open() } catch (e: Exception) { listener.onLinkState(false, "Cannot open socket: ${e.message}"); sleep(1000); continue }
            val s = sock!!; val tkey = Crypto.tokenKey(pairing.token)
            val sn = ByteArray(8).also { rnd.nextBytes(it) }
            val hello = Packets.build(tkey, Header(Wire.T_HELLO, 0, 0, pairing.session, 0, 0, 0, 1, 0, 8), sn)
            var key: ByteArray? = null; val t0 = System.currentTimeMillis()
            listener.onLinkState(false, "Connecting to relay ${pairing.host}…")
            while (running && key == null && System.currentTimeMillis() - t0 < 8000) {
                send(hello)
                val end = System.currentTimeMillis() + 400
                while (running && key == null && System.currentTimeMillis() < end) {
                    val d = DatagramPacket(buf, buf.size)
                    try { s.receive(d) } catch (e: SocketTimeoutException) { continue } catch (e: Exception) { break }
                    val h = Packets.parse(buf, d.length) ?: continue
                    if (h.type == Wire.T_HELLO_ACK && Packets.verify(tkey, buf, d.length) && h.payloadLen >= 8)
                        key = Crypto.sessionKey(pairing.token, pairing.session, sn, buf.copyOfRange(Wire.HEADER, Wire.HEADER + 8))
                }
            }
            if (!running) return
            if (key == null) { attempt++; listener.onLinkState(false, "Relay not answering. Is Phone B connected to this hotspot and the relay app running?"); sleep(1000); continue }
            attempt = 0
            val pk = Packetizer(pairing.session, key); packetizer = pk
            listener.onLinkState(true, "Connected via relay"); listener.onConnected(pk)
            var lastRx = System.currentTimeMillis()
            while (running) {
                val d = DatagramPacket(buf, buf.size)
                try { s.receive(d) } catch (e: SocketTimeoutException) { if (System.currentTimeMillis() - lastRx > 5000) break; continue } catch (e: Exception) { break }
                val h = Packets.parse(buf, d.length) ?: continue
                if (!Packets.verify(key, buf, d.length)) continue
                lastRx = System.currentTimeMillis()
                if (h.type == Wire.T_NACK) { pk.resolveNack(buf.copyOfRange(Wire.HEADER, Wire.HEADER + h.payloadLen)).forEach { send(it) }; continue }
                if (h.type == Wire.T_PING) { send(pk.simple(Wire.T_PONG, buf.copyOfRange(Wire.HEADER, Wire.HEADER + 8))); continue }
                listener.onPacket(h.type, buf.copyOfRange(Wire.HEADER, Wire.HEADER + h.payloadLen))
            }
            if (running) { listener.onLinkState(false, "Link silent — reconnecting…"); packetizer = null }
        }
    }
    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}
}
