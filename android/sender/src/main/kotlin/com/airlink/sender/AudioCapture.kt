package com.airlink.sender

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log

/**
 * Internal audio via AudioPlaybackCapture (Android 10+) plus optional microphone, mixed to 48 kHz stereo PCM16 in 5 ms chunks (960 bytes).
 * Apps/streams that opt out of capture (allowAudioPlaybackCapture=false, DRM/protected content) simply produce silence — that is Android policy and is not bypassed.
 */
class AudioCapture(private val projection: MediaProjection, private val onChunk: (pcm: ByteArray, ptsUs: Long) -> Unit) {
    @Volatile var muted = false
    @Volatile var micEnabled = false
    @Volatile var systemGain = 1.0f
    @Volatile var micGain = 1.0f
    @Volatile var peak = 0                    // last chunk peak (for UI meter)
    @Volatile private var running = false
    private var sys: AudioRecord? = null; private var mic: AudioRecord? = null
    private val micQueue = java.util.ArrayDeque<Short>()
    private val threads = ArrayList<Thread>()
    var systemAvailable = false; private set

    @SuppressLint("MissingPermission")
    fun start(allowMic: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(projection).addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            sys = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min, CHUNK * 8)).setAudioPlaybackCaptureConfig(cfg).build()
            systemAvailable = sys?.state == AudioRecord.STATE_INITIALIZED
        } catch (e: Exception) { Log.w(TAG, "playback capture unavailable", e); systemAvailable = false }
        if (allowMic) try {
            val mf = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            mic = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION).setAudioFormat(mf).setBufferSizeInBytes(maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 4096)).build()
        } catch (e: Exception) { Log.w(TAG, "mic unavailable", e) }
        if (!systemAvailable && mic == null) return false
        running = true
        sys?.takeIf { systemAvailable }?.startRecording(); mic?.startRecording()
        threads.add(Thread({ mixLoop() }, "airlink-audio").also { it.priority = Thread.MAX_PRIORITY; it.start() })
        if (mic != null) threads.add(Thread({ micLoop() }, "airlink-mic").also { it.start() })
        return true
    }

    private fun micLoop() {
        val m = mic ?: return; val s = ShortArray(240)
        while (running) { val n = m.read(s, 0, s.size); if (n <= 0) continue; if (!micEnabled) continue
            synchronized(micQueue) { for (i in 0 until n) micQueue.add(s[i]); while (micQueue.size > 4800) micQueue.poll() } }
    }

    private fun mixLoop() {
        val sysBuf = ShortArray(CHUNK / 2); val out = ByteArray(CHUNK); val r = sys
        while (running) {
            if (systemAvailable && r != null) { var got = 0; while (got < sysBuf.size && running) { val n = r.read(sysBuf, got, sysBuf.size - got); if (n < 0) return; got += n } }
            else { java.util.Arrays.fill(sysBuf, 0); Thread.sleep(5) }
            val pts = System.nanoTime() / 1000 - 5_000
            val gMute = if (muted) 0f else systemGain; var pk = 0
            for (i in 0 until sysBuf.size step 2) {
                var l = sysBuf[i] * gMute; var rr = sysBuf[i + 1] * gMute
                if (micEnabled) { val ms = synchronized(micQueue) { micQueue.poll() }; if (ms != null) { val v = ms * micGain; l += v; rr += v } }
                val li = l.toInt().coerceIn(-32768, 32767); val ri = rr.toInt().coerceIn(-32768, 32767)
                out[i * 2] = li.toByte(); out[i * 2 + 1] = (li shr 8).toByte(); out[i * 2 + 2] = ri.toByte(); out[i * 2 + 3] = (ri shr 8).toByte()
                pk = maxOf(pk, Math.abs(li), Math.abs(ri))
            }
            peak = pk; onChunk(out, pts)
        }
    }

    fun stop() {
        running = false; threads.forEach { try { it.join(300) } catch (_: Exception) {} }; threads.clear()
        try { sys?.stop() } catch (_: Exception) {}; try { sys?.release() } catch (_: Exception) {}
        try { mic?.stop() } catch (_: Exception) {}; try { mic?.release() } catch (_: Exception) {}; sys = null; mic = null
    }
    companion object { const val RATE = 48000; const val CHUNK = 960; private const val TAG = "AirLink/Audio" }
}
