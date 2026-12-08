package com.airlink.protocol

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** AirLink wire format v1. See docs/PROTOCOL.md. All integers big-endian. */
object Wire {
    const val MAGIC = 0xA7
    const val HEADER = 32
    const val MAC = 8
    const val MAX_PAYLOAD = 1200
    const val MAX_PACKET = HEADER + MAX_PAYLOAD + MAC

    const val T_VIDEO = 1
    const val T_AUDIO = 2
    const val T_CONFIG = 3
    const val T_HELLO = 4
    const val T_HELLO_ACK = 5
    const val T_FEEDBACK = 6
    const val T_NACK = 7
    const val T_CONTROL = 8
    const val T_PING = 9
    const val T_PONG = 10
    const val T_BYE = 11

    const val F_KEY = 1

    const val CMD_KEYFRAME = 1
    const val CMD_SET_MODE = 2
    const val CMD_MUTE = 3
    const val CMD_MIC = 4

    const val CODEC_H264 = 1
    const val CODEC_HEVC = 2
    const val CODEC_AV1 = 3

    const val DEFAULT_CONTROL_PORT = 48099
    const val DEFAULT_DATA_PORT = 48100
    const val DEFAULT_FEEDBACK_PORT = 48101
}

class Header(
    var type: Int = 0, var flags: Int = 0, var aux: Int = 0, var session: Int = 0,
    var seq: Int = 0, var frameId: Int = 0, var fragIdx: Int = 0, var fragCount: Int = 1,
    var ptsUs: Long = 0, var payloadLen: Int = 0
)

object Crypto {
    private val macs = ThreadLocal<Mac>()
    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256"); m.init(SecretKeySpec(key, "HmacSHA256"))
        for (p in parts) m.update(p)
        return m.doFinal()
    }
    fun tokenKey(token: ByteArray): ByteArray = hmac(token, "airlink/hello/v1".toByteArray())
    fun sessionKey(token: ByteArray, session: Int, senderNonce: ByteArray, relayNonce: ByteArray): ByteArray =
        hmac(token, "airlink/session/v1".toByteArray(), ByteBuffer.allocate(4).putInt(session).array(), senderNonce, relayNonce)

    /** HMAC over buf[0 until len], truncated to 8 bytes, written to out. */
    fun mac8(key: ByteArray, buf: ByteArray, len: Int, out: ByteArray) {
        var m = macs.get()
        if (m == null) { m = Mac.getInstance("HmacSHA256"); macs.set(m) }
        m!!.init(SecretKeySpec(key, "HmacSHA256"))
        m.update(buf, 0, len)
        System.arraycopy(m.doFinal(), 0, out, 0, Wire.MAC)
    }
    fun equalsCT(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)
}

object Packets {
    /** Build a complete datagram: header + payload + MAC. */
    fun build(key: ByteArray, h: Header, payload: ByteArray, off: Int = 0, len: Int = payload.size): ByteArray {
        require(len <= Wire.MAX_PAYLOAD) { "payload too large" }
        val total = Wire.HEADER + len + Wire.MAC
        val buf = ByteArray(total)
        val b = ByteBuffer.wrap(buf)
        b.put(Wire.MAGIC.toByte()).put(h.type.toByte()).put(h.flags.toByte()).put(h.aux.toByte())
        b.putInt(h.session).putInt(h.seq).putInt(h.frameId)
        b.putShort(h.fragIdx.toShort()).putShort(h.fragCount.toShort())
        b.putLong(h.ptsUs).putShort(len.toShort()).putShort(0)
        System.arraycopy(payload, off, buf, Wire.HEADER, len)
        val mac = ByteArray(Wire.MAC)
        Crypto.mac8(key, buf, Wire.HEADER + len, mac)
        System.arraycopy(mac, 0, buf, Wire.HEADER + len, Wire.MAC)
        return buf
    }

    /** Parse and structurally validate a header (no MAC check). Returns null if malformed. */
    fun parse(buf: ByteArray, len: Int): Header? {
        if (len < Wire.HEADER + Wire.MAC) return null
        if ((buf[0].toInt() and 0xFF) != Wire.MAGIC) return null
        val b = ByteBuffer.wrap(buf, 0, len)
        val h = Header()
        b.get(); h.type = b.get().toInt() and 0xFF; h.flags = b.get().toInt() and 0xFF; h.aux = b.get().toInt() and 0xFF
        h.session = b.getInt(); h.seq = b.getInt(); h.frameId = b.getInt()
        h.fragIdx = b.getShort().toInt() and 0xFFFF; h.fragCount = b.getShort().toInt() and 0xFFFF
        h.ptsUs = b.getLong(); h.payloadLen = b.getShort().toInt() and 0xFFFF
        if (h.payloadLen > Wire.MAX_PAYLOAD || Wire.HEADER + h.payloadLen + Wire.MAC != len) return null
        if (h.type < Wire.T_VIDEO || h.type > Wire.T_BYE) return null
        return h
    }

    fun verify(key: ByteArray, buf: ByteArray, len: Int): Boolean {
        val body = len - Wire.MAC
        if (body < Wire.HEADER) return false
        val exp = ByteArray(Wire.MAC); Crypto.mac8(key, buf, body, exp)
        return MessageDigest.isEqual(exp, buf.copyOfRange(body, len))
    }
}

/** Stream configuration announced by the sender (T_CONFIG payload, 20 bytes). */
data class StreamConfig(
    val configId: Int, val codec: Int, val rotationQuarter: Int,
    val width: Int, val height: Int, val fps: Int, val bitrateKbps: Int,
    val audioSampleRate: Int, val audioChannels: Int, val audioPresent: Boolean
) {
    fun encode(): ByteArray = ByteBuffer.allocate(20).putShort(configId.toShort()).put(codec.toByte())
        .put(rotationQuarter.toByte()).putShort(width.toShort()).putShort(height.toShort()).putShort(fps.toShort())
        .putInt(bitrateKbps).putInt(audioSampleRate).put(audioChannels.toByte()).put(if (audioPresent) 1 else 0).array()

    companion object {
        fun decode(p: ByteArray): StreamConfig? {
            if (p.size < 20) return null
            val b = ByteBuffer.wrap(p)
            return StreamConfig(b.getShort().toInt() and 0xFFFF, b.get().toInt() and 0xFF, b.get().toInt() and 0xFF,
                b.getShort().toInt() and 0xFFFF, b.getShort().toInt() and 0xFFFF, b.getShort().toInt() and 0xFFFF,
                b.getInt(), b.getInt(), b.get().toInt() and 0xFF, (b.get().toInt() and 1) == 1)
        }
    }
}

/** Receiver -> sender statistics (T_FEEDBACK payload, 20 bytes). */
data class Feedback(
    val lossPermille: Int, val jitterUs: Long, val rxKbps: Long, val rttUs: Long,
    val framesDropped: Int, val decodeMsX10: Int
) {
    fun encode(): ByteArray = ByteBuffer.allocate(20).putShort(lossPermille.toShort()).putInt(jitterUs.toInt())
        .putInt(rxKbps.toInt()).putInt(rttUs.toInt()).putShort(framesDropped.coerceAtMost(65535).toShort())
        .putShort(decodeMsX10.coerceAtMost(65535).toShort()).putShort(0).array()

    companion object {
        fun decode(p: ByteArray): Feedback? {
            if (p.size < 20) return null
            val b = ByteBuffer.wrap(p)
            return Feedback(b.getShort().toInt() and 0xFFFF, b.getInt().toLong() and 0xFFFFFFFFL,
                b.getInt().toLong() and 0xFFFFFFFFL, b.getInt().toLong() and 0xFFFFFFFFL,
                b.getShort().toInt() and 0xFFFF, b.getShort().toInt() and 0xFFFF)
        }
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "odd hex" }
    return ByteArray(length / 2) { ((Character.digit(this[it * 2], 16) shl 4) or Character.digit(this[it * 2 + 1], 16)).toByte() }
}
