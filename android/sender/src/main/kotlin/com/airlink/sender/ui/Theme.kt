package com.airlink.sender.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object AL { val bg = Color(0xFF07090F); val surface = Color(0xFF0E1422); val line = Color(0xFF1B2640); val neon = Color(0xFF00E5FF); val blue = Color(0xFF2979FF)
    val text = Color(0xFFE6EEFF); val dim = Color(0xFF7F8CA8); val ok = Color(0xFF00E676); val warn = Color(0xFFFFB300); val bad = Color(0xFFFF5252) }

@Composable fun AirLinkTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(primary = AL.neon, onPrimary = Color.Black, background = AL.bg, surface = AL.surface, onSurface = AL.text, onBackground = AL.text, secondary = AL.blue),
    content = content)

@Composable fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().background(AL.surface, RoundedCornerShape(16.dp)).padding(16.dp), content = content)

@Composable fun Stat(label: String, value: String, modifier: Modifier = Modifier) = Column(modifier) {
    Text(label.uppercase(), color = AL.dim, fontSize = 10.sp, letterSpacing = 1.5.sp)
    Text(value, color = AL.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
}

@Composable fun StatusDot(color: Color) = Box(Modifier.size(10.dp).background(color, RoundedCornerShape(5.dp)))

@Composable fun NeonButton(text: String, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) = Button(
    onClick = onClick, enabled = enabled, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().height(54.dp),
    colors = ButtonDefaults.buttonColors(containerColor = if (danger) AL.bad else AL.neon, contentColor = Color.Black, disabledContainerColor = AL.line, disabledContentColor = AL.dim)) {
    Text(text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
}
