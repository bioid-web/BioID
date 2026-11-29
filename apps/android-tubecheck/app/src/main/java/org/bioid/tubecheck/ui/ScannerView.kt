package org.bioid.tubecheck.ui

import android.annotation.SuppressLint
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import androidx.annotation.OptIn
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.delay
import org.bioid.tubecheck.scan.ScanDebouncer
import org.bioid.tubecheck.scan.ScanStats
import org.bioid.tubecheck.scan.invertedLumaNv21
import org.bioid.tubecheck.scan.scanStatus
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "TubeScanner"

/** Barcode text, falling back to the raw bytes when ML Kit gives no rawValue. */
private fun Barcode.text(): String? =
    rawValue?.takeIf { it.isNotBlank() } ?: rawBytes?.let { String(it, Charsets.UTF_8) }?.takeIf { it.isNotBlank() }

/**
 * Camera scanner for tube Data Matrix and QR codes.
 *
 * - ImageAnalysis asks for about 1920x1080 (CameraX defaults to 640x480, too
 *   coarse for a small Data Matrix on a tube).
 * - Every other frame is also tried with inverted luma, for light-on-dark codes.
 * - Tap to focus; 1×/2×/3× zoom so a small code can fill the frame from a
 *   distance the lens can focus at.
 * - Every ImageProxy is closed on every path; ML Kit failures are logged and
 *   shown, never swallowed.
 * - A debug line shows decoder, analysis resolution, frame count, zoom and the
 *   last result or error.
 * - [continuous] keeps scanning after a read (for batch sessions); repeats of
 *   the same value are debounced.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun ScannerView(
    modifier: Modifier = Modifier,
    continuous: Boolean = false,
    showDebug: Boolean = true,
    onCode: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnCode by rememberUpdatedState(onCode)
    val previewView = remember {
        PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    }
    var stats by remember { mutableStateOf(ScanStats()) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var maxZoom by remember { mutableFloatStateOf(1f) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val startedAt = remember { SystemClock.elapsedRealtime() }

    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            now = SystemClock.elapsedRealtime()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val executor: ExecutorService = Executors.newSingleThreadExecutor()
        val scanner: BarcodeScanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_DATA_MATRIX, Barcode.FORMAT_QR_CODE)
                .build(),
        )
        val delivered = AtomicBoolean(false)
        val disposed = AtomicBoolean(false)
        val frameCounter = AtomicLong(0)
        val debouncer = ScanDebouncer(1500)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)

        fun update(block: (ScanStats) -> ScanStats) {
            mainExecutor.execute { if (!disposed.get()) stats = block(stats) }
        }

        fun deliver(value: String) {
            mainExecutor.execute {
                if (disposed.get()) return@execute
                if (!debouncer.accept(value, SystemClock.elapsedRealtime())) return@execute
                if (!continuous && !delivered.compareAndSet(false, true)) return@execute
                Log.i(TAG, "decoded ${value.take(80)}")
                currentOnCode(value)
            }
        }

        @OptIn(ExperimentalGetImage::class)
        fun analyze(proxy: ImageProxy) {
            if (disposed.get() || (!continuous && delivered.get())) {
                proxy.close()
                return
            }
            val media = proxy.image
            if (media == null) {
                update { it.copy(lastError = "frame without image") }
                proxy.close()
                return
            }
            val rotation = proxy.imageInfo.rotationDegrees
            val n = frameCounter.incrementAndGet()
            val tryInverted = n % 2L == 0L
            val image: InputImage
            try {
                image = if (tryInverted) {
                    val plane = proxy.planes[0]
                    val buffer = plane.buffer
                    buffer.rewind()
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val nv21 = invertedLumaNv21(bytes, proxy.width, proxy.height, plane.rowStride, plane.pixelStride)
                    InputImage.fromByteArray(nv21, proxy.width, proxy.height, rotation, InputImage.IMAGE_FORMAT_NV21)
                } else {
                    InputImage.fromMediaImage(media, rotation)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "could not build InputImage", t)
                update { it.copy(lastError = "${t.javaClass.simpleName}: ${t.message}") }
                proxy.close()
                return
            }
            val width = proxy.width
            val height = proxy.height
            try {
                scanner.process(image)
                    .addOnSuccessListener { codes ->
                        val value = codes.firstNotNullOfOrNull { it.text() }
                        update {
                            it.copy(
                                analysisWidth = width,
                                analysisHeight = height,
                                rotation = rotation,
                                frames = it.frames + 1,
                                invertedFrames = it.invertedFrames + if (tryInverted) 1 else 0,
                                lastResult = value?.let { v -> if (tryInverted) "$v (inverted)" else v } ?: it.lastResult,
                                lastError = null,
                            )
                        }
                        if (value != null) deliver(value)
                    }
                    .addOnFailureListener { error ->
                        Log.w(TAG, "ML Kit failed", error)
                        update {
                            it.copy(
                                analysisWidth = width,
                                analysisHeight = height,
                                rotation = rotation,
                                frames = it.frames + 1,
                                lastError = "${error.javaClass.simpleName}: ${error.message}",
                            )
                        }
                    }
                    .addOnCompleteListener { proxy.close() }
            } catch (t: Throwable) {
                Log.w(TAG, "ML Kit process threw", t)
                update { it.copy(lastError = "${t.javaClass.simpleName}: ${t.message}") }
                proxy.close()
            }
        }

        future.addListener({
            if (disposed.get()) return@addListener
            try {
                val provider = future.get()
                val selector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1920, 1080),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        ),
                    )
                    .build()
                val preview = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                            .build(),
                    )
                    .build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                analysis.setAnalyzer(executor, ::analyze)
                provider.unbindAll()
                val bound = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                camera = bound
                bound.cameraInfo.zoomState.observe(lifecycleOwner) { state ->
                    zoom = state.zoomRatio
                    maxZoom = state.maxZoomRatio
                    stats = stats.copy(zoom = state.zoomRatio)
                }
                // Focus on the centre, where the user aims the code, then keep continuous AF.
                val centre = previewView.meteringPointFactory.createPoint(previewView.width / 2f, previewView.height / 2f)
                bound.cameraControl.startFocusAndMetering(
                    FocusMeteringAction.Builder(centre, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                        .setAutoCancelDuration(3, TimeUnit.SECONDS)
                        .build(),
                )
                previewView.setOnTouchListener { view, event ->
                    if (event.action == MotionEvent.ACTION_UP) {
                        val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                        bound.cameraControl.startFocusAndMetering(
                            FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                .build(),
                        )
                        view.performClick()
                    }
                    true
                }
            } catch (t: Throwable) {
                Log.e(TAG, "camera bind failed", t)
                stats = stats.copy(lastError = "camera: ${t.javaClass.simpleName}: ${t.message}")
            }
        }, mainExecutor)

        onDispose {
            disposed.set(true)
            previewView.setOnTouchListener(null)
            if (future.isDone) runCatching { future.get().unbindAll() }
            camera = null
            executor.shutdown()
            scanner.close()
        }
    }

    Box(modifier) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                for (ratio in listOf(1f, 2f, 3f)) {
                    if (ratio <= maxZoom + 0.01f || ratio == 1f) {
                        FilterChip(
                            selected = kotlin.math.abs(zoom - ratio) < 0.05f,
                            onClick = { camera?.cameraControl?.setZoomRatio(ratio) },
                            label = { Text("${ratio.toInt()}×", color = Color.White) },
                        )
                    }
                }
            }
            Text(scanStatus(stats, now - startedAt), color = Color.White, fontSize = 12.sp)
            if (showDebug) {
                Text(stats.debugLine(), color = Color(0xFFB8F5B8), fontSize = 10.sp, fontFamily = FontFamily.Monospace, lineHeight = 12.sp)
            }
        }
    }
}
