package com.xpanmode.camera.ai

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Ghost-aware multi-frame pixel merger to suppress sensor noise while preserving moving subjects.
 */
object MultiFrameMerger {

    fun selectReferenceIndex(frames: List<IntArray>, width: Int, height: Int): Int {
        if (frames.size <= 1 || width < 4 || height < 4) return 0
        var bestIndex = 0
        var firstScore = 0L
        var bestScore = -1L
        val step = 4
        for (idx in frames.indices) {
            val pixels = frames[idx]
            var score = 0L
            var y = 1
            while (y < height - 1) {
                val row = y * width
                var x = 1
                while (x < width - 1) {
                    val p = pixels[row + x]
                    val pr = pixels[row + x + 1]
                    val pd = pixels[row + width + x]
                    val l0 = luma(p)
                    val dx = abs(l0 - luma(pr))
                    val dy = abs(l0 - luma(pd))
                    score += (dx + dy)
                    x += step
                }
                y += step
            }
            if (idx == 0) firstScore = score
            if (score > bestScore) {
                bestScore = score
                bestIndex = idx
            }
        }
        // Keep frame 0 as temporal anchor unless another frame is meaningfully sharper (> 15%)
        return if (bestIndex != 0 && firstScore > 0 && bestScore < (firstScore * 1.15).toLong()) 0 else bestIndex
    }

    fun mergeArgbPixels(
        frames: List<IntArray>,
        width: Int,
        height: Int,
        ghostThreshold: Int = 24
    ): IntArray {
        require(frames.isNotEmpty()) { "frames must not be empty" }
        if (frames.size == 1) return frames[0].copyOf()

        val pixelCount = width * height
        val refIdx = selectReferenceIndex(frames, width, height)
        val ref = frames[refIdx]
        val output = IntArray(pixelCount)
        val flatLimit = ghostThreshold * 0.7f
        val transitionSpan = (ghostThreshold - flatLimit).coerceAtLeast(1f)

        for (i in 0 until pixelCount) {
            val refPx = ref[i]
            val refR = (refPx ushr 16) and 0xFF
            val refG = (refPx ushr 8) and 0xFF
            val refB = refPx and 0xFF
            val refLuma = (refR * 54 + refG * 183 + refB * 19) ushr 8

            var sumR = refR.toFloat()
            var sumG = refG.toFloat()
            var sumB = refB.toFloat()
            var sumWeight = 1f

            for (f in frames.indices) {
                if (f == refIdx) continue
                val px = frames[f][i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val lumaVal = (r * 54 + g * 183 + b * 19) ushr 8
                val lumaDiff = abs(lumaVal - refLuma)
                val maxChanDiff = maxOf(abs(r - refR), abs(g - refG), abs(b - refB))
                val diff = maxOf(lumaDiff, maxChanDiff)
                if (diff <= ghostThreshold) {
                    val w = if (diff <= flatLimit) {
                        1f
                    } else {
                        ((ghostThreshold - diff) / transitionSpan).coerceIn(0f, 1f)
                    }
                    if (w > 0f) {
                        sumR += r * w
                        sumG += g * w
                        sumB += b * w
                        sumWeight += w
                    }
                }
            }

            val outR = (sumR / sumWeight + 0.5f).toInt().coerceIn(0, 255)
            val outG = (sumG / sumWeight + 0.5f).toInt().coerceIn(0, 255)
            val outB = (sumB / sumWeight + 0.5f).toInt().coerceIn(0, 255)
            output[i] = (refPx and 0xFF000000.toInt()) or (outR shl 16) or (outG shl 8) or outB
        }
        return output
    }

    fun mergeBitmaps(frames: List<Bitmap>, ghostThreshold: Int = 24): Bitmap {
        require(frames.isNotEmpty()) { "frames must not be empty" }
        val base = frames[0]
        if (frames.size == 1) return base.copy(Bitmap.Config.ARGB_8888, false)

        val w = base.width
        val h = base.height
        val compatible = frames.filter { it.width == w && it.height == h }
        if (compatible.size <= 1) return base.copy(Bitmap.Config.ARGB_8888, false)

        val arrays = compatible.map { bmp ->
            IntArray(w * h).also { arr -> bmp.getPixels(arr, 0, w, 0, 0, w, h) }
        }
        val merged = mergeArgbPixels(arrays, w, h, ghostThreshold)
        return Bitmap.createBitmap(merged, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun luma(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 54 + g * 183 + b * 19) ushr 8
    }
}
