package com.xpanmode.camera.ai

import android.graphics.Bitmap
import com.xpanmode.camera.model.AiEnhanceLevel
import com.xpanmode.camera.model.ColorFilter

/**
 * Standard offline image enhancer contract so additional neural network backends
 * (e.g. LiteRT / ONNX Runtime) can be plugged in without modifying capture or UI code.
 */
interface ImageEnhancer {
    val name: String
    fun enhance(source: Bitmap, level: AiEnhanceLevel, filter: ColorFilter): Bitmap
    fun release() {}
}
