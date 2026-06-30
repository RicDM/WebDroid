package com.webdroid.app

import android.graphics.Bitmap
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

class TextureRenderer {
    // Pipeline Program (Heavy)
    private var program = 0
    private var positionHandle = 0
    private var texCoordHandle = 0
    private var stMatrixHandle = 0
    
    // Uniforms
    private var lutTextureHandle = 0
    private var hasLutHandle = 0
    private var prevFrameHandle = 0
    private var texOffsetHandle = 0
    
    private var uTemperatureHandle = 0
    private var uTintHandle = 0
    private var uExposureHandle = 0
    private var uHighlightsHandle = 0
    private var uShadowsHandle = 0
    private var uSharpnessHandle = 0
    private var uSaturationHandle = 0
    
    // Copy Program (Light)
    private var copyProgram = 0
    private var copyPositionHandle = 0
    private var copyTexCoordHandle = 0
    private var copyTextureHandle = 0

    private val vertexBuffer: FloatBuffer
    private val texCoordBuffer: FloatBuffer
    private val flippedTexCoordBuffer: FloatBuffer // For FBO to screen

    private var currentLutTextureId = -1

    // FBOs for Temporal Ping-Pong
    private var fboA = IntArray(1)
    private var texA = IntArray(1)
    private var fboB = IntArray(1)
    private var texB = IntArray(1)
    private var useFboA = true
    private var fboWidth = -1
    private var fboHeight = -1
    private var isTemporalReady = false

    // State
    var temperature = 5000f
    var tint = 0f
    var exposure = 0f
    var highlights = 0f
    var shadows = 0f
    var sharpness = 0f
    var saturation = 0f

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
        // When drawing FBO to screen, OpenGL flips Y.
        private val FLIPPED_TEX_COORD_DATA = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uSTMatrix;
            varying vec2 vTexCoord;
            varying vec2 vFboTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uSTMatrix * aTexCoord).xy;
                vFboTexCoord = aTexCoord.xy;
            }
        """

        private const val COPY_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord.xy;
            }
        """

        private const val COPY_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            varying vec2 vFboTexCoord;
            
            uniform samplerExternalOES uTexture;
            uniform sampler2D uLUTTexture;
            uniform sampler2D uPrevFrame;
            
            uniform int uHasLUT;
            uniform vec2 uTexOffset;
            
            uniform float uTemperature;
            uniform float uTint;
            uniform float uExposure;
            uniform float uHighlights;
            uniform float uShadows;
            uniform float uSharpness;
            uniform float uSaturation;

            vec3 adjustWB(vec3 color, float temp, float tint) {
                float t = (temp - 5000.0) / 3000.0;
                color.r *= (1.0 + t * 0.2);
                color.b *= (1.0 - t * 0.2);
                color.g *= (1.0 + (tint / 100.0) * 0.1);
                return color;
            }

            vec3 rgb2hsv(vec3 c) {
                vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
                vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
                vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
                float d = q.x - min(q.w, q.y);
                float e = 1.0e-10;
                return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
            }

            vec3 hsv2rgb(vec3 c) {
                vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
                vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
                return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
            }

            vec3 applyLUT(vec3 color) {
                if (uHasLUT == 0) return color;
                
                float blueColor = color.b * 63.0;
                vec2 quad1;
                quad1.y = floor(floor(blueColor) / 8.0);
                quad1.x = floor(blueColor) - (quad1.y * 8.0);
                vec2 quad2;
                quad2.y = floor(ceil(blueColor) / 8.0);
                quad2.x = ceil(blueColor) - (quad2.y * 8.0);
                
                vec2 texPos1;
                texPos1.x = (quad1.x * 0.125) + 0.5/512.0 + ((0.125 - 1.0/512.0) * color.r);
                texPos1.y = (quad1.y * 0.125) + 0.5/512.0 + ((0.125 - 1.0/512.0) * color.g);
                vec2 texPos2;
                texPos2.x = (quad2.x * 0.125) + 0.5/512.0 + ((0.125 - 1.0/512.0) * color.r);
                texPos2.y = (quad2.y * 0.125) + 0.5/512.0 + ((0.125 - 1.0/512.0) * color.g);
                
                vec4 c1 = texture2D(uLUTTexture, texPos1);
                vec4 c2 = texture2D(uLUTTexture, texPos2);
                return mix(c1.rgb, c2.rgb, fract(blueColor));
            }

            void main() {
                // 1. Spatial Sharpness / Blur
                vec3 c = texture2D(uTexture, vTexCoord).rgb;
                vec3 c_up = texture2D(uTexture, vTexCoord + vec2(0.0, uTexOffset.y)).rgb;
                vec3 c_dn = texture2D(uTexture, vTexCoord - vec2(0.0, uTexOffset.y)).rgb;
                vec3 c_lt = texture2D(uTexture, vTexCoord - vec2(uTexOffset.x, 0.0)).rgb;
                vec3 c_rt = texture2D(uTexture, vTexCoord + vec2(uTexOffset.x, 0.0)).rgb;
                vec3 blur = (c + c_up + c_dn + c_lt + c_rt) / 5.0;
                
                float sharpAmt = uSharpness / 100.0;
                if (sharpAmt < 0.0) {
                    c = mix(c, blur, -sharpAmt);
                } else {
                    c = c + (c - blur) * sharpAmt;
                }
                
                // 2. White Balance & Exposure
                c = adjustWB(c, uTemperature, uTint);
                c = c * pow(2.0, uExposure);
                
                // 3. Highlights & Shadows
                float luma = dot(c, vec3(0.299, 0.587, 0.114));
                if (luma > 0.75 && uHighlights < 0.0) {
                    float factor = abs(uHighlights) / 100.0;
                    float excess = luma - 0.75;
                    float comp = excess * (1.0 - factor * 0.5);
                    c = c * ((0.75 + comp) / luma);
                }
                if (luma < 0.4 && uShadows > 0.0) {
                    float factor = uShadows / 100.0;
                    float lift = (0.4 - luma) * factor * 0.5;
                    c = c + lift;
                }

                // Global Saturation
                vec3 hsv = rgb2hsv(c);
                hsv.y = clamp(hsv.y * (1.0 + uSaturation / 100.0), 0.0, 1.0);
                c = hsv2rgb(hsv);
                
                // 4. LUT
                c = clamp(c, 0.0, 1.0);
                c = applyLUT(c);

                // 5. Skin Tone Protection & Vignette
                hsv = rgb2hsv(c);
                if (hsv.x > 0.0 && hsv.x < 0.12 && hsv.y > 0.15 && hsv.z > 0.15) {
                    hsv.y = min(hsv.y, 0.7);
                    c = hsv2rgb(hsv);
                }
                
                float dist = distance(vTexCoord, vec2(0.5, 0.5));
                float vFactor = smoothstep(0.4, 0.9, dist);
                vec3 bg = adjustWB(c, 4800.0, 0.0);
                vec3 bghsv = rgb2hsv(bg);
                bghsv.y *= 0.9;
                bg = hsv2rgb(bghsv);
                vec3 fg = (c - 0.5) * 1.05 + 0.5; // contrast +5%
                c = mix(fg, bg, vFactor);

                // 6. Temporal Stabilization
                vec3 prev = texture2D(uPrevFrame, vFboTexCoord).rgb;
                // if it's the very first frame, just use current
                if (prev.r == 0.0 && prev.g == 0.0 && prev.b == 0.0) {
                    prev = c;
                }
                c = mix(prev, c, 0.85);

                gl_FragColor = vec4(c, 1.0);
            }
        """
    }

    init {
        vertexBuffer = createFloatBuffer(VERTEX_DATA)
        texCoordBuffer = createFloatBuffer(TEX_COORD_DATA)
        flippedTexCoordBuffer = createFloatBuffer(FLIPPED_TEX_COORD_DATA)
    }

    fun init() {
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) return
        
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        stMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
        
        lutTextureHandle = GLES20.glGetUniformLocation(program, "uLUTTexture")
        hasLutHandle = GLES20.glGetUniformLocation(program, "uHasLUT")
        prevFrameHandle = GLES20.glGetUniformLocation(program, "uPrevFrame")
        texOffsetHandle = GLES20.glGetUniformLocation(program, "uTexOffset")
        
        uTemperatureHandle = GLES20.glGetUniformLocation(program, "uTemperature")
        uTintHandle = GLES20.glGetUniformLocation(program, "uTint")
        uExposureHandle = GLES20.glGetUniformLocation(program, "uExposure")
        uHighlightsHandle = GLES20.glGetUniformLocation(program, "uHighlights")
        uShadowsHandle = GLES20.glGetUniformLocation(program, "uShadows")
        uSharpnessHandle = GLES20.glGetUniformLocation(program, "uSharpness")
        uSaturationHandle = GLES20.glGetUniformLocation(program, "uSaturation")

        copyProgram = createProgram(COPY_VERTEX_SHADER, COPY_FRAGMENT_SHADER)
        if (copyProgram == 0) return
        
        copyPositionHandle = GLES20.glGetAttribLocation(copyProgram, "aPosition")
        copyTexCoordHandle = GLES20.glGetAttribLocation(copyProgram, "aTexCoord")
        copyTextureHandle = GLES20.glGetUniformLocation(copyProgram, "uTexture")
        
        Log.i(TAG, "TextureRenderer initialized")
    }

    private fun setupFBOs(width: Int, height: Int) {
        if (fboWidth == width && fboHeight == height) return
        
        releaseFBOs()
        
        fboWidth = width
        fboHeight = height
        isTemporalReady = false

        GLES20.glGenFramebuffers(1, fboA, 0)
        GLES20.glGenTextures(1, texA, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texA[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboA[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texA[0], 0)

        GLES20.glGenFramebuffers(1, fboB, 0)
        GLES20.glGenTextures(1, texB, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texB[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboB[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texB[0], 0)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun releaseFBOs() {
        if (fboA[0] != 0) {
            GLES20.glDeleteFramebuffers(1, fboA, 0)
            GLES20.glDeleteTextures(1, texA, 0)
            fboA[0] = 0; texA[0] = 0
        }
        if (fboB[0] != 0) {
            GLES20.glDeleteFramebuffers(1, fboB, 0)
            GLES20.glDeleteTextures(1, texB, 0)
            fboB[0] = 0; texB[0] = 0
        }
    }

    fun setLutBitmap(bitmap: Bitmap?) {
        if (currentLutTextureId != -1) {
            val textures = intArrayOf(currentLutTextureId)
            GLES20.glDeleteTextures(1, textures, 0)
            currentLutTextureId = -1
        }
        if (bitmap != null) {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            currentLutTextureId = textures[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currentLutTextureId)
            GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
            GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
            GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE.toFloat())
            GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE.toFloat())
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
    }

    fun processToFBO(textureId: Int, stMatrix: FloatArray, width: Int, height: Int) {
        setupFBOs(width, height)

        val targetFBO = if (useFboA) fboA[0] else fboB[0]
        val prevTex = if (useFboA) texB[0] else texA[0]

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFBO)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)

        // Camera Texture
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0)

        // LUT
        if (currentLutTextureId != -1) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currentLutTextureId)
            GLES20.glUniform1i(lutTextureHandle, 1)
            GLES20.glUniform1i(hasLutHandle, 1)
        } else {
            GLES20.glUniform1i(hasLutHandle, 0)
        }

        // Prev Frame
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex)
        GLES20.glUniform1i(prevFrameHandle, 2)

        GLES20.glUniform2f(texOffsetHandle, 1.0f / width, 1.0f / height)
        
        GLES20.glUniform1f(uTemperatureHandle, temperature)
        GLES20.glUniform1f(uTintHandle, tint)
        GLES20.glUniform1f(uExposureHandle, exposure)
        GLES20.glUniform1f(uHighlightsHandle, highlights)
        GLES20.glUniform1f(uShadowsHandle, shadows)
        GLES20.glUniform1f(uSharpnessHandle, sharpness)
        GLES20.glUniform1f(uSaturationHandle, saturation)

        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
        GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        isTemporalReady = true
        useFboA = !useFboA // Swap for next frame
    }

    fun drawFBO(x: Int, y: Int, width: Int, height: Int) {
        if (!isTemporalReady) return
        
        val currentTex = if (useFboA) texB[0] else texA[0] // Because we swapped at the end of processToFBO

        GLES20.glViewport(x, y, width, height)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(copyProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currentTex)
        GLES20.glUniform1i(copyTextureHandle, 0)

        GLES20.glEnableVertexAttribArray(copyPositionHandle)
        GLES20.glVertexAttribPointer(copyPositionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        
        GLES20.glEnableVertexAttribArray(copyTexCoordHandle)
        GLES20.glVertexAttribPointer(copyTexCoordHandle, 2, GLES20.GL_FLOAT, false, 0, flippedTexCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(copyPositionHandle)
        GLES20.glDisableVertexAttribArray(copyTexCoordHandle)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    fun release() {
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            GLES20.glDeleteProgram(copyProgram)
            program = 0
        }
        if (currentLutTextureId != -1) {
            val textures = intArrayOf(currentLutTextureId)
            GLES20.glDeleteTextures(1, textures, 0)
            currentLutTextureId = -1
        }
        releaseFBOs()
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        if (vertexShader == 0 || fragmentShader == 0) return 0

        val prog = GLES20.glCreateProgram()
        if (prog != 0) {
            GLES20.glAttachShader(prog, vertexShader)
            GLES20.glAttachShader(prog, fragmentShader)
            GLES20.glLinkProgram(prog)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] != GLES20.GL_TRUE) {
                Log.e(TAG, "Could not link program: ")
                Log.e(TAG, GLES20.glGetProgramInfoLog(prog))
                GLES20.glDeleteProgram(prog)
                return 0
            }
        }
        return prog
    }

    private fun loadShader(shaderType: Int, source: String): Int {
        var shader = GLES20.glCreateShader(shaderType)
        if (shader != 0) {
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                Log.e(TAG, "Could not compile shader $shaderType:")
                Log.e(TAG, GLES20.glGetShaderInfoLog(shader))
                GLES20.glDeleteShader(shader)
                shader = 0
            }
        }
        return shader
    }

    private fun createFloatBuffer(coords: FloatArray): FloatBuffer {
        val bb = ByteBuffer.allocateDirect(coords.size * 4)
        bb.order(ByteOrder.nativeOrder())
        val fb = bb.asFloatBuffer()
        fb.put(coords)
        fb.position(0)
        return fb
    }
}
