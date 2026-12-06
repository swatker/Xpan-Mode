package com.xpanmode.camera

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.xpanmode.camera.camera.CameraController
import com.xpanmode.camera.model.AiEnhanceLevel
import com.xpanmode.camera.model.CapturePipelineMode
import com.xpanmode.camera.model.ColorFilter
import com.xpanmode.camera.processing.BackgroundCaptureService
import com.xpanmode.camera.processing.CaptureJob
import com.xpanmode.camera.processing.ImageCropAndExif
import com.xpanmode.camera.processing.ProcessingQueueState
import com.xpanmode.camera.processing.QueueSnapshot
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : Activity(), CameraController.Listener {

    private lateinit var cameraManager: CameraManager
    private lateinit var cameraController: CameraController
    private lateinit var preview: TextureView
    private lateinit var root: FrameLayout
    private lateinit var shutterFlashView: View
    private lateinit var lensText: TextView
    private lateinit var statusText: TextView
    private lateinit var brandLabel: TextView
    private lateinit var shutterView: View
    private lateinit var aiButton: TextView
    private lateinit var cropButton: TextView
    private lateinit var queueBadge: TextView

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var selectedId: String? = null
    private var lenses: List<LensInfo> = emptyList()
    private var classic = true
    private var selectedFilter = ColorFilter.NATURAL
    private var aiLevel = AiEnhanceLevel.LIGHT
    private var xpanCrop = true
    private var activeMode = CapturePipelineMode.STANDARD_HQ
    private var latestSavedUri: Uri? = null

    private val queueListener: (QueueSnapshot) -> Unit = { snap ->
        if (snap.latestUri != null) {
            latestSavedUri = snap.latestUri
        }
        updateQueueBadge(snap.pendingCount)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        aiLevel = AiEnhanceLevel.fromName(prefs.getString(KEY_AI_LEVEL, AiEnhanceLevel.LIGHT.name))
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager

        val missingPermissions = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missingPermissions.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(missingPermissions.toTypedArray(), REQUEST_PERMISSIONS)
        } else {
            if (missingPermissions.isNotEmpty()) {
                requestPermissions(missingPermissions.toTypedArray(), REQUEST_PERMISSIONS)
            }
            setup()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                if (!::preview.isInitialized) setup()
            } else {
                Toast.makeText(this, "Cần quyền camera để chụp ảnh", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setup() {
        lenses = LensInfoReader.read(cameraManager).filter { it.facing == CameraCharacteristics.LENS_FACING_BACK }
        selectedId = lenses.firstOrNull { !it.physical }?.id ?: lenses.firstOrNull()?.id
        buildUi()
        cameraController = CameraController(cameraManager, preview, this)
        ProcessingQueueState.addListener(queueListener)

        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                openCurrentLens()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                cameraController.closeCamera()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(8, 9, 11)) }
        preview = TextureView(this)
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))

        shutterFlashView = View(this).apply {
            setBackgroundColor(Color.WHITE)
            alpha = 0f
            isClickable = false
        }
        root.addView(shutterFlashView, FrameLayout.LayoutParams(-1, -1))

        val overlay = FrameLayout(this)
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        val toggle = textButton("◈") { classic = !classic; refreshUi() }
        add(overlay, toggle, 18, 14, 54, 48, Gravity.TOP or Gravity.LEFT)

        brandLabel = TextView(this).apply {
            text = if (classic) "H A S S E L B L A D" else "XPAN  /  MODE"
            setTextColor(Color.WHITE)
            textSize = 13f
            letterSpacing = .18f
            gravity = Gravity.CENTER
        }
        add(overlay, brandLabel, 0, 12, 220, 44, Gravity.TOP or Gravity.CENTER_HORIZONTAL)

        lensText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(12, 8, 12, 8)
            setBackgroundColor(0x88000000.toInt())
        }
        add(overlay, lensText, 18, 0, 240, 42, Gravity.BOTTOM or Gravity.LEFT)

        statusText = TextView(this).apply {
            setTextColor(0xFFE8E2D8.toInt())
            textSize = 10f
            setPadding(12, 8, 12, 8)
            setBackgroundColor(0x77000000)
        }
        add(overlay, statusText, 18, 60, 310, 40, Gravity.TOP or Gravity.LEFT)

        shutterView = View(this).apply {
            setOnClickListener { triggerCapture() }
        }
        add(overlay, shutterView, 26, 0, 72, 72, Gravity.RIGHT or Gravity.CENTER_VERTICAL)

        val rightStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(6, 8, 6, 8)
            setBackgroundColor(0x66000000)
        }
        val info = smallButton("ⓘ") { showLensDetails() }
        val flip = smallButton("↻") { cycleLens() }
        cropButton = smallButton("2.39:1") {
            xpanCrop = !xpanCrop
            refreshUi()
            Toast.makeText(this, if (xpanCrop) "X-Pan crop bật" else "Ảnh toàn khung", Toast.LENGTH_SHORT).show()
        }
        aiButton = smallButton(aiLevel.shortLabel) {
            aiLevel = aiLevel.next()
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString(KEY_AI_LEVEL, aiLevel.name)
                .apply()
            if (::cameraController.isInitialized) {
                cameraController.updateAiLevel(aiLevel)
            }
            refreshUi()
        }
        rightStack.addView(info)
        rightStack.addView(flip)
        rightStack.addView(cropButton)
        rightStack.addView(aiButton)
        add(overlay, rightStack, 0, 0, 62, 206, Gravity.RIGHT or Gravity.TOP)

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(6, 4, 6, 4)
            setBackgroundColor(0x77000000)
        }
        ColorFilter.values().forEach { f ->
            filterRow.addView(smallButton(f.title) { selectedFilter = f; refreshUi() })
        }
        add(overlay, filterRow, 0, 0, 340, 48, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)

        val galleryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        queueBadge = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFFF5B041.toInt())
            setPadding(8, 4, 8, 4)
            setBackgroundColor(0x99000000.toInt())
            visibility = View.GONE
        }
        val gallery = smallButton("▣") { openLatestPhoto() }
        galleryRow.addView(queueBadge)
        galleryRow.addView(gallery)
        add(overlay, galleryRow, 18, 0, 120, 42, Gravity.BOTTOM or Gravity.RIGHT)

        setContentView(root)
        refreshUi()
    }

    private fun refreshUi() {
        if (!::lensText.isInitialized) return
        val current = lenses.firstOrNull { it.id == selectedId }
        lensText.text = "${current?.label ?: "Camera"}   ·   X-PAN"
        statusText.text = "${selectedFilter.title}  •  ${if (xpanCrop) "2.39:1" else "FULL"}  •  ${aiLevel.label} (${activeMode.badge})"
        brandLabel.text = if (classic) "H A S S E L B L A D" else "XPAN  /  MODE"

        cropButton.setTextColor(if (xpanCrop) Color.WHITE else 0xFFAAAAAA.toInt())
        aiButton.text = "AI\n${aiLevel.shortLabel}"
        aiButton.setTextColor(
            when (aiLevel) {
                AiEnhanceLevel.OFF -> 0xFFAAAAAA.toInt()
                AiEnhanceLevel.LIGHT -> 0xFFF5B041.toInt()
                AiEnhanceLevel.STRONG -> 0xFFE77D2C.toInt()
            }
        )

        shutterView.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (classic) 0xFFE8E7E4.toInt() else 0xFFE77D2C.toInt())
            setStroke(4, if (classic) 0xFF777777.toInt() else Color.WHITE)
        }
    }

    private fun updateQueueBadge(pendingCount: Int) {
        if (!::queueBadge.isInitialized) return
        if (pendingCount > 0) {
            queueBadge.text = "✦ $pendingCount"
            queueBadge.visibility = View.VISIBLE
        } else {
            queueBadge.visibility = View.GONE
        }
    }

    private fun openCurrentLens() {
        val lens = lenses.firstOrNull { it.id == selectedId } ?: return
        cameraController.openCamera(lens, aiLevel)
    }

    private fun cycleLens() {
        if (lenses.isEmpty()) return
        val idx = lenses.indexOfFirst { it.id == selectedId }
        selectedId = lenses[(idx + 1).mod(lenses.size)].id
        refreshUi()
        openCurrentLens()
    }

    private fun triggerCapture() {
        if (!::cameraController.isInitialized) return
        flashShutter()
        cameraController.capture(aiLevel)
    }

    private fun flashShutter() {
        shutterFlashView.animate().cancel()
        shutterFlashView.alpha = 0.55f
        shutterFlashView.animate().alpha(0f).setDuration(110L).start()
    }

    override fun onPipelineModeChanged(mode: CapturePipelineMode) {
        activeMode = mode
        refreshUi()
    }

    override fun onCameraError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onCaptureFailed(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onCaptureFramesReady(frames: List<ByteArray>, mode: CapturePipelineMode) {
        if (frames.isEmpty()) return
        val capturedFilter = selectedFilter
        val capturedAiLevel = aiLevel
        val capturedCrop = xpanCrop

        ioExecutor.execute {
            val quickBytes = ImageCropAndExif.createQuickPreviewJpeg(frames[0], capturedCrop)
            val savedUri = saveQuickJpegToMediaStore(quickBytes) ?: return@execute
            latestSavedUri = savedUri
            ProcessingQueueState.update(latestUri = savedUri)

            val needsBackgroundEnhance =
                capturedAiLevel != AiEnhanceLevel.OFF || capturedFilter != ColorFilter.NATURAL

            if (needsBackgroundEnhance) {
                val jobId = UUID.randomUUID().toString()
                val queueDir = BackgroundCaptureService.queueDirectory(this)
                val framePaths = frames.mapIndexed { index, bytes ->
                    val file = File(queueDir, "${jobId}_$index.jpg")
                    file.writeBytes(bytes)
                    file.absolutePath
                }
                val job = CaptureJob(
                    jobId = jobId,
                    mediaUri = savedUri.toString(),
                    framePaths = framePaths,
                    aiLevel = capturedAiLevel,
                    filter = capturedFilter,
                    xpanCrop = capturedCrop,
                    createdAtMs = System.currentTimeMillis()
                )
                BackgroundCaptureService.enqueue(this, job)
            }
        }
    }

    private fun saveQuickJpegToMediaStore(bytes: ByteArray): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "XPAN_${System.currentTimeMillis()}.jpg")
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

    private fun openLatestPhoto() {
        val uri = latestSavedUri
        if (uri != null) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/jpeg")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        Toast.makeText(this, "Ảnh được lưu trong DCIM/Xpan-Mode", Toast.LENGTH_SHORT).show()
    }

    private fun showLensDetails() {
        val details = lenses.joinToString("\n\n") { l ->
            "${l.label}\nID: ${l.id}  |  Logical: ${l.logicalId}${if (l.physical) "  |  PHYSICAL" else ""}\n" +
                "Tiêu cự: ${l.focalLengths.joinToString { "%.1f mm".format(it) }.ifBlank { "Không công bố" }}\n" +
                "Khẩu độ: ${l.aperture.joinToString { "f/$it" }.ifBlank { "Không công bố" }}\n" +
                "Cảm biến: ${l.pixelArray}  |  Active: ${l.activeArray}\n" +
                "Lấy nét gần nhất: ${l.minFocusDistance ?: "Không công bố"}\n" +
                "Hardware: ${l.hardwareLevel}  |  ${l.capabilities.joinToString()}\n" +
                "ColorOS Extensions: ${l.extensionSummary}"
        }.ifBlank { "Không tìm thấy camera sau nào được hệ thống công bố." }

        ScrollView(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = details
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(24, 24, 24, 24)
            })
        }.also { view ->
            AlertDialog.Builder(this)
                .setTitle("Thông tin ống kính · Camera2")
                .setView(view)
                .setPositiveButton("Đóng", null)
                .show()
        }
    }

    private fun textButton(label: String, action: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 23f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            setColor(0x88000000.toInt())
            cornerRadius = 16f
        }
        setOnClickListener { action() }
    }

    private fun smallButton(label: String, action: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setPadding(8, 10, 8, 10)
        setOnClickListener { action() }
    }

    private fun add(
        parent: FrameLayout,
        child: View,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        gravity: Int
    ) {
        val lp = FrameLayout.LayoutParams(
            if (width == 0) -1 else width.dp(),
            if (height == 0) -1 else height.dp(),
            gravity
        )
        lp.leftMargin = left.dp()
        lp.topMargin = top.dp()
        parent.addView(child, lp)
    }

    private fun Int.dp() = (this * resources.displayMetrics.density).toInt()

    override fun onPause() {
        if (::cameraController.isInitialized) cameraController.closeCamera()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::preview.isInitialized && preview.isAvailable &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            openCurrentLens()
        }
    }

    override fun onDestroy() {
        ProcessingQueueState.removeListener(queueListener)
        if (::cameraController.isInitialized) cameraController.shutdown()
        ioExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val PREFS_NAME = "xpan_ai_prefs"
        private const val KEY_AI_LEVEL = "ai_enhance_level"
        private const val REQUEST_PERMISSIONS = 41
    }
}
