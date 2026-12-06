package com.xpanmode.camera

import com.xpanmode.camera.processing.ImageCropAndExif
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs

class ImageCropTest {

    @Test
    fun crops4by3To239AspectRatioCentered() {
        val rect = ImageCropAndExif.computeCropRect(4000, 3000)
        assertEquals(4000, rect.width)
        assertEquals(0, rect.left)
        val expectedHeight = (4000 / 2.39f).toInt()
        assertEquals(expectedHeight, rect.height)
        assertEquals((3000 - expectedHeight) / 2, rect.top)
    }

    @Test
    fun crops16by9To239AspectRatioCentered() {
        val rect = ImageCropAndExif.computeCropRect(3840, 2160)
        assertEquals(3840, rect.width)
        val ratio = rect.width.toFloat() / rect.height
        assert(abs(ratio - 2.39f) < 0.02f)
    }

    @Test
    fun cropsSquareTo239AspectRatio() {
        val rect = ImageCropAndExif.computeCropRect(3000, 3000)
        assertEquals(3000, rect.width)
        assertEquals((3000 / 2.39f).toInt(), rect.height)
    }

    @Test
    fun cropsUltraWideHorizontally() {
        val rect = ImageCropAndExif.computeCropRect(4000, 1200)
        assertEquals(1200, rect.height)
        assertEquals(0, rect.top)
        val expectedWidth = (1200 * 2.39f).toInt()
        assertEquals(expectedWidth, rect.width)
        assertEquals((4000 - expectedWidth) / 2, rect.left)
    }
}
