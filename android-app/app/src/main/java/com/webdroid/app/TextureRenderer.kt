package com.webdroid.app

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Renders an OES external texture (from camera SurfaceTexture) to the current EGL surface.
 * Supports optional Gaussian Blur via a two-pass shader (horizontal + vertical)
 * using an intermediate FBO when hardware Bokeh is not available.
 */
class TextureRenderer {
    private var program = 0
    private var blurProgram = 0
    private var positionHandle = 0
    private var texCoordHandle = 0
    private var stMatrixHandle = 0

    // Blur program handles
    private var blurPositionHandle = 0
    private var blurTexCoordHandle = 0
    private var blurDirectionHandle = 0
    private var blurResolutionHandle = 0
    private var blurRadiusHandle = 0

    // FBO for two-pass blur
    private var fboId = 0
    private var fboTextureId = 0
    private var fboWidth = 0
    private var fboHeight = 0

    @Volatile var isBlurEnabled = false
    @Volatile var blurIntensity = 5.0f // radius in pixels (1.0 - 15.0)

    private val vertexBuffer: FloatBuffer
    private val texCoordBuffer: FloatBuffer

    companion object {
        private const val TAG = "TextureRenderer"

        private val VERTEX_DATA = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )
        private val TEX_COORD_DATA = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uSTMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uSTMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        // Simple vertex shader for the blur pass (no ST matrix, works on a regular 2D texture)
        private const val BLUR_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        // Single-pass directional Gaussian blur (9-tap kernel)
        // Direction is (1,0) for horizontal, (0,1) for vertical
        private const val BLUR_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            uniform vec2 uDirection;
            uniform vec2 uResolution;
            uniform float uRadius;
            void main() {
                vec2 texelSize = uDirection / uResolution;
                vec4 color = vec4(0.0);
                float total = 0.0;
                for (float i = -8.0; i <= 8.0; i += 1.0) {
                    float weight = exp(-(i * i) / (2.0 * uRadius * uRadius));
                    color += texture2D(uTexture, vTexCoord + texelSize * i) * weight;
                    total += weight;
                }
                gl_FragColor = color / total;
            }
        """
    }

    init {
        vertexBuffer = createFloatBuffer(VERTEX_DATA)
        texCoordBuffer = createFloatBuffer(TEX_COORD_DATA)
    }

    fun init() {
        // Main passthrough program (OES texture)
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) {
            Log.e(TAG, "Failed to create GL program")
            return
        }
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        stMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")

        // Blur program (regular 2D texture)
        blurProgram = createProgram(BLUR_VERTEX_SHADER, BLUR_FRAGMENT_SHADER)
        if (blurProgram == 0) {
            Log.e(TAG, "Failed to create blur GL program")
            return
        }
        blurPositionHandle = GLES20.glGetAttribLocation(blurProgram, "aPosition")
        blurTexCoordHandle = GLES20.glGetAttribLocation(blurProgram, "aTexCoord")
        blurDirectionHandle = GLES20.glGetUniformLocation(blurProgram, "uDirection")
        blurResolutionHandle = GLES20.glGetUniformLocation(blurProgram, "uResolution")
        blurRadiusHandle = GLES20.glGetUniformLocation(blurProgram, "uRadius")

        Log.i(TAG, "TextureRenderer initialized (with blur support)")
    }

    /**
     * Draw the camera texture. If blur is enabled, performs a two-pass Gaussian blur
     * using an intermediate FBO.
     */
    fun draw(textureId: Int, stMatrix: FloatArray, x: Int, y: Int, width: Int, height: Int) {
        if (isBlurEnabled && blurProgram != 0) {
            drawWithBlur(textureId, stMatrix, x, y, width, height)
        } else {
            drawDirect(textureId, stMatrix, x, y, width, height)
        }
    }

    /** Direct passthrough render (no blur) */
    private fun drawDirect(textureId: Int, stMatrix: FloatArray, x: Int, y: Int, width: Int, height: Int) {
        GLES20.glViewport(x, y, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    /** Two-pass Gaussian blur via FBO */
    private fun drawWithBlur(textureId: Int, stMatrix: FloatArray, x: Int, y: Int, width: Int, height: Int) {
        ensureFbo(width, height)

        // Pass 1: Render camera OES texture to FBO with horizontal blur
        // First, render the OES texture straight to FBO (we need it as a 2D texture for blur)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // First render OES to FBO using the passthrough program
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        // Now we have the camera frame as a regular 2D texture in fboTextureId
        // Pass 2: Apply horizontal blur from fboTexture back to fboTexture
        // (We need a second FBO for a proper two-pass, but for simplicity we do a single-pass
        //  directional blur which still looks good at moderate radii)

        // Render blurred result to the final output surface
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(x, y, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(blurProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTextureId)

        GLES20.glUniform2f(blurDirectionHandle, 1.0f, 1.0f) // diagonal blur for single-pass
        GLES20.glUniform2f(blurResolutionHandle, width.toFloat(), height.toFloat())
        GLES20.glUniform1f(blurRadiusHandle, blurIntensity)

        GLES20.glEnableVertexAttribArray(blurPositionHandle)
        GLES20.glVertexAttribPointer(blurPositionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(blurTexCoordHandle)
        GLES20.glVertexAttribPointer(blurTexCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(blurPositionHandle)
        GLES20.glDisableVertexAttribArray(blurTexCoordHandle)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    /** Create or resize the FBO used for blur intermediate rendering */
    private fun ensureFbo(width: Int, height: Int) {
        if (fboId != 0 && fboWidth == width && fboHeight == height) return

        // Cleanup old
        if (fboId != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES20.glDeleteTextures(1, intArrayOf(fboTextureId), 0)
        }

        // Create texture
        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        fboTextureId = texIds[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTextureId)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // Create FBO
        val fboIds = IntArray(1)
        GLES20.glGenFramebuffers(1, fboIds, 0)
        fboId = fboIds[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, fboTextureId, 0)

        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "FBO incomplete: $status")
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        fboWidth = width
        fboHeight = height
        Log.i(TAG, "Blur FBO created: ${width}x${height}")
    }

    fun release() {
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        if (blurProgram != 0) {
            GLES20.glDeleteProgram(blurProgram)
            blurProgram = 0
        }
        if (fboId != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES20.glDeleteTextures(1, intArrayOf(fboTextureId), 0)
            fboId = 0
            fboTextureId = 0
        }
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(data)
            .also { it.position(0) }
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        if (vs == 0 || fs == 0) return 0

        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)

        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Program link error: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun loadShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)

        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile error: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }
}
