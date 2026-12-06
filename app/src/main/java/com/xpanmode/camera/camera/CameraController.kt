package com.xpanmode.camera.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraExtensionSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.annotation.RequiresApi
import com.xpanmode.camera.LensInfo
import com.xpanmode.camera.model.AiEnhanceLevel
import com.xpanmode.camera.model.CapturePipelineMode
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

class CameraController(
    private val cameraManager: CameraManager,
    private val previewView: TextureView,
    private val listener: Listener
) {
    interface Listener {
        fun onPipelineModeChanged(mode: CapturePipelineMode)
        fun onCameraError(message: String)
        fun onCaptureFramesReady(frames: List<ByteArray>, mode: CapturePipelineMode)
        fun onCaptureFailed(message: String)
    }

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cameraDevice: CameraDevice? = null
    private var standardSession: CameraCaptureSession? = null
    private var extensionSession: CameraExtensionSession? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null

    private var currentLens: LensInfo? = null
    private var currentAiLevel: AiEnhanceLevel = AiEnhanceLevel.LIGHT
    private var activeMode: CapturePipelineMode = CapturePipelineMode.STANDARD_HQ
    private var captureInProgress = false
    private var pendingFrames = mutableListOf<ByteArray>()
    private var expectedFrameCount = 1
    private var captureTimeoutRunnable: Runnable? = null

    @SuppressLint("MissingPermission")
    fun openCamera(lens: LensInfo, aiLevel: AiEnhanceLevel) {
        currentLens = lens
        currentAiLevel = aiLevel
        if (!previewView.isAvailable) return
        closeCamera()

        val openId = lens.logicalId
        try {
            cameraManager.openCamera(openId, cameraExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createSession(device, lens, aiLevel)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    mainHandler.post { listener.onCameraError("Camera ${lens.id} không mở được (mã $error)") }
                }
            })
        } catch (e: Exception) {
            mainHandler.post { listener.onCameraError("Không thể mở camera: ${e.message}") }
        }
    }

    fun updateAiLevel(aiLevel: AiEnhanceLevel) {
        val prevUseExt = currentAiLevel != AiEnhanceLevel.OFF
        val nextUseExt = aiLevel != AiEnhanceLevel.OFF
        currentAiLevel = aiLevel
        val lens = currentLens ?: return
        if (prevUseExt != nextUseExt && lens.supportedExtensions.isNotEmpty()) {
            openCamera(lens, aiLevel)
        } else {
            val mode = computeMode(extensionSession != null, aiLevel)
            activeMode = mode
            mainHandler.post { listener.onPipelineModeChanged(mode) }
        }
    }

    fun capture(aiLevel: AiEnhanceLevel) {
        currentAiLevel = aiLevel
        if (captureInProgress) return
        val device = cameraDevice ?: return
        val reader = imageReader ?: return

        val extSession = extensionSession
        val stdSession = standardSession
        if (extSession == null && stdSession == null) return

        captureInProgress = true
        pendingFrames = mutableListOf()
        val useBurst = extSession == null && aiLevel.toParams().useMultiFrameBurst
        expectedFrameCount = if (useBurst) aiLevel.toParams().burstFrameCount else 1

        scheduleTimeoutGuard()

        reader.setOnImageAvailableListener({ source ->
            val image = source.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                synchronized(this) {
                    if (captureInProgress) {
                        pendingFrames.add(bytes)
                        if (pendingFrames.size >= expectedFrameCount) {
                            finishCaptureLocked()
                        }
                    }
                }
            } catch (e: Exception) {
                synchronized(this) {
                    cancelTimeoutLocked()
                    captureInProgress = false
                    pendingFrames.clear()
                }
                mainHandler.post { listener.onCaptureFailed("Lỗi đọc ảnh: ${e.message}") }
            } finally {
                image.close()
            }
        }, mainHandler)

        try {
            if (extSession != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                captureWithExtension(device, extSession, reader.surface)
            } else if (stdSession != null) {
                captureWithStandard(device, stdSession, reader.surface, expectedFrameCount)
            }
        } catch (e: Exception) {
            synchronized(this) {
                cancelTimeoutLocked()
                captureInProgress = false
                pendingFrames.clear()
            }
            mainHandler.post { listener.onCaptureFailed("Không chụp được: ${e.message}") }
        }
    }

    fun closeCamera() {
        synchronized(this) {
            cancelTimeoutLocked()
            captureInProgress = false
            pendingFrames.clear()
        }
        try { extensionSession?.close() } catch (_: Exception) { }
        extensionSession = null
        try { standardSession?.close() } catch (_: Exception) { }
        standardSession = null
        try { cameraDevice?.close() } catch (_: Exception) { }
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) { }
        imageReader = null
        try { previewSurface?.release() } catch (_: Exception) { }
        previewSurface = null
    }

    fun shutdown() {
        closeCamera()
        cameraExecutor.shutdown()
    }

    private fun createSession(device: CameraDevice, lens: LensInfo, aiLevel: AiEnhanceLevel) {
        val preferredExt = if (aiLevel != AiEnhanceLevel.OFF && !lens.physical) {
            pickPreferredExtension(lens.supportedExtensions)
        } else null

        if (preferredExt != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (tryCreateExtensionSession(device, lens, preferredExt, aiLevel)) {
                return
            }
        }
        createStandardSession(device, lens, aiLevel)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun pickPreferredExtension(supported: List<Int>): Int? {
        val priority = listOf(
            CameraExtensionCharacteristics.EXTENSION_AUTOMATIC,
            CameraExtensionCharacteristics.EXTENSION_HDR,
            CameraExtensionCharacteristics.EXTENSION_NIGHT
        )
        return priority.firstOrNull { it in supported }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun tryCreateExtensionSession(
        device: CameraDevice,
        lens: LensInfo,
        extensionType: Int,
        aiLevel: AiEnhanceLevel
    ): Boolean {
        val texture = previewView.surfaceTexture ?: return false
        return try {
            val extChars = cameraManager.getCameraExtensionCharacteristics(lens.logicalId)
            val extPreviewSizes = extChars.getExtensionSupportedSizes(extensionType, SurfaceTexture::class.java)
            val extJpegSizes = extChars.getExtensionSupportedSizes(extensionType, ImageFormat.JPEG)

            val previewSize = chooseBestPreviewSize(extPreviewSizes.ifEmpty {
                cameraManager.getCameraCharacteristics(lens.logicalId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
            })
            val jpegSize = chooseLargestSize(extJpegSizes.ifEmpty {
                cameraManager.getCameraCharacteristics(lens.logicalId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            })

            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface?.release()
            val surface = Surface(texture).also { previewSurface = it }

            imageReader?.close()
            val reader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 4).also {
                imageReader = it
            }

            val config = ExtensionSessionConfiguration(
                extensionType,
                listOf(OutputConfiguration(surface), OutputConfiguration(reader.surface)),
                cameraExecutor,
                object : CameraExtensionSession.StateCallback() {
                    override fun onConfigured(session: CameraExtensionSession) {
                        if (cameraDevice !== device) {
                            session.close()
                            return
                        }
                        extensionSession = session
                        activeMode = CapturePipelineMode.COLOROS_EXTENSION
                        mainHandler.post { listener.onPipelineModeChanged(activeMode) }
                        try {
                            val previewReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                            }.build()
                            session.setRepeatingRequest(
                                previewReq,
                                cameraExecutor,
                                object : CameraExtensionSession.ExtensionCaptureCallback() {}
                            )
                        } catch (_: Exception) {
                        }
                    }

                    override fun onConfigureFailed(session: CameraExtensionSession) {
                        extensionSession = null
                        if (cameraDevice === device) {
                            createStandardSession(device, lens, aiLevel)
                        }
                    }
                }
            )
            device.createExtensionSession(config)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun createStandardSession(device: CameraDevice, lens: LensInfo, aiLevel: AiEnhanceLevel) {
        val texture = previewView.surfaceTexture ?: return
        val cameraIdForSizes = lens.logicalId
        val chars = cameraManager.getCameraCharacteristics(cameraIdForSizes)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

        val previewSize = chooseBestPreviewSize(
            map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        )
        val jpegSize = chooseLargestSize(
            map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        )

        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface?.release()
        val surface = Surface(texture).also { previewSurface = it }

        try {
            imageReader?.close()
            val reader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 6).also {
                imageReader = it
            }
            val imageSurface = reader.surface

            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice !== device) {
                        session.close()
                        return
                    }
                    standardSession = session
                    extensionSession = null
                    activeMode = computeMode(false, aiLevel)
                    mainHandler.post { listener.onPipelineModeChanged(activeMode) }

                    val previewReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    }.build()
                    try {
                        session.setRepeatingRequest(previewReq, null, mainHandler)
                    } catch (_: Exception) {
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    mainHandler.post { listener.onCameraError("Cấu hình preview thất bại") }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && lens.physical && lens.logicalId != lens.id) {
                try {
                    val previewOut = OutputConfiguration(surface).apply { setPhysicalCameraId(lens.id) }
                    val jpegOut = OutputConfiguration(imageSurface).apply { setPhysicalCameraId(lens.id) }
                    val config = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        listOf(previewOut, jpegOut),
                        cameraExecutor,
                        callback
                    )
                    device.createCaptureSession(config)
                    return
                } catch (_: Exception) {
                }
            }
            @Suppress("DEPRECATION")
            device.createCaptureSession(listOf(surface, imageSurface), callback, mainHandler)
        } catch (e: Exception) {
            mainHandler.post { listener.onCameraError("Camera session: ${e.message}") }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun captureWithExtension(
        device: CameraDevice,
        session: CameraExtensionSession,
        targetSurface: Surface
    ) {
        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(targetSurface)
            set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, 0)
        }.build()

        session.capture(
            req,
            cameraExecutor,
            object : CameraExtensionSession.ExtensionCaptureCallback() {
                override fun onCaptureFailed(session: CameraExtensionSession, request: CaptureRequest) {
                    synchronized(this@CameraController) {
                        cancelTimeoutLocked()
                        captureInProgress = false
                        pendingFrames.clear()
                    }
                    mainHandler.post { listener.onCaptureFailed("Chụp Extension thất bại") }
                }
            }
        )
    }

    private fun captureWithStandard(
        device: CameraDevice,
        session: CameraCaptureSession,
        targetSurface: Surface,
        frameCount: Int
    ) {
        val chars = cameraManager.getCameraCharacteristics(device.id)
        val requests = List(frameCount) {
            device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(targetSurface)
                applyHighQualityIsp(this, chars)
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, 0)
            }.build()
        }

        val captureCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(
                session: CameraCaptureSession,
                request: CaptureRequest,
                failure: CaptureFailure
            ) {
                synchronized(this@CameraController) {
                    if (pendingFrames.isEmpty()) {
                        cancelTimeoutLocked()
                        captureInProgress = false
                        mainHandler.post { listener.onCaptureFailed("Chụp ảnh thất bại") }
                    }
                }
            }
        }

        if (requests.size > 1) {
            session.captureBurst(requests, captureCallback, mainHandler)
        } else {
            session.capture(requests[0], captureCallback, mainHandler)
        }
    }

    private fun applyHighQualityIsp(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)

        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        if (nrModes != null && CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in nrModes) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        }

        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        if (edgeModes != null && CameraMetadata.EDGE_MODE_HIGH_QUALITY in edgeModes) {
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        }

        val aberrationModes = chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES)
        if (aberrationModes != null && CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY in aberrationModes) {
            builder.set(
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
            )
        }

        val hotPixelModes = chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)
        if (hotPixelModes != null && CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY in hotPixelModes) {
            builder.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
        }

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (oisModes != null && CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }
    }

    private fun scheduleTimeoutGuard() {
        cancelTimeoutLocked()
        val timeout = Runnable {
            synchronized(this) {
                if (!captureInProgress) return@Runnable
                if (pendingFrames.isNotEmpty()) {
                    finishCaptureLocked()
                } else {
                    captureInProgress = false
                    mainHandler.post { listener.onCaptureFailed("Quá thời gian chờ ảnh từ cảm biến") }
                }
            }
        }
        captureTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 3000L)
    }

    private fun cancelTimeoutLocked() {
        captureTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        captureTimeoutRunnable = null
    }

    private fun finishCaptureLocked() {
        cancelTimeoutLocked()
        captureInProgress = false
        val framesCopy = pendingFrames.toList()
        pendingFrames.clear()
        val mode = activeMode
        mainHandler.post {
            listener.onCaptureFramesReady(framesCopy, mode)
        }
    }

    private fun computeMode(hasExtension: Boolean, aiLevel: AiEnhanceLevel): CapturePipelineMode = when {
        hasExtension -> CapturePipelineMode.COLOROS_EXTENSION
        aiLevel.toParams().useMultiFrameBurst -> CapturePipelineMode.MULTI_FRAME_BURST
        else -> CapturePipelineMode.STANDARD_HQ
    }

    private fun chooseBestPreviewSize(sizes: List<Size>): Size {
        return sizes.filter { it.width >= 1280 }
            .minByOrNull { abs(it.width.toFloat() / it.height - 1.78f) }
            ?: sizes.firstOrNull()
            ?: Size(1920, 1080)
    }

    private fun chooseLargestSize(sizes: List<Size>): Size {
        return sizes.maxByOrNull { it.width.toLong() * it.height } ?: Size(4000, 3000)
    }
}
