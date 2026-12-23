package com.example.gl

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import com.example.ui.DebugLogStore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Low-latency OpenGL ES 3.0 Live View renderer with triple-buffered [Bitmap] handoff.
 *
 * Designed for `GLSurfaceView.RENDERMODE_WHEN_DIRTY`:
 * - GPU draws strictly when a new decoded Nikon Z frame arrives (30–60fps, minimal battery drain).
 * - Uses `GLUtils.texSubImage2D` for zero-reallocation texture uploads after the first frame.
 * - Preserves exact camera aspect ratio (3:2, 16:9, etc.) via vertex shader `uScale` uniform.
 * - Structured with `#version 300 es` shaders ready for Phase 3 False Color / Peaking / Zebra / 3D LUT passes.
 */
class LiveViewRenderer(
    private val logger: DebugLogStore,
    private val requestRenderCallback: () -> Unit
) : GLSurfaceView.Renderer {

    private val frameLock = Any()

    // Triple-buffered bitmap slots:
    // - backBitmap: owned by IO decoder thread between acquireDecodeBitmap() and submitFrame()
    // - pendingBitmap: latest decoded frame awaiting GL pickup
    // - frontBitmap: owned by GL thread during texSubImage2D upload
    private var backBitmap: Bitmap? = null
    private var pendingBitmap: Bitmap? = null
    private var frontBitmap: Bitmap? = null
    private var hasPendingFrame = false
    private var hasUploadedFrame = false

    // OpenGL ES 3.0 handles (GL thread only)
    private var programId = 0
    private var textureId = 0
    private var vaoId = 0
    private var vboId = 0
    private var uScaleLocation = -1
    private var uTextureLocation = -1
    private var uTexelSizeLocation = -1
    private var uSharpnessLocation = -1

    /**
     * Real-time GPU Contrast-Adaptive Sharpening strength (0.0 = off, ~0.48 = crisp monitor look).
     * Eliminates bilinear softness when upscaling Nikon Z Live View onto phone OLED displays
     * without introducing white/black halos or CPU overhead.
     */
    @Volatile
    var sharpnessStrength: Float = DEFAULT_SHARPNESS

    private var surfaceWidth = 1
    private var surfaceHeight = 1
    private var textureWidth = 0
    private var textureHeight = 0

    // Fullscreen quad: [posX, posY, texU, texV] (V flipped for Android Bitmap top-left origin)
    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_DATA)
            position(0)
        }

    /**
     * Called on the PTP decoder thread (`Dispatchers.IO`) to obtain a reusable mutable ARGB_8888
     * [Bitmap] matching the incoming Live View JPEG dimensions.
     */
    fun acquireDecodeBitmap(width: Int, height: Int): Bitmap {
        val existing = backBitmap
        if (existing != null &&
            !existing.isRecycled &&
            existing.isMutable &&
            existing.width == width &&
            existing.height == height &&
            existing.config == Bitmap.Config.ARGB_8888
        ) {
            return existing
        }
        existing?.recycle()
        val fresh = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        backBitmap = fresh
        return fresh
    }

    /**
     * Hands a freshly decoded frame to the GL thread and triggers a dirty-mode render pass.
     */
    fun submitFrame(decoded: Bitmap) {
        synchronized(frameLock) {
            if (decoded !== backBitmap) {
                backBitmap?.recycle()
                backBitmap = decoded
            }
            // Swap back <-> pending so decoder immediately gets the previously recycled slot
            val oldPending = pendingBitmap
            pendingBitmap = backBitmap
            backBitmap = oldPending
            hasPendingFrame = true
        }
        requestRenderCallback()
    }

    /**
     * Clears the active Live View frame (returns monitor canvas to standby black).
     */
    fun clearFrame() {
        synchronized(frameLock) {
            hasPendingFrame = false
            hasUploadedFrame = false
        }
        requestRenderCallback()
    }

    /**
     * Releases all pooled Bitmaps when the Activity is permanently destroyed.
     */
    fun releaseBitmaps() {
        synchronized(frameLock) {
            backBitmap?.recycle()
            pendingBitmap?.recycle()
            frontBitmap?.recycle()
            backBitmap = null
            pendingBitmap = null
            frontBitmap = null
            hasPendingFrame = false
            hasUploadedFrame = false
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.035f, 0.043f, 0.055f, 1.0f) // #090B0E cinema obsidian

        // Reset texture dimensions in case EGL context was recreated after pause/resume
        textureWidth = 0
        textureHeight = 0

        val vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER_SRC)
        val fragmentShader = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_SRC)

        programId = GLES30.glCreateProgram()
        GLES30.glAttachShader(programId, vertexShader)
        GLES30.glAttachShader(programId, fragmentShader)
        GLES30.glLinkProgram(programId)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(programId, GLES30.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val err = GLES30.glGetProgramInfoLog(programId)
            GLES30.glDeleteProgram(programId)
            programId = 0
            logger.error("GLSL ES 3.0 program link failed: $err")
            return
        }

        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)

        uScaleLocation = GLES30.glGetUniformLocation(programId, "uScale")
        uTextureLocation = GLES30.glGetUniformLocation(programId, "uTexture")
        uTexelSizeLocation = GLES30.glGetUniformLocation(programId, "uTexelSize")
        uSharpnessLocation = GLES30.glGetUniformLocation(programId, "uSharpness")

        // Create VAO + VBO for zero-overhead draw calls
        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        vaoId = vaos[0]
        vboId = vbos[0]

        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        quadVertices.position(0)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            QUAD_DATA.size * 4,
            quadVertices,
            GLES30.GL_STATIC_DRAW
        )

        val strideBytes = 4 * 4
        // layout(location = 0) in vec2 aPosition
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, strideBytes, 0)
        // layout(location = 1) in vec2 aTexCoord
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, strideBytes, 2 * 4)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(0)

        // Create Live View 2D texture
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        val glVersion = GLES30.glGetString(GLES30.GL_VERSION) ?: "OpenGL ES 3.0"
        val glRenderer = GLES30.glGetString(GLES30.GL_RENDERER) ?: "GPU"
        logger.info("GL Ready: $glVersion ($glRenderer)")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (programId == 0 || textureId == 0) return

        var uploadBitmap: Bitmap? = null
        var shouldDraw: Boolean

        synchronized(frameLock) {
            if (hasPendingFrame && pendingBitmap != null) {
                val oldFront = frontBitmap
                frontBitmap = pendingBitmap
                pendingBitmap = oldFront
                hasPendingFrame = false
                hasUploadedFrame = true
                uploadBitmap = frontBitmap
            }
            shouldDraw = hasUploadedFrame
        }

        // Upload texture outside the lock so the USB decoder thread never blocks
        val bmp = uploadBitmap
        if (bmp != null && !bmp.isRecycled) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            if (bmp.width != textureWidth || bmp.height != textureHeight) {
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
                textureWidth = bmp.width
                textureHeight = bmp.height
            } else {
                GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bmp)
            }
        }

        if (!shouldDraw || textureWidth <= 0 || textureHeight <= 0) return

        // Fit camera frame cleanly inside landscape viewport without stretching
        val viewAspect = surfaceWidth.toFloat() / surfaceHeight.toFloat()
        val frameAspect = textureWidth.toFloat() / textureHeight.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (frameAspect > viewAspect) {
            scaleX = 1.0f
            scaleY = viewAspect / frameAspect
        } else {
            scaleX = frameAspect / viewAspect
            scaleY = 1.0f
        }

        GLES30.glUseProgram(programId)
        GLES30.glUniform2f(uScaleLocation, scaleX, scaleY)
        GLES30.glUniform2f(uTexelSizeLocation, 1.0f / textureWidth.toFloat(), 1.0f / textureHeight.toFloat())
        GLES30.glUniform1f(uSharpnessLocation, sharpnessStrength.coerceIn(0f, 1f))

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glUniform1i(uTextureLocation, 0)

        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val info = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            logger.error("GLSL compile error (type=$type): $info")
            throw RuntimeException("GLSL shader compile failed: $info")
        }
        return shader
    }

    companion object {
        private val QUAD_DATA = floatArrayOf(
            // X,    Y,    U,    V
            -1.0f, -1.0f, 0.0f, 1.0f, // Bottom-left
             1.0f, -1.0f, 1.0f, 1.0f, // Bottom-right
            -1.0f,  1.0f, 0.0f, 0.0f, // Top-left
             1.0f,  1.0f, 1.0f, 0.0f  // Top-right
        )

        private const val VERTEX_SHADER_SRC = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;

uniform vec2 uScale;
out vec2 vTexCoord;

void main() {
    gl_Position = vec4(aPosition * uScale, 0.0, 1.0);
    vTexCoord = aTexCoord;
}
"""

        const val DEFAULT_SHARPNESS = 0.48f

        private const val FRAGMENT_SHADER_SRC = """#version 300 es
precision highp float;

in vec2 vTexCoord;
uniform sampler2D uTexture;
uniform vec2 uTexelSize;
uniform float uSharpness;
out vec4 fragColor;

void main() {
    vec3 c = texture(uTexture, vTexCoord).rgb;
    if (uSharpness <= 0.001) {
        fragColor = vec4(c, 1.0);
        return;
    }

    // 5-tap Contrast-Adaptive Sharpening (CAS) with anti-ringing clamp
    vec3 n = texture(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y)).rgb;
    vec3 s = texture(uTexture, vTexCoord + vec2(0.0,  uTexelSize.y)).rgb;
    vec3 w = texture(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0)).rgb;
    vec3 e = texture(uTexture, vTexCoord + vec2( uTexelSize.x, 0.0)).rgb;

    vec3 minRGB = min(c, min(min(n, s), min(w, e)));
    vec3 maxRGB = max(c, max(max(n, s), max(w, e)));

    // Adaptive weight lowers sharpening on already extreme-contrast edges to prevent halos
    vec3 rcpMax = 1.0 / max(maxRGB, vec3(0.0001));
    vec3 amp = clamp(min(minRGB, 1.0 - maxRGB) * rcpMax, 0.0, 1.0);
    amp = sqrt(amp);

    vec3 weight = -amp * (uSharpness * 0.22);
    vec3 sharpened = (c + (n + s + w + e) * weight) / (1.0 + 4.0 * weight);
    fragColor = vec4(clamp(sharpened, 0.0, 1.0), 1.0);
}
"""
    }
}
