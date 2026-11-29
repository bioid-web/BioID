package org.bioid.tubecheck.scan

/**
 * Pure helpers for the camera scanner. No Android types, so they run in JVM
 * unit tests.
 */

/**
 * Drops repeats of the same value inside [windowMs]. A single-shot scan only
 * needs the first read; a continuous session (batch receive) needs the same
 * tube to be ignored while it is still in front of the camera.
 */
class ScanDebouncer(private val windowMs: Long = 1500L) {
    private var lastValue: String? = null
    private var lastAt: Long = Long.MIN_VALUE

    /** Returns true when [value] should be delivered. */
    @Synchronized
    fun accept(value: String, nowMs: Long): Boolean {
        val text = value.trim()
        if (text.isEmpty()) return false
        val repeat = text == lastValue && nowMs - lastAt < windowMs
        // A repeat still refreshes the window, so a tube held in view stays ignored.
        lastValue = text
        lastAt = nowMs
        return !repeat
    }

    @Synchronized
    fun reset() {
        lastValue = null
        lastAt = Long.MIN_VALUE
    }
}

/**
 * Copies the luma (Y) plane into an NV21 buffer with every luma byte inverted
 * and neutral chroma. Laser-etched or printed light-on-dark Data Matrix codes
 * (common on the base of 2D storage tubes) are then dark-on-light, which the
 * decoder expects. [rowStride] is the Y plane's row stride, which can be wider
 * than [width].
 */
fun invertedLumaNv21(y: ByteArray, width: Int, height: Int, rowStride: Int, pixelStride: Int = 1): ByteArray {
    require(width > 0 && height > 0) { "empty frame" }
    require(rowStride >= width * pixelStride) { "row stride $rowStride is narrower than the frame" }
    val out = ByteArray(width * height * 3 / 2)
    var o = 0
    for (row in 0 until height) {
        var i = row * rowStride
        for (col in 0 until width) {
            out[o++] = (255 - (y[i].toInt() and 0xFF)).toByte()
            i += pixelStride
        }
    }
    out.fill(128.toByte(), width * height, out.size)
    return out
}

/** Live numbers for the on-screen debug line. */
data class ScanStats(
    val decoder: String = "ML Kit (bundled model)",
    val analysisWidth: Int = 0,
    val analysisHeight: Int = 0,
    val rotation: Int = 0,
    val frames: Long = 0,
    val invertedFrames: Long = 0,
    val zoom: Float = 1f,
    val lastResult: String? = null,
    val lastError: String? = null,
) {
    fun debugLine(): String {
        val res = if (analysisWidth > 0) "${analysisWidth}x$analysisHeight r$rotation" else "waiting for frames"
        val result = lastResult?.let { "last: ${it.take(40)}" } ?: "last: none"
        val error = lastError?.let { " · error: ${it.take(60)}" } ?: ""
        return "$decoder · $res · frames $frames (inv $invertedFrames) · zoom ${String.format(java.util.Locale.ROOT, "%.1f", zoom)}x · $result$error"
    }
}

/** Status shown above the debug line. */
fun scanStatus(stats: ScanStats, sinceStartMs: Long): String = when {
    stats.lastError != null && stats.frames == 0L -> "Scanner error: ${stats.lastError}"
    stats.frames == 0L -> "Starting camera…"
    sinceStartMs > 4000 -> "No code found yet. Fill the frame with the code, tap to focus, or try 2×/3× zoom."
    else -> "Scanning…"
}
