package com.airlink.sender.ui

import android.content.Context
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors

/** Full-screen camera preview that decodes QR codes with ZXing and reports the first text found. */
@Composable fun QrScanner(onResult: (String) -> Unit, onCancel: () -> Unit) {
    val ctx = LocalContext.current; val owner = LocalLifecycleOwner.current
    Box(Modifier.fillMaxSize()) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { c ->
            val view = PreviewView(c); val exec = Executors.newSingleThreadExecutor(); var done = false
            val reader = MultiFormatReader().apply { setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true)) }
            ProcessCameraProvider.getInstance(c).addListener({
                val provider = ProcessCameraProvider.getInstance(c).get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(exec) { img ->
                    try {
                        if (!done) {
                            val y = img.planes[0]; val w = img.width; val h = img.height; val buf = y.buffer; val row = y.rowStride
                            val data = ByteArray(w * h); for (r in 0 until h) { buf.position(r * row); buf.get(data, r * w, w) }
                            val res = try { reader.decodeWithState(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)))) } catch (e: NotFoundException) { null } finally { reader.reset() }
                            if (res != null) { done = true; view.post { onResult(res.text) } }
                        }
                    } finally { img.close() }
                }
                provider.unbindAll(); provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }, ContextCompat.getMainExecutor(c))
            view
        })
        Text("Point the camera at the QR code on your PC", color = AL.text, modifier = Modifier.align(Alignment.TopCenter).padding(top = 48.dp))
        Box(Modifier.align(Alignment.BottomCenter).padding(24.dp)) { NeonButton("Cancel", danger = true, onClick = onCancel) }
    }
}
