package com.xpanmode.camera.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

data class CropRect(val left: Int, val top: Int, val width: Int, val height: Int)

object ImageCropAndExif {

    fun computeCropRect(width: Int, height: Int, targetRatio: Float = 2.39f): CropRect {
        if (width <= 0 || height <= 0) return CropRect(0, 0, width.coerceAtLeast(0), height.coerceAtLeast(0))
        val current = width.toFloat() / height
        return if (current > targetRatio) {
            val w = (height * targetRatio).toInt().coerceIn(1, width)
            CropRect((width - w) / 2, 0, w, height)
        } else {
            val h = (width / targetRatio).toInt().coerceIn(1, height)
            CropRect(0, (height - h) / 2, width, h)
        }
    }

    fun decodeNormalizeAndCrop(jpegBytes: ByteArray, xpanCrop: Boolean): Bitmap? {
        val orientation = try {
            ExifInterface(ByteArrayInputStream(jpegBytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null
        val oriented = applyExifOrientation(decoded, orientation)
        if (oriented !== decoded) decoded.recycle()

        if (!xpanCrop) return oriented
        val rect = computeCropRect(oriented.width, oriented.height)
        if (rect.width == oriented.width && rect.height == oriented.height && rect.left == 0 && rect.top == 0) {
            return oriented
        }
        val cropped = Bitmap.createBitmap(oriented, rect.left, rect.top, rect.width, rect.height)
        if (cropped !== oriented) oriented.recycle()
        return cropped
    }

    fun createQuickPreviewJpeg(jpegBytes: ByteArray, xpanCrop: Boolean): ByteArray {
        if (!xpanCrop) return jpegBytes
        val bitmap = decodeNormalizeAndCrop(jpegBytes, true) ?: return jpegBytes
        return try {
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun copyExifMetadata(sourceFile: File, destFile: File) {
        try {
            val src = ExifInterface(sourceFile.absolutePath)
            val dst = ExifInterface(destFile.absolutePath)
            val tags = listOf(
                ExifInterface.TAG_DATETIME,
                ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED,
                ExifInterface.TAG_SUBSEC_TIME,
                ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
                ExifInterface.TAG_MAKE,
                ExifInterface.TAG_MODEL,
                ExifInterface.TAG_EXPOSURE_TIME,
                ExifInterface.TAG_F_NUMBER,
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                ExifInterface.TAG_FOCAL_LENGTH,
                ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                ExifInterface.TAG_WHITE_BALANCE,
                ExifInterface.TAG_FLASH,
                ExifInterface.TAG_GPS_LATITUDE,
                ExifInterface.TAG_GPS_LATITUDE_REF,
                ExifInterface.TAG_GPS_LONGITUDE,
                ExifInterface.TAG_GPS_LONGITUDE_REF,
                ExifInterface.TAG_GPS_ALTITUDE,
                ExifInterface.TAG_GPS_ALTITUDE_REF,
                ExifInterface.TAG_GPS_TIMESTAMP,
                ExifInterface.TAG_GPS_DATESTAMP
            )
            for (tag in tags) {
                src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
            }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dst.saveAttributes()
        } catch (_: Exception) {
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
