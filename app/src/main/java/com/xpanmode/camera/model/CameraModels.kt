package com.xpanmode.camera.model

data class EnhanceParams(
    val chromaDenoise: Float,
    val lumaDenoise: Float,
    val edgeThreshold: Float,
    val sharpenStrength: Float,
    val microContrast: Float,
    val shadowLift: Float,
    val highlightCompress: Float,
    val useMultiFrameBurst: Boolean,
    val burstFrameCount: Int
)

enum class AiEnhanceLevel(val label: String, val shortLabel: String) {
    OFF("AI: Tắt", "Tắt"),
    LIGHT("AI: Nhẹ", "Nhẹ"),
    STRONG("AI: Mạnh", "Mạnh");

    fun next(): AiEnhanceLevel = when (this) {
        OFF -> LIGHT
        LIGHT -> STRONG
        STRONG -> OFF
    }

    fun toParams(): EnhanceParams = when (this) {
        OFF -> EnhanceParams(
            chromaDenoise = 0f,
            lumaDenoise = 0f,
            edgeThreshold = 0f,
            sharpenStrength = 0f,
            microContrast = 0f,
            shadowLift = 0f,
            highlightCompress = 0f,
            useMultiFrameBurst = false,
            burstFrameCount = 1
        )
        LIGHT -> EnhanceParams(
            chromaDenoise = 0.65f,
            lumaDenoise = 0.35f,
            edgeThreshold = 0.08f,
            sharpenStrength = 0.45f,
            microContrast = 0.14f,
            shadowLift = 0.04f,
            highlightCompress = 0.05f,
            useMultiFrameBurst = false,
            burstFrameCount = 1
        )
        STRONG -> EnhanceParams(
            chromaDenoise = 0.90f,
            lumaDenoise = 0.68f,
            edgeThreshold = 0.12f,
            sharpenStrength = 0.78f,
            microContrast = 0.24f,
            shadowLift = 0.08f,
            highlightCompress = 0.10f,
            useMultiFrameBurst = true,
            burstFrameCount = 3
        )
    }

    companion object {
        fun fromName(name: String?): AiEnhanceLevel =
            values().firstOrNull { it.name == name } ?: LIGHT
    }
}

enum class ColorFilter(val title: String) {
    NATURAL("Hasselblad Natural"),
    CLASSIC("Leica Classic"),
    VIVID("Vivid"),
    BRIGHT("ZEISS Clear");

    companion object {
        fun fromName(name: String?): ColorFilter =
            values().firstOrNull { it.name == name } ?: NATURAL
    }
}

enum class CapturePipelineMode(val badge: String) {
    STANDARD_HQ("HQ"),
    COLOROS_EXTENSION("EXT"),
    MULTI_FRAME_BURST("BURST")
}
