package com.xpanmode.camera.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.xpanmode.camera.model.AiEnhanceLevel
import com.xpanmode.camera.model.ColorFilter
import kotlin.math.abs

/**
 * Color-filter rendering and CPU edge-preserving fallback enhancer when GLES3 is unavailable
 * or when AI enhancement is switched OFF.
 */
class CpuFallbackEnhancer : ImageEnhancer {
    override val name: String = "CPU Fallback Enhancer"

    override fun enhance(source: Bitmap, level: AiEnhanceLevel, filter: ColorFilter): Bitmap {
        if (level == AiEnhanceLevel.OFF) {
            return applyColorFilterOnly(source, filter)
        }
        val params = level.toParams()
        val w = source.width
        val h = source.height
        val src = IntArray(w * h)
        source.getPixels(src, 0, w, 0, 0, w, h)
        val denoised = IntArray(w * h)

        val edgeLimit = (params.edgeThreshold * 255f).coerceAtLeast(10f)
        val lumaStrength = params.lumaDenoise.coerceIn(0f, 1f)
        val chromaStrength = params.chromaDenoise.coerceIn(0f, 1f)

        // Pass 1: 3x3 edge-preserving denoise on YCbCr
        for (y in 0 until h) {
            val yRow = y * w
            val yTop = (y - 1).coerceAtLeast(0) * w
            val yBot = (y + 1).coerceAtMost(h - 1) * w
            for (x in 0 until w) {
                val idx = yRow + x
                val cPx = src[idx]
                val cr = (cPx ushr 16) and 0xFF
                val cg = (cPx ushr 8) and 0xFF
                val cb = cPx and 0xFF
                val cY = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
                val cCb = -0.1146f * cr - 0.3854f * cg + 0.5000f * cb
                val cCr = 0.5000f * cr - 0.4542f * cg - 0.0458f * cb

                var sumY = cY
                var wY = 1f
                var sumCb = cCb
                var sumCr = cCr
                var wC = 1f

                val xL = (x - 1).coerceAtLeast(0)
                val xR = (x + 1).coerceAtMost(w - 1)
                val neighbors = intArrayOf(
                    yTop + xL, yTop + x, yTop + xR,
                    yRow + xL, yRow + xR,
                    yBot + xL, yBot + x, yBot + xR
                )
                for (nIdx in neighbors) {
                    val np = src[nIdx]
                    val nr = (np ushr 16) and 0xFF
                    val ng = (np ushr 8) and 0xFF
                    val nb = np and 0xFF
                    val nY = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb
                    val diff = abs(nY - cY)
                    if (diff < edgeLimit * 1.5f) {
                        val factor = 1f - diff / (edgeLimit * 1.5f)
                        val wy = factor * lumaStrength * 0.45f
                        val wc = factor * chromaStrength * 0.85f
                        sumY += nY * wy
                        wY += wy
                        val nCb = -0.1146f * nr - 0.3854f * ng + 0.5000f * nb
                        val nCr = 0.5000f * nr - 0.4542f * ng - 0.0458f * nb
                        sumCb += nCb * wc
                        sumCr += nCr * wc
                        wC += wc
                    }
                }

                val outY = sumY / wY
                val outCb = sumCb / wC
                val outCr = sumCr / wC

                val r = (outY + 1.5748f * outCr + 0.5f).toInt().coerceIn(0, 255)
                val g = (outY - 0.1873f * outCb - 0.4681f * outCr + 0.5f).toInt().coerceIn(0, 255)
                val b = (outY + 1.8556f * outCb + 0.5f).toInt().coerceIn(0, 255)
                denoised[idx] = (cPx and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
        }

        // Pass 2: adaptive detail sharpening + subtle shadow/highlight balance
        val out = IntArray(w * h)
        val sharp = params.sharpenStrength
        for (y in 0 until h) {
            val yRow = y * w
            val yTop = (y - 1).coerceAtLeast(0) * w
            val yBot = (y + 1).coerceAtMost(h - 1) * w
            for (x in 0 until w) {
                val idx = yRow + x
                val px = denoised[idx]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF

                val xL = (x - 1).coerceAtLeast(0)
                val xR = (x + 1).coerceAtMost(w - 1)
                val pU = denoised[yTop + x]
                val pD = denoised[yBot + x]
                val pL = denoised[yRow + xL]
                val pR = denoised[yRow + xR]

                val avgR = (((pU ushr 16) and 0xFF) + ((pD ushr 16) and 0xFF) + ((pL ushr 16) and 0xFF) + ((pR ushr 16) and 0xFF)) * 0.25f
                val avgG = (((pU ushr 8) and 0xFF) + ((pD ushr 8) and 0xFF) + ((pL ushr 8) and 0xFF) + ((pR ushr 8) and 0xFF)) * 0.25f
                val avgB = ((pU and 0xFF) + (pD and 0xFF) + (pL and 0xFF) + (pR and 0xFF)) * 0.25f

                val detailR = r - avgR
                val detailG = g - avgG
                val detailB = b - avgB
                val detailMag = abs(detailG)
                val gate = if (detailMag < 4f) detailMag / 4f else 1f
                val gain = sharp * 0.9f * gate

                val outR = (r + detailR.coerceIn(-36f, 36f) * gain + 0.5f).toInt().coerceIn(0, 255)
                val outG = (g + detailG.coerceIn(-36f, 36f) * gain + 0.5f).toInt().coerceIn(0, 255)
                val outB = (b + detailB.coerceIn(-36f, 36f) * gain + 0.5f).toInt().coerceIn(0, 255)
                out[idx] = (px and 0xFF000000.toInt()) or (outR shl 16) or (outG shl 8) or outB
            }
        }

        val intermediate = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        val filtered = applyColorFilterOnly(intermediate, filter)
        if (filtered !== intermediate) intermediate.recycle()
        return filtered
    }

    companion object {
        fun colorMatrixFor(filter: ColorFilter): ColorMatrix = when (filter) {
            ColorFilter.NATURAL -> ColorMatrix().apply { setSaturation(1.02f) }
            ColorFilter.CLASSIC -> ColorMatrix(
                floatArrayOf(
                    1.10f, 0f, 0f, 0f, 3f,
                    0f, 1.04f, 0f, 0f, 1f,
                    0f, 0f, 0.94f, 0f, 2f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            ColorFilter.VIVID -> ColorMatrix().apply { setSaturation(1.22f) }
            ColorFilter.BRIGHT -> ColorMatrix(
                floatArrayOf(
                    1.04f, 0f, 0f, 0f, 8f,
                    0f, 1.04f, 0f, 0f, 8f,
                    0f, 0f, 1.04f, 0f, 8f,
                    0f, 0f, 0f, 1f, 0f
                )
            ).apply { postConcat(ColorMatrix().apply { setSaturation(0.96f) }) }
        }

        fun applyColorFilterOnly(source: Bitmap, filter: ColorFilter): Bitmap {
            val rendered = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(colorMatrixFor(filter))
            }
            Canvas(rendered).drawBitmap(source, 0f, 0f, paint)
            return rendered
        }
    }
}
