package com.airlink.relay

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val BG = Color(0xFF07090F); private val SURF = Color(0xFF0E1422); private val NEON = Color(0xFF00E5FF); private val DIM = Color(0xFF7F8CA8)
private val OK = Color(0xFF00E676); private val BAD = Color(0xFFFF5252); private val TXT = Color(0xFFE6EEFF)

class MainActivity : ComponentActivity() {
    private val notif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { startRelay() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = NEON, onPrimary = Color.Black, background = BG, surface = SURF, onSurface = TXT)) {
                Surface(Modifier.fillMaxSize(), color = BG) { Screen(RelayBus.ui.collectAsStateWithLifecycle().value) }
            }
        }
    }
    private fun startRelay() = startForegroundService(Intent(this, RelayService::class.java))
    private fun begin() { if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS) else startRelay() }
    private fun openTethering() {
        try { startActivity(Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings"))) }
        catch (e: Exception) { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
    }

    @Composable private fun Screen(ui: RelayUi) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp).statusBarsPadding(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("AIRLINK", color = NEON, fontSize = 26.sp, fontWeight = FontWeight.Black, letterSpacing = 6.sp); Text("Relay · Phone B", color = DIM, fontSize = 13.sp)
            Panel {
                Check("Connected to Phone A's hotspot", ui.wifiIp != null, ui.wifiIp ?: "join the Wi-Fi hotspot of the gaming phone")
                Check("USB tethering is on", ui.usbIp != null, ui.usbIp ?: "connect the PC by USB, then enable USB tethering")
                Check("PC receiver connected", ui.pcConnected, if (ui.pcConnected) "ready" else "start AirLink Receiver on the PC")
                Check("Phone A streaming", ui.senderConnected, if (ui.senderConnected) ui.senderAddr else "scan the QR code on Phone A")
            }
            Panel {
                Text("%.1f Mbps relayed".format(ui.rxMbps), fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Text("forwarded ${ui.fwdPackets} pkts · feedback ${ui.feedbackPackets} · rejected ${ui.drops}", color = DIM, fontSize = 12.sp)
            }
            if (!ui.running) Btn("Start relay") { begin() } else Btn("Stop relay", true) { startService(Intent(this@MainActivity, RelayService::class.java).setAction(RelayService.ACTION_STOP)) }
            OutlinedButton({ openTethering() }, Modifier.fillMaxWidth()) { Text("Open tethering settings") }
            OutlinedButton({ startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }, Modifier.fillMaxWidth()) { Text("Disable battery optimisation (recommended)") }
            Text("Network interfaces: ${ui.interfaces.ifBlank { "none" }}", color = DIM, fontSize = 11.sp)
            Panel { ui.log.asReversed().forEach { Text(it, color = DIM, fontSize = 11.sp) } }
        }
    }
    @Composable private fun Panel(c: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth().background(SURF, RoundedCornerShape(16.dp)).padding(16.dp), content = c)
    @Composable private fun Check(t: String, ok: Boolean, d: String) = Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).background(if (ok) OK else BAD, RoundedCornerShape(6.dp))); Spacer(Modifier.width(12.dp))
        Column { Text(t, fontWeight = FontWeight.SemiBold); Text(d, color = DIM, fontSize = 12.sp) }
    }
    @Composable private fun Btn(t: String, danger: Boolean = false, onClick: () -> Unit) = Button(onClick, Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (danger) BAD else NEON, contentColor = Color.Black)) { Text(t, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
}
