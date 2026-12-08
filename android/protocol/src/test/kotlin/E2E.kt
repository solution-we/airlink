import com.airlink.protocol.*
import java.io.File
import java.net.*
import java.nio.ByteBuffer
import kotlin.system.exitProcess

/** Synthetic frame content shared with the C# E2E checker: deterministic and verifiable. */
fun frameSize(id: Int, key: Boolean) = if (key) 30000 else 2000 + (id % 7) * 1500
fun frameBytes(id: Int, n: Int) = ByteArray(n) { ((id * 31 + it * 7 + (it shr 8)) and 0xFF).toByte() }

/** modes: relay <wifi> <usb> <data> <fb> <ctl> <dropPermille>   |   sender <uriFile> <frames> <fps> */
fun main(a: Array<String>) {
    when (a[0]) {
        "relay" -> {
            val r = RelayEngine(a[1], a[2], a[3].toInt(), a[4].toInt(), a[5].toInt(), testDropPermille = a[6].toInt(), log = { System.err.println("[relay] $it") }); r.start()
            println("RELAY READY"); System.out.flush(); while (true) { Thread.sleep(500); if (System.`in`.available() < 0) break }
        }
        "sender" -> sender(File(a[1]), a[2].toInt(), a[3].toInt())
    }
}

fun sender(uriFile: File, frames: Int, fps: Int) {
    val t0 = System.currentTimeMillis(); while (!uriFile.exists() && System.currentTimeMillis() - t0 < 15000) Thread.sleep(50)
    val p = PairingPayload.parse(uriFile.readText()) ?: run { println("SENDER FAIL bad uri"); exitProcess(2) }
    require(!p.isExpired(System.currentTimeMillis() / 1000)) { "pairing expired" }
    val relay = InetSocketAddress(p.host, p.port); val sock = DatagramSocket().apply { soTimeout = 100 }
    val tkey = Crypto.tokenKey(p.token); val sn = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
    val hello = Packets.build(tkey, Header(Wire.T_HELLO, 0, 0, p.session, 0, 0, 0, 1, 0, 8), sn)
    var key: ByteArray? = null; val buf = ByteArray(2000)
    val hs = System.currentTimeMillis()
    while (key == null && System.currentTimeMillis() - hs < 10000) {
        sock.send(DatagramPacket(hello, hello.size, relay))
        try { val d = DatagramPacket(buf, buf.size); sock.receive(d); val h = Packets.parse(buf, d.length)
            if (h != null && h.type == Wire.T_HELLO_ACK && Packets.verify(tkey, buf, d.length)) key = Crypto.sessionKey(p.token, p.session, sn, buf.copyOfRange(Wire.HEADER, Wire.HEADER + 8))
        } catch (e: SocketTimeoutException) {}
    }
    if (key == null) { println("SENDER FAIL no HELLO_ACK"); exitProcess(3) }
    println("SENDER paired"); val pk = Packetizer(p.session, key)
    val cfg = StreamConfig(1, Wire.CODEC_H264, 0, 1920, 1080, fps, 20000, 48000, 2, true)
    var forceKey = false; var nacksServed = 0; var keyReqs = 0; var pings = 0; var lastFb: Feedback? = null
    fun send(b: ByteArray) = sock.send(DatagramPacket(b, b.size, relay))
    fun pump() {
        while (true) {
            val d = DatagramPacket(buf, buf.size)
            try { sock.soTimeout = 1; sock.receive(d) } catch (e: SocketTimeoutException) { return }
            val h = Packets.parse(buf, d.length) ?: continue; if (!Packets.verify(key, buf, d.length)) continue
            val pl = buf.copyOfRange(Wire.HEADER, Wire.HEADER + h.payloadLen)
            when (h.type) {
                Wire.T_NACK -> pk.resolveNack(pl).forEach { send(it); nacksServed++ }
                Wire.T_PING -> { send(pk.simple(Wire.T_PONG, pl)); pings++ }
                Wire.T_CONTROL -> if (pl.isNotEmpty() && pl[0].toInt() == Wire.CMD_KEYFRAME) { forceKey = true; keyReqs++ }
                Wire.T_FEEDBACK -> lastFb = Feedback.decode(pl)
            }
        }
    }
    val frameNs = 1_000_000_000L / fps; val start = System.nanoTime(); var audioSent = 0L; var nextAudio = start
    for (i in 0 until frames) {
        val due = start + i * frameNs
        while (System.nanoTime() < due) { // audio chunks + control pump while waiting
            if (System.nanoTime() >= nextAudio) { send(pk.audio(ByteArray(960) { (audioSent + it).toByte() }, 0, 960, (nextAudio - start) / 1000)); audioSent += 960; nextAudio += 5_000_000 }
            pump()
        }
        if (i % 30 == 0) send(pk.config(cfg))
        val isKey = i % 60 == 0 || forceKey; forceKey = false
        val data = frameBytes(i, frameSize(i, isKey))
        pk.video(data, 0, data.size, isKey, (System.nanoTime() - start) / 1000) { send(it) }
    }
    val end = System.nanoTime() + 700_000_000L; while (System.nanoTime() < end) pump()
    println("SENDER done frames=$frames audioBytes=$audioSent nacksServed=$nacksServed keyframeRequests=$keyReqs pings=$pings lastFeedback=$lastFb")
}
