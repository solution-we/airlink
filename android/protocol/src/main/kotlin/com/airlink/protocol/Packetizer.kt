package com.airlink.protocol

import java.util.concurrent.atomic.AtomicInteger

/** Ring cache of recently sent video packets so NACKs can be answered without re-encoding. */
class RetransmitCache(private val capacity: Int = 4096) {
    private val keys = LongArray(capacity) { -1 }
    private val data = arrayOfNulls<ByteArray>(capacity)
    private fun k(frame: Int, frag: Int) = (frame.toLong() shl 16) or frag.toLong()
    @Synchronized fun put(frame: Int, frag: Int, pkt: ByteArray) { val key = k(frame, frag); val i = ((frame.toLong() * 131 + frag) and 0x7fffffff).toInt() % capacity; keys[i] = key; data[i] = pkt }
    @Synchronized fun get(frame: Int, frag: Int): ByteArray? { val key = k(frame, frag); val i = ((frame.toLong() * 131 + frag) and 0x7fffffff).toInt() % capacity; return if (keys[i] == key) data[i] else null }
}

/** Splits encoded frames / PCM chunks into authenticated datagrams. Thread-safe per instance. */
class Packetizer(private val session: Int, private val key: ByteArray) {
    private val videoSeq = AtomicInteger(); private val audioSeq = AtomicInteger(); private val ctlSeq = AtomicInteger()
    private var frameCounter = 0
    val cache = RetransmitCache()

    @Synchronized fun video(frame: ByteArray, off: Int, len: Int, keyFrame: Boolean, ptsUs: Long, send: (ByteArray) -> Unit): Int {
        val frameId = frameCounter++
        val count = maxOf(1, (len + Wire.MAX_PAYLOAD - 1) / Wire.MAX_PAYLOAD)
        require(count <= 0xFFFF)
        for (i in 0 until count) {
            val o = off + i * Wire.MAX_PAYLOAD
            val n = minOf(Wire.MAX_PAYLOAD, off + len - o)
            val h = Header(Wire.T_VIDEO, if (keyFrame) Wire.F_KEY else 0, 0, session, videoSeq.getAndIncrement(), frameId, i, count, ptsUs, n)
            val pkt = Packets.build(key, h, frame, o, n)
            cache.put(frameId, i, pkt)
            send(pkt)
        }
        return frameId
    }

    fun audio(pcm: ByteArray, off: Int, len: Int, ptsUs: Long): ByteArray =
        Packets.build(key, Header(Wire.T_AUDIO, 0, 0, session, audioSeq.getAndIncrement(), 0, 0, 1, ptsUs, len), pcm, off, len)

    fun config(cfg: StreamConfig): ByteArray =
        Packets.build(key, Header(Wire.T_CONFIG, 0, 0, session, ctlSeq.getAndIncrement(), 0, 0, 1, 0, 20), cfg.encode())

    fun simple(type: Int, payload: ByteArray, ptsUs: Long = 0): ByteArray =
        Packets.build(key, Header(type, 0, 0, session, ctlSeq.getAndIncrement(), 0, 0, 1, ptsUs, payload.size), payload)

    /** NACK payload: repeated (frameId u32, fragIdx u16). Returns packets to resend (identical bytes). */
    fun resolveNack(payload: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(); var i = 0
        while (i + 6 <= payload.size) {
            val f = ((payload[i].toInt() and 0xFF) shl 24) or ((payload[i + 1].toInt() and 0xFF) shl 16) or ((payload[i + 2].toInt() and 0xFF) shl 8) or (payload[i + 3].toInt() and 0xFF)
            val g = ((payload[i + 4].toInt() and 0xFF) shl 8) or (payload[i + 5].toInt() and 0xFF)
            cache.get(f, g)?.let { out.add(it) }   // byte-identical resend: MAC stays valid, receiver de-duplicates
            i += 6
        }
        return out
    }
}
