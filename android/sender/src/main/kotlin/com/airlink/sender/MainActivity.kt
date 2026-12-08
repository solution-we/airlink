package com.airlink.sender

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airlink.protocol.PairingPayload
import com.airlink.protocol.Wire
import com.airlink.sender.ui.*

class MainActivity : ComponentActivity() {
    private var pendingUri: String? = null
    private var scanning by mutableStateOf(false)

    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uri = pendingUri
        if (r.resultCode == RESULT_OK && r.data != null && uri != null) {
            SenderBus.reset()
            startForegroundService(Intent(this, SenderService::class.java).putExtra(SenderService.EXTRA_URI, uri).putExtra(SenderService.EXTRA_CODE, r.resultCode).putExtra(SenderService.EXTRA_DATA, r.data))
        } else Toast.makeText(this, "Screen capture permission is required to mirror your screen", Toast.LENGTH_LONG).show()
    }
    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true || checkSelfPermission(Manifest.permission.CAMERA) == 0) scanning = true
        else Toast.makeText(this, "Camera permission is needed to scan the QR code", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AirLinkTheme { Surface(Modifier.fillMaxSize(), color = AL.bg) {
            val ui by SenderBus.ui.collectAsStateWithLifecycle()
            if (scanning) QrScanner(onResult = { text -> scanning = false; onScanned(text) }, onCancel = { scanning = false })
            else Home(ui, onScan = ::startScan)
        } } }
    }

    private fun startScan() {
        val need = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        perms.launch(need.toTypedArray())
    }

    private fun onScanned(text: String) {
        val p = PairingPayload.parse(text)
        when {
            p == null -> Toast.makeText(this, "That is not an AirLink QR code", Toast.LENGTH_LONG).show()
            p.isExpired(System.currentTimeMillis() / 1000) -> Toast.makeText(this, "This QR code has expired — restart pairing on the PC", Toast.LENGTH_LONG).show()
            else -> { pendingUri = text; projection.launch((getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent()) }
        }
    }
}

@Composable
private fun Home(ui: SenderUi, onScan: () -> Unit) {
    var showLog by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp).statusBarsPadding(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("AIRLINK", color = AL.neon, fontSize = 26.sp, fontWeight = FontWeight.Black, letterSpacing = 6.sp)
        Text("Sender", color = AL.dim, fontSize = 13.sp)
        Card {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusDot(when { ui.connected && ui.sharing -> AL.ok; ui.sharing -> AL.warn; else -> AL.dim })
                Text(if (ui.connected && ui.sharing) "Streaming" else if (ui.sharing) "Connecting…" else "Ready", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
            Text(ui.status, color = AL.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        }
        if (!ui.sharing) {
            NeonButton("Scan QR code", onClick = onScan)
            Text("Open AirLink Receiver on your PC, then scan the code. Phone B must be connected to this phone's hotspot and running AirLink Relay.", color = AL.dim, fontSize = 13.sp)
        } else {
            Card {
                Row(Modifier.fillMaxWidth()) {
                    Stat("Resolution", if (ui.width > 0) "${ui.width}×${ui.height}" else "–", Modifier.weight(1f))
                    Stat("FPS", "${ui.measuredFps} / ${ui.fps}", Modifier.weight(1f))
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth()) {
                    Stat("Bitrate", "%.1f Mbps".format(ui.bitrateKbps / 1000.0), Modifier.weight(1f)); Stat("Codec", ui.codec, Modifier.weight(1f))
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth()) {
                    Stat("RTT", "%.1f ms".format(ui.rttMs), Modifier.weight(1f)); Stat("Loss", "%.1f%%".format(ui.lossPermille / 10.0), Modifier.weight(1f))
                }
                if (ui.thermal >= 3) Text("Phone is hot (thermal level ${ui.thermal}) — quality reduced automatically", color = AL.warn, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
                if (ui.lastReason.isNotBlank() && !ui.manual) Text("Adaptive: ${ui.lastReason}", color = AL.dim, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
            }
            QualityCard(ui)
            Card {
                Text("Audio · ${ui.audio}", fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) { Text("Mute game audio", Modifier.weight(1f)); Switch(ui.muted, { SenderBus.send(SenderBus.Cmd.Mute(it)) }) }
                Row(verticalAlignment = Alignment.CenterVertically) { Text("Send microphone", Modifier.weight(1f)); Switch(ui.mic, { SenderBus.send(SenderBus.Cmd.Mic(it)) }) }
                LinearProgressIndicator(progress = { (ui.audioPeak / 32768f).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 6.dp), color = AL.neon, trackColor = AL.line)
                Text("Apps that block audio capture (and protected content) stay silent — Android policy, not bypassed.", color = AL.dim, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
            }
            NeonButton("Stop sharing", danger = true) { SenderBus.send(SenderBus.Cmd.Stop) }
        }
        TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Hide diagnostics" else "Diagnostics", color = AL.neon) }
        if (showLog) Card {
            if (ui.caps.isNotBlank()) Text(ui.caps, color = AL.dim, fontSize = 12.sp)
            ui.log.asReversed().forEach { Text(it, color = AL.dim, fontSize = 11.sp) }
        }
    }
}

@Composable
private fun QualityCard(ui: SenderUi) {
    val resList = ui.ladder.mapNotNull { Regex("(\\d+)x(\\d+)@(\\d+)").find(it)?.destructured }.map { (w, h, f) -> maxOf(w.toInt(), h.toInt()) to f.toInt() }
    val longs = resList.map { it.first }.distinct(); val fpss = resList.map { it.second }.distinct()
    var long by remember(ui.ladder) { mutableStateOf(longs.firstOrNull() ?: 0) }; var fps by remember(ui.ladder) { mutableStateOf(fpss.firstOrNull() ?: 0) }
    var kbps by remember { mutableStateOf(20000f) }; var codec by remember { mutableStateOf(0) }
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Quality", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            FilterChip(!ui.manual, { SenderBus.send(SenderBus.Cmd.Manual(false)) }, { Text("Adaptive Maximum") })
            Spacer(Modifier.width(8.dp))
            FilterChip(ui.manual, { SenderBus.send(SenderBus.Cmd.Manual(true, long, fps, kbps.toInt(), codec)) }, { Text("Manual") })
        }
        if (!ui.manual) Text("Automatically picks the highest resolution, frame rate and bitrate this phone and link can sustain, and adapts as conditions change.", color = AL.dim, fontSize = 12.sp)
        else {
            Text("Only settings the encoder confirmed are listed. Aggressive choices can drop frames or overheat the phone.", color = AL.warn, fontSize = 12.sp)
            Text("Resolution (long side)", color = AL.dim, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { longs.forEach { FilterChip(long == it, { long = it }, { Text("$it") }) } }
            Text("FPS", color = AL.dim, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { fpss.forEach { FilterChip(fps == it, { fps = it }, { Text("$it") }) } }
            Text("Codec", color = AL.dim, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(codec == 0, { codec = 0 }, { Text("Auto") })
                ui.codecs.forEach { n -> val id = when (n) { "H.264" -> Wire.CODEC_H264; "HEVC" -> Wire.CODEC_HEVC; else -> Wire.CODEC_AV1 }; FilterChip(codec == id, { codec = id }, { Text(n) }) }
            }
            Text("Bitrate: %.0f Mbps".format(kbps / 1000), color = AL.dim, fontSize = 11.sp)
            Slider(kbps, { kbps = it }, valueRange = 2000f..100000f)
            NeonButton("Apply") { SenderBus.send(SenderBus.Cmd.Manual(true, long, fps, kbps.toInt(), codec)) }
        }
    }
}
