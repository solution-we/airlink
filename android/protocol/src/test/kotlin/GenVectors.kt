import com.airlink.protocol.*

/** Generates protocol-vectors/vectors.txt (reference bytes from the Kotlin implementation, checked by the C# tests). */
fun main() {
    val key = ByteArray(32) { it.toByte() }
    val payload = ByteArray(64) { (it * 3).toByte() }
    val pkt = Packets.build(key, Header(Wire.T_VIDEO, Wire.F_KEY, 0, 0x1234abcd, 77, 9, 2, 5, 123456789L, 64), payload)
    val token = ByteArray(16) { it.toByte() }; val sn = ByteArray(8) { (it + 1).toByte() }; val rn = ByteArray(8) { (0xA1 + it).toByte() }
    println("key=${key.toHex()}")
    println("payload=${payload.toHex()}")
    println("video_packet=${pkt.toHex()}")
    println("token=${token.toHex()}")
    println("sender_nonce=${sn.toHex()}")
    println("relay_nonce=${rn.toHex()}")
    println("token_key=${Crypto.tokenKey(token).toHex()}")
    println("session_key=${Crypto.sessionKey(token, 0x0badf00d, sn, rn).toHex()}")
    println("config=${StreamConfig(7, Wire.CODEC_HEVC, 1, 2400, 1080, 120, 60000, 48000, 2, true).encode().toHex()}")
    println("feedback=${Feedback(12, 3400, 25000, 18000, 3, 42).encode().toHex()}")
    println("pairing_uri=${PairingPayload("192.168.43.17", 48100, 0x0badf00d, token, 2_000_000_000L).toUri()}")
}
