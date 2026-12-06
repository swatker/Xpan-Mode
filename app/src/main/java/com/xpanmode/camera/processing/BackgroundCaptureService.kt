package com.xpanmode.camera.processing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import com.xpanmode.camera.ai.CpuFallbackEnhancer
import com.xpanmode.camera.ai.HybridGpuEnhancer
import com.xpanmode.camera.ai.ImageEnhancer
import com.xpanmode.camera.ai.MultiFrameMerger
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sequential foreground worker that enhances queued photos offline on GPU/CPU without blocking
 * the camera shutter, then overwrites the MediaStore item in DCIM/Xpan-Mode with EXIF intact.
 */
class BackgroundCaptureService : Service() {

    private lateinit var store: CaptureJobStore
    private lateinit var enhancer: ImageEnhancer
    private val worker = Executors.newSingleThreadExecutor()
    private val runningLoop = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        store = CaptureJobStore(queueDirectory(this))
        enhancer = HybridGpuEnhancer()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pending = store.count()
        ProcessingQueueState.update(pendingCount = pending)
        promoteToForeground(pending.coerceAtLeast(1))
        triggerWorkerLoop()
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        enhancer.release()
        worker.shutdown()
        super.onDestroy()
    }

    private fun triggerWorkerLoop() {
        if (!runningLoop.compareAndSet(false, true)) return
        worker.execute {
            try {
                while (true) {
                    val job = store.peek() ?: break
                    val remaining = store.count()
                    ProcessingQueueState.update(pendingCount = remaining)
                    updateNotification(remaining)
                    processJob(job)
                    store.remove(job.jobId)
                    store.deleteTempFiles(job)
                    ProcessingQueueState.update(pendingCount = store.count())
                }
            } finally {
                runningLoop.set(false)
                if (store.count() > 0) {
                    triggerWorkerLoop()
                } else {
                    ProcessingQueueState.update(pendingCount = 0, lastMessage = "Đã xử lý AI xong")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    } else {
                        @Suppress("DEPRECATION")
                        stopForeground(true)
                    }
                    stopSelf()
                }
            }
        }
    }

    private fun processJob(job: CaptureJob) {
        val frameFiles = job.framePaths.map { File(it) }.filter { it.exists() && it.length() > 0L }
        if (frameFiles.isEmpty()) return

        val decodedBitmaps = mutableListOf<Bitmap>()
        var baseBitmap: Bitmap? = null
        var enhancedBitmap: Bitmap? = null
        val tempOutFile = File(queueDirectory(this), "${job.jobId}_out.jpg")

        try {
            for (file in frameFiles) {
                val bytes = file.readBytes()
                val bmp = ImageCropAndExif.decodeNormalizeAndCrop(bytes, job.xpanCrop)
                if (bmp != null) {
                    decodedBitmaps.add(bmp)
                }
            }
            if (decodedBitmaps.isEmpty()) return

            baseBitmap = if (decodedBitmaps.size > 1) {
                MultiFrameMerger.mergeBitmaps(decodedBitmaps)
            } else {
                decodedBitmaps[0]
            }
            for (bmp in decodedBitmaps) {
                if (bmp !== baseBitmap) bmp.recycle()
            }
            decodedBitmaps.clear()

            enhancedBitmap = try {
                enhancer.enhance(baseBitmap, job.aiLevel, job.filter)
            } catch (_: Throwable) {
                CpuFallbackEnhancer().enhance(baseBitmap, job.aiLevel, job.filter)
            }

            FileOutputStream(tempOutFile).use { fos ->
                enhancedBitmap.compress(Bitmap.CompressFormat.JPEG, 98, fos)
            }

            ImageCropAndExif.copyExifMetadata(frameFiles[0], tempOutFile)

            val updatedUri = writeFinalOutputToMediaStore(Uri.parse(job.mediaUri), tempOutFile)
            if (updatedUri != null) {
                ProcessingQueueState.update(latestUri = updatedUri)
            }
        } catch (_: Throwable) {
            // Keep quick-saved image intact in MediaStore on unexpected error so user never loses a shot
        } finally {
            for (bmp in decodedBitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
            if (enhancedBitmap != null && enhancedBitmap !== baseBitmap && !enhancedBitmap.isRecycled) {
                enhancedBitmap.recycle()
            }
            if (baseBitmap != null && !baseBitmap.isRecycled) {
                baseBitmap.recycle()
            }
            if (tempOutFile.exists()) tempOutFile.delete()
        }
    }

    private fun writeFinalOutputToMediaStore(targetUri: Uri, finalJpeg: File): Uri? {
        val bytes = finalJpeg.readBytes()
        try {
            contentResolver.openOutputStream(targetUri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: throw IllegalStateException("Null stream for $targetUri")

            val updateValues = ContentValues().apply {
                put(MediaStore.Images.Media.SIZE, bytes.size)
                put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            }
            contentResolver.update(targetUri, updateValues, null, null)
            return targetUri
        } catch (_: Exception) {
            // If user deleted the quick-saved file while AI was running, create a fresh MediaStore entry
            return insertFallbackEntry(bytes)
        }
    }

    private fun insertFallbackEntry(bytes: ByteArray): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "XPAN_${System.currentTimeMillis()}_AI.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Xpan-Mode")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            uri
        } catch (_: Exception) {
            null
        }
    }

    private fun promoteToForeground(pendingCount: Int) {
        val notification = buildNotification(pendingCount)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(pendingCount: Int) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(pendingCount))
    }

    private fun buildNotification(pendingCount: Int): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Xpan-Mode AI đang xử lý ngầm")
            .setContentText("Còn $pendingCount ảnh đang khử nhiễu & tăng nét...")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Xpan-Mode AI Processing",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Xử lý khử nhiễu & làm nét ảnh ngầm sau khi chụp"
                setShowBadge(false)
            }
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "xpan_ai_processing"
        private const val NOTIFICATION_ID = 4102

        fun queueDirectory(context: Context): File =
            File(context.cacheDir, "xpan_queue").apply { if (!exists()) mkdirs() }

        fun enqueue(context: Context, job: CaptureJob) {
            val store = CaptureJobStore(queueDirectory(context))
            store.enqueue(job)
            ProcessingQueueState.update(pendingCount = store.count())

            val intent = Intent(context, BackgroundCaptureService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
