package org.bioid.tubecheck.scan

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScanSupportTest {
    @Test
    fun debouncerDropsRepeatsInsideWindow() {
        val d = ScanDebouncer(1000)
        assertTrue(d.accept("SY00000201", 0))
        assertFalse(d.accept("SY00000201", 400))
        // Held in view: the window keeps sliding.
        assertFalse(d.accept("SY00000201", 1300))
        assertTrue(d.accept("SY00000202", 1350))
        assertTrue(d.accept("SY00000201", 1400))
        assertTrue(d.accept("SY00000201", 2600))
        assertFalse(d.accept("   ", 5000))
    }

    @Test
    fun debouncerResetAllowsSameValue() {
        val d = ScanDebouncer(1000)
        assertTrue(d.accept("SY00000203", 0))
        d.reset()
        assertTrue(d.accept("SY00000203", 10))
    }

    @Test
    fun invertsLumaAndSkipsRowPadding() {
        // 3x2 frame, row stride 4 (one padding byte per row).
        val y = byteArrayOf(0, 10, 255.toByte(), 99, 128.toByte(), 1, 254.toByte(), 99)
        val out = invertedLumaNv21(y, 3, 2, 4)
        assertEquals(9, out.size)
        assertEquals(listOf(255, 245, 0, 127, 254, 1), out.take(6).map { it.toInt() and 0xFF })
        assertEquals(listOf(128, 128, 128), out.drop(6).map { it.toInt() and 0xFF })
    }

    @Test
    fun debugLineShowsResolutionFramesAndError() {
        val s = ScanStats(analysisWidth = 1920, analysisHeight = 1080, rotation = 90, frames = 12, invertedFrames = 6, zoom = 2f, lastError = "boom")
        val line = s.debugLine()
        assertTrue("1920x1080 r90" in line, line)
        assertTrue("frames 12 (inv 6)" in line, line)
        assertTrue("zoom 2.0x" in line, line)
        assertTrue("error: boom" in line, line)
    }

    @Test
    fun statusMovesFromStartingToHint() {
        assertEquals("Starting camera…", scanStatus(ScanStats(), 0))
        assertEquals("Scanning…", scanStatus(ScanStats(frames = 3), 1000))
        assertTrue(scanStatus(ScanStats(frames = 50), 5000).startsWith("No code found yet"))
        assertTrue(scanStatus(ScanStats(lastError = "x"), 100).startsWith("Scanner error"))
    }
}
