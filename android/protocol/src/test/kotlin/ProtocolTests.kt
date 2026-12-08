import com.airlink.protocol.*
import java.net.*
import java.io.*
import kotlin.system.exitProcess

var passed = 0; var failed = 0
fun check(name: String, body: () -> Unit) {
    try { body(); passed++; println("PASS  $name") } catch (e: Throwable) { failed++; println("FAIL  $name: $e"); e.printStackTrace(System.out) }
}
fun eq(a: Any?, b: Any?, m: String = "") { if (a != b) throw AssertionError("expected <$b> got <$a> $m") }
fun ok(c: Boolean, m: String = "assert") { if (!c) throw AssertionError(m) }

fun main(args: Array<String>) {
    val key = ByteArray(32) { it.toByte() }
    check("header round trip + MAC verifies") {
        val payload = ByteArray(100) { (it * 3).toByte() }
        val pkt = Packets.build(key, Header(Wire.T_VIDEO, Wire.F_KEY, 0, 0x1234abcd, 77, 9, 2, 5, 123456789L, 100), payload)
        val h = Packets.parse(pkt, pkt.size)!!
        eq(h.type, Wire.T_VIDEO); eq(h.flags, Wire.F_KEY); eq(h.session, 0x1234abcd); eq(h.seq, 77); eq(h.frameId, 9)
        eq(h.fragIdx, 2); eq(h.fragCount, 5); eq(h.ptsUs, 123456789L); eq(h.payloadLen, 100)
        ok(Packets.verify(key, pkt, pkt.size)); ok(!Packets.verify(ByteArray(32), pkt, pkt.size))
    }
    check("tampered payload/header rejected") {
        val pkt = Packets.build(key, Header(Wire.T_AUDIO, 0, 0, 1, 1, 0, 0, 1, 5, 10), ByteArray(10))
        for (i in listOf(5, 20, 33, pkt.size - 1)) { val c = pkt.copyOf(); c[i] = (c[i].toInt() xor 1).toByte(); ok(!Packets.verify(key, c, c.size), "byte $i") }
    }
    check("malformed packets rejected by parser") {
        ok(Packets.parse(ByteArray(10), 10) == null)
        val pkt = Packets.build(key, Header(Wire.T_VIDEO, 0, 0, 1, 1, 0, 0, 1, 0, 4), ByteArray(4))
        val bad = pkt.copyOf(); bad[0] = 0; ok(Packets.parse(bad, bad.size) == null)
        ok(Packets.parse(pkt, pkt.size - 1) == null)
        val badType = pkt.copyOf(); badType[1] = 99; ok(Packets.parse(badType, badType.size) == null)
    }
    check("StreamConfig / Feedback encode-decode") {
        val c = StreamConfig(7, Wire.CODEC_HEVC, 1, 2400, 1080, 120, 60000, 48000, 2, true)
        eq(StreamConfig.decode(c.encode()), c)
        val f = Feedback(12, 3400, 25000, 18000, 3, 42); eq(Feedback.decode(f.encode()), f)
    }
    check("packetizer fragments, reassembles, NACK resolves from cache") {
        val p = Packetizer(5, key); val frame = ByteArray(5000) { (it % 251).toByte() }
        val sent = ArrayList<ByteArray>(); p.video(frame, 0, frame.size, true, 1000) { sent.add(it) }
        eq(sent.size, 5)
        val out = ByteArrayOutputStream()
        sent.forEach { val h = Packets.parse(it, it.size)!!; ok(Packets.verify(key, it, it.size)); out.write(it, Wire.HEADER, h.payloadLen) }
        ok(out.toByteArray().contentEquals(frame))
        val nack = java.nio.ByteBuffer.allocate(12).putInt(0).putShort(3).putInt(0).putShort(99).array()
        val re = p.resolveNack(nack); eq(re.size, 1)
        val rh = Packets.parse(re[0], re[0].size)!!; eq(rh.fragIdx, 3); ok(re[0].contentEquals(sent[3])); ok(Packets.verify(key, re[0], re[0].size))
    }
    check("pairing URI round trip, expiry, malformed") {
        val tok = PairingPayload.newToken(); val pp = PairingPayload("192.168.43.17", 48100, 0x0badf00d, tok, 2_000_000_000L)
        val back = PairingPayload.parse(pp.toUri())!!
        eq(back.host, pp.host); eq(back.port, 48100); eq(back.session, 0x0badf00d); ok(back.token.contentEquals(tok)); ok(!back.isExpired(1_999_999_999L)); ok(back.isExpired(2_000_000_001L))
        ok(PairingPayload.parse("http://x") == null); ok(PairingPayload.parse("airlink://pair?v=2&h=a&p=1&s=00&t=00&e=1") == null)
        ok(PairingPayload.parse("airlink://pair?v=1&h=a&p=1&s=0000000a&t=0011&e=1") == null)
    }
    check("net discovery classifies hotspot client + USB tether") {
        val p = NetDiscovery.plan(listOf("rmnet_data0" to listOf("10.1.2.3"), "wlan0" to listOf("192.168.43.17"), "rndis0" to listOf("192.168.42.129"), "dummy0" to listOf("169.254.1.1")))
        eq(p.wifiIp, "192.168.43.17"); eq(p.usbIp, "192.168.42.129"); ok(p.ready)
        ok(!NetDiscovery.plan(listOf("wlan0" to listOf("192.168.43.17"))).ready)
        eq(NetDiscovery.plan(listOf("ncm0" to listOf("10.0.0.1"), "wlan0" to listOf("172.20.10.4"))).usbIp, "10.0.0.1")
    }
    check("adaptive controller tracks a varying link") {
        val ladder = listOf(Profile(2400, 1080, 120, 2), Profile(2400, 1080, 60, 2), Profile(1920, 1080, 60, 2), Profile(1280, 720, 60, 2), Profile(1280, 720, 30, 1))
        val c = AdaptiveController(ladder, AdaptiveConfig(startBitrateKbps = 8000))
        var cap = 30000; val log = ArrayList<Int>(); var changes = 0
        for (t in 0 until 600) {
            cap = when { t < 200 -> 30000; t < 320 -> 6000; else -> 30000 }
            val b = c.bitrateKbps
            val loss = if (b > cap) ((b - cap) * 1000L / b).toInt() else 0
            val rtt = if (b > cap) 120_000L else 20_000L
            val d = c.onFeedback(Feedback(loss, 2000, minOf(b, cap).toLong(), rtt, 0, 20)); if (d.profileChanged) changes++
            log.add(c.bitrateKbps)
        }
        val avg = { r: IntRange -> log.slice(r).average() }
        println("   adaptive: phase1 avg=${avg(150..199).toInt()} phase2 avg=${avg(280..319).toInt()} phase3 end=${avg(560..599).toInt()} profile=${c.profile} changes=$changes")
        ok(avg(150..199) >= 30000 * 0.55, "uses most of 30 Mbps link"); ok(avg(150..199) <= 30000 * 1.15, "doesn't sit above capacity")
        ok(avg(280..319) <= 6000 * 1.2, "backs off to 6 Mbps link"); ok(avg(280..319) >= 6000 * 0.4, "doesn't collapse")
        ok(avg(560..599) >= 30000 * 0.5, "recovers after link returns"); ok(changes <= 12, "profile doesn't thrash")
    }
    check("adaptive controller thermal clamp") {
        val c = AdaptiveController(listOf(Profile(1920, 1080, 60, 1), Profile(1280, 720, 60, 1), Profile(1280, 720, 30, 1), Profile(854, 480, 30, 1)), AdaptiveConfig(startBitrateKbps = 20000))
        var d = c.onFeedback(Feedback(0, 0, 0, 20000, 0, 0), thermalStatus = 4)
        ok(d.bitrateKbps <= 120000 * 0.5); ok(d.profile != Profile(1920, 1080, 60, 1), "thermal should step profile down")
    }
    relayTests()
    println("\n$passed passed, $failed failed"); exitProcess(if (failed == 0) 0 else 1)
}

fun relayTests() {
    val wifi = "127.0.0.1"; val usb = "127.0.0.2"; val dp = 49100; val fp = 49101; val cp = 49099
    val relay = RelayEngine(wifi, usb, dp, fp, cp, testDropPermille = 0); relay.start()
    val token = PairingPayload.newToken(); val sid = 0x5151; val tkey = Crypto.tokenKey(token)
    val pcUdp = DatagramSocket(InetSocketAddress(wifi, 0)).apply { soTimeout = 1500 }
    val ctl = Socket(usb, cp); val cw = PrintWriter(ctl.getOutputStream(), true); val cr = BufferedReader(InputStreamReader(ctl.getInputStream())); ctl.soTimeout = 2000
    val events = ArrayList<String>()
    fun readUntil(prefix: String): String { while (true) { val l = cr.readLine() ?: error("closed"); if (l.startsWith("STATS")) continue; if (l.startsWith(prefix)) return l; events.add(l) } }
    check("relay: OPEN returns hotspot-side address") {
        cw.println("OPEN session=${"%08x".format(sid)} token=${token.toHex()} ttl=60 udp=${pcUdp.localPort}")
        val r = readUntil("OK"); ok(r.contains("hotspot=$wifi") && r.contains("port=$dp"), r)
    }
    val snd = DatagramSocket(InetSocketAddress(wifi, 0)).apply { soTimeout = 1500 }
    val relayAddr = InetSocketAddress(wifi, dp)
    fun recv(s: DatagramSocket): ByteArray? = try { val b = ByteArray(2000); val p = DatagramPacket(b, b.size); s.receive(p); b.copyOf(p.length) } catch (e: SocketTimeoutException) { null }
    val sn = ByteArray(8) { (it + 1).toByte() }
    var skey: ByteArray? = null
    check("relay: wrong-token HELLO ignored") {
        val bad = Packets.build(Crypto.tokenKey(ByteArray(16)), Header(Wire.T_HELLO, 0, 0, sid, 0, 0, 0, 1, 0, 8), sn)
        snd.send(DatagramPacket(bad, bad.size, relayAddr)); ok(recv(snd) == null)
    }
    check("relay: valid HELLO -> ACK, key derived on both ends, PC notified") {
        val hello = Packets.build(tkey, Header(Wire.T_HELLO, 0, 0, sid, 0, 0, 0, 1, 0, 8), sn)
        snd.send(DatagramPacket(hello, hello.size, relayAddr))
        val ack = recv(snd)!!; ok(Packets.verify(tkey, ack, ack.size)); val rn = ack.copyOfRange(Wire.HEADER, Wire.HEADER + 8)
        skey = Crypto.sessionKey(token, sid, sn, rn)
        val ev = readUntil("ESTABLISHED"); ok(ev.contains("sn=${sn.toHex()}") && ev.contains("rn=${rn.toHex()}"), ev)
    }
    check("relay: replayed HELLO (same nonce, other source) rejected") {
        val other = DatagramSocket(InetSocketAddress(wifi, 0)).apply { soTimeout = 600 }
        val hello = Packets.build(tkey, Header(Wire.T_HELLO, 0, 0, sid, 0, 0, 0, 1, 0, 8), sn)
        other.send(DatagramPacket(hello, hello.size, relayAddr)); ok(recv(other) == null); other.close()
    }
    check("relay: forwards authenticated video unchanged (no transcoding)") {
        val pk = Packetizer(sid, skey!!); val frame = ByteArray(3000) { (it * 7).toByte() }; val sent = ArrayList<ByteArray>()
        pk.video(frame, 0, frame.size, true, 42) { sent.add(it); snd.send(DatagramPacket(it, it.size, relayAddr)) }
        for (s in sent) { val g = recv(pcUdp) ?: throw AssertionError("not forwarded"); ok(g.contentEquals(s), "bytes differ") }
    }
    check("relay: drops forged/unauthenticated packets") {
        val forged = Packets.build(ByteArray(32), Header(Wire.T_VIDEO, 0, 0, sid, 99, 5, 0, 1, 0, 4), ByteArray(4))
        snd.send(DatagramPacket(forged, forged.size, relayAddr))
        val intruder = DatagramSocket(InetSocketAddress(wifi, 0)); val good = Packets.build(skey!!, Header(Wire.T_VIDEO, 0, 0, sid, 100, 6, 0, 1, 0, 4), ByteArray(4))
        intruder.send(DatagramPacket(good, good.size, relayAddr)); intruder.close()
        ok(recv(pcUdp) == null, "forged or wrong-source packet leaked through")
        ok(relay.stats.dropMac.get() >= 1 && relay.stats.dropUnauth.get() >= 1)
    }
    check("relay: feedback path PC -> sender") {
        val pk = Packetizer(sid, skey!!); val fb = pk.simple(Wire.T_FEEDBACK, Feedback(5, 1, 2, 3, 4, 5).encode())
        pcUdp.send(DatagramPacket(fb, fb.size, InetSocketAddress(usb, fp)))
        val g = recv(snd)!!; ok(g.contentEquals(fb))
        val bogus = Packets.build(ByteArray(32), Header(Wire.T_FEEDBACK, 0, 0, sid, 1, 0, 0, 1, 0, 20), ByteArray(20))
        pcUdp.send(DatagramPacket(bogus, bogus.size, InetSocketAddress(usb, fp))); ok(recv(snd) == null)
    }
    check("relay: sender reconnect with fresh nonce re-keys session") {
        val sn2 = ByteArray(8) { (it + 50).toByte() }
        val snd2 = DatagramSocket(InetSocketAddress(wifi, 0)).apply { soTimeout = 1500 }
        val hello = Packets.build(tkey, Header(Wire.T_HELLO, 0, 0, sid, 0, 0, 0, 1, 0, 8), sn2)
        snd2.send(DatagramPacket(hello, hello.size, relayAddr)); val ack = recv(snd2)!!
        val k2 = Crypto.sessionKey(token, sid, sn2, ack.copyOfRange(Wire.HEADER, Wire.HEADER + 8)); readUntil("ESTABLISHED")
        val pkt = Packets.build(k2, Header(Wire.T_VIDEO, 0, 0, sid, 1, 1, 0, 1, 0, 3), ByteArray(3)); snd2.send(DatagramPacket(pkt, pkt.size, relayAddr))
        ok(recv(pcUdp)!!.contentEquals(pkt)); snd2.close()
    }
    check("relay: PC control reconnect resumes session without new pairing") {
        ctl.close(); Thread.sleep(100)
        val c2 = Socket(usb, cp); val w2 = PrintWriter(c2.getOutputStream(), true); val r2 = BufferedReader(InputStreamReader(c2.getInputStream())); c2.soTimeout = 2000
        w2.println("OPEN session=${"%08x".format(sid)} token=${token.toHex()} ttl=60 udp=${pcUdp.localPort}")
        var l = r2.readLine(); while (l.startsWith("STATS")) l = r2.readLine(); ok(l.startsWith("OK")); c2.close()
    }
    check("relay: malformed OPEN rejected") {
        val c3 = Socket(usb, cp); val w3 = PrintWriter(c3.getOutputStream(), true); val r3 = BufferedReader(InputStreamReader(c3.getInputStream())); c3.soTimeout = 2000
        w3.println("OPEN session=zz token=00"); var l = r3.readLine(); while (l.startsWith("STATS")) l = r3.readLine(); ok(l.startsWith("ERR")); c3.close()
    }
    relay.stop(); snd.close(); pcUdp.close()
    // pairing expiry uses an injectable clock
    check("relay: pairing window expires") {
        var t = 1_000_000L
        val r2 = RelayEngine(wifi, usb, 49110, 49111, 49109, now = { t }); r2.start()
        val ev = java.util.concurrent.LinkedBlockingQueue<String>(); r2.onEvent = { ev.add(it) }
        val c = Socket(usb, 49109); val w = PrintWriter(c.getOutputStream(), true); val r = BufferedReader(InputStreamReader(c.getInputStream()))
        val tk = PairingPayload.newToken(); w.println("OPEN session=00000042 token=${tk.toHex()} ttl=30 udp=50000"); r.readLine()
        t += 31_000
        val s = DatagramSocket(InetSocketAddress(wifi, 0)).apply { soTimeout = 800 }
        val hello = Packets.build(Crypto.tokenKey(tk), Header(Wire.T_HELLO, 0, 0, 0x42, 0, 0, 0, 1, 0, 8), ByteArray(8) { 9 })
        s.send(DatagramPacket(hello, hello.size, InetSocketAddress(wifi, 49110)))
        ok(recv(s) == null, "expired token must not be accepted"); ok(ev.poll(1, java.util.concurrent.TimeUnit.SECONDS) == "EXPIRED")
        s.close(); c.close(); r2.stop()
    }
}
