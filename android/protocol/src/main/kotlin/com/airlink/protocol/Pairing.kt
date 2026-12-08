package com.airlink.protocol

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom

/** Contents of the QR code: airlink://pair?v=1&h=<ip>&p=<port>&s=<hex8>&t=<hex32>&e=<epochSec> */
data class PairingPayload(val host: String, val port: Int, val session: Int, val token: ByteArray, val expiresEpochSec: Long) {
    fun toUri(): String = "airlink://pair?v=1&h=${URLEncoder.encode(host, "UTF-8")}&p=$port&s=${"%08x".format(session)}&t=${token.toHex()}&e=$expiresEpochSec"
    fun isExpired(nowEpochSec: Long) = nowEpochSec > expiresEpochSec

    companion object {
        fun parse(uri: String): PairingPayload? = try {
            val u = uri.trim()
            if (!u.startsWith("airlink://pair?")) null else {
                val q = u.substringAfter('?').split('&').associate { val i = it.indexOf('='); it.substring(0, i) to URLDecoder.decode(it.substring(i + 1), "UTF-8") }
                if (q["v"] != "1") null else {
                    val token = q.getValue("t").hexToBytes()
                    if (token.size != 16) null else PairingPayload(q.getValue("h"), q.getValue("p").toInt(), q.getValue("s").toLong(16).toInt(), token, q.getValue("e").toLong())
                }
            }
        } catch (e: Exception) { null }

        fun newToken(): ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }
    }
}
