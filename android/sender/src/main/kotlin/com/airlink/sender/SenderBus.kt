package com.airlink.sender

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SenderUi(
    val status: String = "Not connected", val connected: Boolean = false, val sharing: Boolean = false,
    val width: Int = 0, val height: Int = 0, val fps: Int = 0, val measuredFps: Int = 0, val bitrateKbps: Int = 0, val codec: String = "-",
    val rttMs: Double = 0.0, val lossPermille: Int = 0, val thermal: Int = 0, val audio: String = "Off", val audioPeak: Int = 0,
    val manual: Boolean = false, val muted: Boolean = false, val mic: Boolean = false, val caps: String = "", val log: List<String> = emptyList(),
    val ladder: List<String> = emptyList(), val codecs: List<String> = emptyList(), val lastReason: String = ""
)

/** In-process state + command bus between the foreground service and the UI. */
object SenderBus {
    private val _ui = MutableStateFlow(SenderUi()); val ui = _ui.asStateFlow()
    @Volatile var commandHandler: ((Cmd) -> Unit)? = null
    sealed class Cmd { object Stop : Cmd(); data class Manual(val on: Boolean, val longSide: Int = 0, val fps: Int = 0, val kbps: Int = 0, val codec: Int = 0) : Cmd(); data class Mute(val on: Boolean) : Cmd(); data class Mic(val on: Boolean) : Cmd(); object Keyframe : Cmd() }
    fun update(f: (SenderUi) -> SenderUi) { _ui.value = f(_ui.value) }
    fun log(m: String) = update { it.copy(log = (it.log + "${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())}  $m").takeLast(80)) }
    fun send(c: Cmd) { commandHandler?.invoke(c) }
    fun reset() { _ui.value = SenderUi() }
}
