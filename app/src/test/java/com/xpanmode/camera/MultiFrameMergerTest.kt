package com.xpanmode.camera

import com.xpanmode.camera.ai.MultiFrameMerger
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MultiFrameMergerTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    @Test
    fun mergesStaticFramesAndReducesNoiseVarianceByOver50Percent() {
        val w = 24
        val h = 24
        val base = 128

        val frame0 = IntArray(w * h) { i ->
            val n = if (i % 2 == 0) 12 else -12
            rgb(base + n, base + n, base + n)
        }
        val frame1 = IntArray(w * h) { i ->
            val n = if (i % 2 == 0) -10 else 10
            rgb(base + n, base + n, base + n)
        }
        val frame2 = IntArray(w * h) { i ->
            val n = if (i % 3 == 0) 6 else -6
            rgb(base + n, base + n, base + n)
        }

        val merged = MultiFrameMerger.mergeArgbPixels(listOf(frame0, frame1, frame2), w, h, ghostThreshold = 28)

        fun avgAbsError(pixels: IntArray): Double =
            pixels.map { abs(((it ushr 16) and 0xFF) - base).toDouble() }.average()

        val singleErr = avgAbsError(frame0)
        val mergedErr = avgAbsError(merged)
        assertTrue("Expected merged error ($mergedErr) < 50% of single ($singleErr)", mergedErr < singleErr * 0.5)
    }

    @Test
    fun rejectsMovingGhostObjectInSecondaryFrame() {
        val w = 16
        val h = 16
        // Frame 0 has sharpest edge texture on left side so it is selected as reference
        val frame0 = IntArray(w * h) { idx ->
            val x = idx % w
            if (x < 4) {
                if (x % 2 == 0) rgb(40, 40, 40) else rgb(220, 220, 220)
            } else {
                rgb(100, 100, 100)
            }
        }
        // Frame 1 has a bright moving object in center region (x >= 6 && x <= 10)
        val frame1 = frame0.copyOf()
        for (y in 4 until 12) {
            for (x in 6 until 11) {
                frame1[y * w + x] = rgb(250, 20, 20)
            }
        }
        val frame2 = frame0.copyOf()

        val merged = MultiFrameMerger.mergeArgbPixels(listOf(frame0, frame1, frame2), w, h, ghostThreshold = 24)
        val ghostRegionPixel = merged[8 * w + 8]
        val red = (ghostRegionPixel ushr 16) and 0xFF
        val green = (ghostRegionPixel ushr 8) and 0xFF
        // Must stay very close to reference (100, 100, 100), not dragged toward red (250, 20, 20)
        assertTrue("Ghost rejection failed: red=$red green=$green", abs(red - 100) <= 5 && abs(green - 100) <= 5)
    }
}
