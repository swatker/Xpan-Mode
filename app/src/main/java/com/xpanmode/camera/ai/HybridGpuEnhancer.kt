package com.xpanmode.camera.ai

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import com.xpanmode.camera.model.AiEnhanceLevel
import com.xpanmode.camera.model.ColorFilter
import com.xpanmode.camera.model.EnhanceParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.min

/**
 * Offline OpenGL ES 3.0 tiled computational enhancer:
 * Pass 1: YCbCr Chroma Bilateral + Luma Edge-Preserving Bilateral denoise.
 * Pass 2: Adaptive detail sharpening + micro-contrast + tone curve + Xpan color profile.
 * Automatically falls back to CpuFallbackEnhancer if EGL/GLES3 initialization fails.
 */
class HybridGpuEnhancer : ImageEnhancer {
    override val name: String = "Hybrid GPU Enhancer (GLES 3.0)"
    private val fallback = CpuFallbackEnhancer()

    override fun enhance(source: Bitmap, level: AiEnhanceLevel, filter: ColorFilter): Bitmap {
        if (level == AiEnhanceLevel.OFF) {
            return CpuFallbackEnhancer.applyColorFilterOnly(source, filter)
        }
        return try {
            runGpuPipeline(source, level.toParams(), filter)
        } catch (_: Throwable) {
            fallback.enhance(source, level, filter)
        }
    }

    private fun runGpuPipeline(source: Bitmap, params: EnhanceParams, filter: ColorFilter): Bitmap {
        val srcBitmap = if (source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val egl = EglOffscreenSession()
        try {
            val maxTexArr = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
            val maxTex = if (maxTexArr[0] > 0) maxTexArr[0] else 2048
            val tileLimit = min(maxTex, 2048)
            val padding = 16

            val denoiseProgram = compileProgram(VERTEX_SHADER, DENOISE_FRAGMENT_SHADER)
            val sharpenProgram = compileProgram(VERTEX_SHADER, SHARPEN_FRAGMENT_SHADER)
            val vertexBuffer = createQuadBuffer()

            val fullW = srcBitmap.width
            val fullH = srcBitmap.height
            val outBitmap = Bitmap.createBitmap(fullW, fullH, Bitmap.Config.ARGB_8888)

            val tileMaxInner = (tileLimit - padding * 2).coerceAtLeast(512)
            try {
                var top = 0
                while (top < fullH) {
                    val innerH = min(tileMaxInner, fullH - top)
                    var left = 0
                    while (left < fullW) {
                        val innerW = min(tileMaxInner, fullW - left)
                        val padLeft = (left - padding).coerceAtLeast(0)
                        val padTop = (top - padding).coerceAtLeast(0)
                        val padRight = (left + innerW + padding).coerceAtMost(fullW)
                        val padBottom = (top + innerH + padding).coerceAtMost(fullH)
                        val tileW = padRight - padLeft
                        val tileH = padBottom - padTop

                        val tileSrc = Bitmap.createBitmap(srcBitmap, padLeft, padTop, tileW, tileH)
                        val processedTile = try {
                            processSingleTile(
                                egl,
                                tileSrc,
                                tileW,
                                tileH,
                                denoiseProgram,
                                sharpenProgram,
                                vertexBuffer,
                                params,
                                filter
                            )
                        } finally {
                            tileSrc.recycle()
                        }

                        val cropOffsetX = left - padLeft
                        val cropOffsetY = top - padTop
                        val pixels = IntArray(innerW * innerH)
                        processedTile.getPixels(pixels, 0, innerW, cropOffsetX, cropOffsetY, innerW, innerH)
                        processedTile.recycle()
                        outBitmap.setPixels(pixels, 0, innerW, left, top, innerW, innerH)

                        left += innerW
                    }
                    top += innerH
                }
            } finally {
                GLES20.glDeleteProgram(denoiseProgram)
                GLES20.glDeleteProgram(sharpenProgram)
            }
            return outBitmap
        } finally {
            egl.release()
            if (srcBitmap !== source) srcBitmap.recycle()
        }
    }

    private fun processSingleTile(
        egl: EglOffscreenSession,
        tile: Bitmap,
        w: Int,
        h: Int,
        denoiseProgram: Int,
        sharpenProgram: Int,
        quad: FloatBuffer,
        params: EnhanceParams,
        filter: ColorFilter
    ): Bitmap {
        egl.ensureSurfaceSize(w, h)
        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        val fbos = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)

        try {
            // Upload source tile texture
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
            configureTextureParams()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, tile, 0)

            // Intermediate FBO texture after denoise pass
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[1])
            configureTextureParams()
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbos[0])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, textures[1], 0
            )
            check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                "FBO incomplete"
            }

            // Pass 1 -> FBO
            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(denoiseProgram)
            bindQuadAttributes(denoiseProgram, quad)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
            GLES20.glUniform1i(GLES20.glGetUniformLocation(denoiseProgram, "uTexture"), 0)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(denoiseProgram, "uTexelSize"), 1f / w, 1f / h)
            GLES20.glUniform1f(GLES20.GL_GetUniformLocation(denoiseProgram, "uChromaDenoise"), params.chromaDenoise)
            GLES20.glUniform1f(GLES20.GL_GetUniformLocation(denoiseProgram, "uLumaDenoise"), params.lumaDenoise)
            GLES20.glUniform1f(GLES20.GL_GetUniformLocation(denoiseProgram, "uEdgeThreshold"), params.edgeThreshold)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2 -> Default Pbuffer surface
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(sharpenProgram)
            bindQuadAttributes(sharpenProgram, quad)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[1])
            GLES20.glUniform1i(GLES20.glGetUniformLocation(sharpenProgram, "uTexture"), 0)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(sharpenProgram, "uTexelSize"), 1f / w, 1f / h)
            GLES20.glUniform1f(GLES20.GL_GetUniformLocation(sharpenProgram, "uSharpen"), params.sharpenStrength)
            GLES20.glUniform1f(GLES20.GL_GetUniformLocation(sharpenProgram, "uMicroContrast"), params.microContrast)
            GLES20.glUniform1f(GLES20.GL_GetUniformLocation(sharpenProgram, "uShadowLift"), params.shadowLift)
            GLES20.glUniform1f(GLES20.GL_GetUniformLocation(sharpenProgram, "uHighlightCompress"), params.highlightCompress)
            GLES20.glUniform1i(GLES20.GL_GetUniformLocation(sharpenProgram, "uFilterMode"), filter.ordinal)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glFinish()

            val buffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
            buffer.rewind()
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                copyPixelsFromBuffer(buffer)
            }
        } finally {
            GLES20.glDeleteFramebuffers(1, fbos, 0)
            GLES20.glDeleteTextures(2, textures, 0)
        }
    }

    private fun configureTextureParams() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun bindQuadAttributes(program: Int, quad: FloatBuffer) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        quad.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, quad)
    }

    private fun createQuadBuffer(): FloatBuffer {
        val data = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(data)
            .apply { position(0) }
    }

    private fun compileProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw IllegalStateException("Program link failed: $log")
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed: $log")
        }
        return shader
    }

    private class EglOffscreenSession {
        private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val config: EGLConfig
        private val context: EGLContext
        private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var surfaceW = 0
        private var surfaceH = 0

        init {
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
            val attribList = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
                "eglChooseConfig GLES3 failed"
            }
            config = configs[0]!!
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
            ensureSurfaceSize(64, 64)
        }

        fun ensureSurfaceSize(w: Int, h: Int) {
            if (surface != EGL14.EGL_NO_SURFACE && surfaceW == w && surfaceH == h) return
            if (surface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surface)
            }
            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, w,
                EGL14.EGL_HEIGHT, h,
                EGL14.EGL_NONE
            )
            surface = EGL14.eglCreatePbufferSurface(display, config, pbufferAttribs, 0)
            check(surface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed ($w x $h)" }
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
            surfaceW = w
            surfaceH = h
        }

        fun release() {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
in vec2 aPosition;
in vec2 aTexCoord;
out vec2 vTexCoord;
void main() {
    vTexCoord = aTexCoord;
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
"""

        private const val DENOISE_FRAGMENT_SHADER = """#version 300 es
precision highp float;
uniform sampler2D uTexture;
uniform vec2 uTexelSize;
uniform float uChromaDenoise;
uniform float uLumaDenoise;
uniform float uEdgeThreshold;
in vec2 vTexCoord;
out vec4 fragColor;

vec3 rgbToYCbCr(vec3 c) {
    float y  =  0.2126 * c.r + 0.7152 * c.g + 0.0722 * c.b;
    float cb = -0.1146 * c.r - 0.3854 * c.g + 0.5000 * c.b;
    float cr =  0.5000 * c.r - 0.4542 * c.g - 0.0458 * c.b;
    return vec3(y, cb, cr);
}

vec3 yCbCrToRgb(vec3 ycc) {
    float r = ycc.x + 1.5748 * ycc.z;
    float g = ycc.x - 0.1873 * ycc.y - 0.4681 * ycc.z;
    float b = ycc.x + 1.8556 * ycc.y;
    return clamp(vec3(r, g, b), 0.0, 1.0);
}

void main() {
    vec4 centerSample = texture(uTexture, vTexCoord);
    vec3 centerYcc = rgbToYCbCr(centerSample.rgb);

    float lumaSum = centerYcc.x;
    float lumaWeightSum = 1.0;

    float cbSum = centerYcc.y;
    float crSum = centerYcc.z;
    float chromaWeightSum = 1.0;

    float edgeSigma = max(uEdgeThreshold, 0.02);
    float chromaSigma = max(uEdgeThreshold * 1.8, 0.05);

    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            if (dx == 0 && dy == 0) continue;
            vec2 offset = vec2(float(dx), float(dy)) * uTexelSize;
            vec3 nYcc = rgbToYCbCr(texture(uTexture, vTexCoord + offset).rgb);
            float dist2 = float(dx * dx + dy * dy);
            float spatialW = exp(-dist2 / 6.0);

            float dY = nYcc.x - centerYcc.x;
            float rangeLumaW = exp(-(dY * dY) / (2.0 * edgeSigma * edgeSigma));
            float wl = spatialW * rangeLumaW * uLumaDenoise * 0.65;
            lumaSum += nYcc.x * wl;
            lumaWeightSum += wl;

            // Strided chroma neighborhood suppresses color blotches cleanly
            vec2 cOffset = vec2(float(dx) * 2.0, float(dy) * 2.0) * uTexelSize;
            vec3 cYcc = rgbToYCbCr(texture(uTexture, vTexCoord + cOffset).rgb);
            float dcY = cYcc.x - centerYcc.x;
            float rangeChromaW = exp(-(dcY * dcY) / (2.0 * chromaSigma * chromaSigma));
            float wc = spatialW * rangeChromaW * uChromaDenoise * 1.1;
            cbSum += cYcc.y * wc;
            crSum += cYcc.z * wc;
            chromaWeightSum += wc;
        }
    }

    vec3 outYcc = vec3(
        lumaSum / lumaWeightSum,
        cbSum / chromaWeightSum,
        crSum / chromaWeightSum
    );
    fragColor = vec4(yCbCrToRgb(outYcc), centerSample.a);
}
"""

        private const val SHARPEN_FRAGMENT_SHADER = """#version 300 es
precision highp float;
uniform sampler2D uTexture;
uniform vec2 uTexelSize;
uniform float uSharpen;
uniform float uMicroContrast;
uniform float uShadowLift;
uniform float uHighlightCompress;
uniform int uFilterMode;
in vec2 vTexCoord;
out vec4 fragColor;

float luma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

vec3 applySaturation(vec3 c, float sat) {
    float l = luma(c);
    return mix(vec3(l), c, sat);
}

vec3 applyFilter(vec3 c, int mode) {
    if (mode == 0) {
        // NATURAL
        return clamp(applySaturation(c, 1.02), 0.0, 1.0);
    } else if (mode == 1) {
        // CLASSIC
        vec3 res = vec3(
            c.r * 1.10 + (3.0 / 255.0),
            c.g * 1.04 + (1.0 / 255.0),
            c.b * 0.94 + (2.0 / 255.0)
        );
        return clamp(res, 0.0, 1.0);
    } else if (mode == 2) {
        // VIVID
        return clamp(applySaturation(c, 1.22), 0.0, 1.0);
    } else {
        // BRIGHT
        vec3 res = c * 1.04 + vec3(8.0 / 255.0);
        return clamp(applySaturation(res, 0.96), 0.0, 1.0);
    }
}

void main() {
    vec4 centerSample = texture(uTexture, vTexCoord);
    vec3 c = centerSample.rgb;

    vec3 n  = texture(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y)).rgb;
    vec3 s  = texture(uTexture, vTexCoord + vec2(0.0,  uTexelSize.y)).rgb;
    vec3 w  = texture(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0)).rgb;
    vec3 e  = texture(uTexture, vTexCoord + vec2( uTexelSize.x, 0.0)).rgb;
    vec3 nw = texture(uTexture, vTexCoord + vec2(-uTexelSize.x, -uTexelSize.y)).rgb;
    vec3 ne = texture(uTexture, vTexCoord + vec2( uTexelSize.x, -uTexelSize.y)).rgb;
    vec3 sw = texture(uTexture, vTexCoord + vec2(-uTexelSize.x,  uTexelSize.y)).rgb;
    vec3 se = texture(uTexture, vTexCoord + vec2( uTexelSize.x,  uTexelSize.y)).rgb;

    vec3 blur3 = (c * 4.0 + (n + s + w + e) * 2.0 + (nw + ne + sw + se)) / 16.0;

    vec3 farN = texture(uTexture, vTexCoord + vec2(0.0, -2.5 * uTexelSize.y)).rgb;
    vec3 farS = texture(uTexture, vTexCoord + vec2(0.0,  2.5 * uTexelSize.y)).rgb;
    vec3 farW = texture(uTexture, vTexCoord + vec2(-2.5 * uTexelSize.x, 0.0)).rgb;
    vec3 farE = texture(uTexture, vTexCoord + vec2( 2.5 * uTexelSize.x, 0.0)).rgb;
    vec3 blur5 = (blur3 * 2.0 + farN + farS + farW + farE) / 6.0;

    // Sobel edge magnitude so flat skies/walls stay grain-free
    float gx = luma(ne + 2.0 * e + se) - luma(nw + 2.0 * w + sw);
    float gy = luma(sw + 2.0 * s + se) - luma(nw + 2.0 * n + ne);
    float localEdge = sqrt(gx * gx + gy * gy);
    float detailMask = smoothstep(0.015, 0.08, localEdge);

    vec3 highDetail = clamp(c - blur3, -0.18, 0.18);
    vec3 midDetail  = clamp(blur3 - blur5, -0.14, 0.14);

    vec3 enhanced = c + highDetail * (uSharpen * 1.15 * detailMask) + midDetail * (uMicroContrast * 0.85);

    // Gentle tone shaping (shadow lift & highlight roll-off)
    float y = luma(enhanced);
    float shadowFactor = (1.0 - smoothstep(0.0, 0.45, y)) * uShadowLift;
    float highlightFactor = smoothstep(0.60, 1.0, y) * uHighlightCompress;
    enhanced = clamp(enhanced + shadowFactor - highlightFactor, 0.0, 1.0);

    fragColor = vec4(applyFilter(enhanced, uFilterMode), centerSample.a);
}
"""
    }
}
