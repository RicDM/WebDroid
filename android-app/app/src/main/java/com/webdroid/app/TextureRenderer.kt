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
    private var uTextureHandle = 0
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
    private var uGammaHandle = 0
    private var uBlackLevelHandle = 0
    private var uContrastHandle = 0
    private var uBrightnessHandle = 0
    private var uClarityHandle = 0
    private var uHueHandle = 0
    private var uVignetteHandle = 0
    private var uSkinSmoothingHandle = 0
    private var uDenoiseHandle = 0
    private var uVibranceHandle = 0
    private var uHasColorMixHandle = 0
    private var uMixHueHandle = 0
    private var uMixSatHandle = 0
    private var uMixLumHandle = 0
    private var uLogProfileHandle = 0
    private var uLogIntensityHandle = 0
    private var uLutIntensityHandle = 0
    
    // Copy Program (Light)
    private var copyProgram = 0
    private var copyPositionHandle = 0
    private var copyTexCoordHandle = 0
    private var copyTextureHandle = 0

    // Direct OES Passthrough Program (Zero-FBO fast path)
    private var directProgram = 0
    private var directPositionHandle = 0
    private var directTexCoordHandle = 0
    private var directStMatrixHandle = 0
    private var directTextureHandle = 0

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

    // State (written from TCP command thread, read on GL thread)
    @Volatile var temperature = 5000f
    @Volatile var tint = 0f
    @Volatile var exposure = 0f
    @Volatile var highlights = 0f
    @Volatile var shadows = 0f
    @Volatile var sharpness = 0f
    @Volatile var saturation = 0f
    @Volatile var gamma = 1.0f
    @Volatile var blackLevel = 0f
    @Volatile var contrast = 0f
    @Volatile var brightness = 0f
    @Volatile var clarity = 0f
    @Volatile var hue = 0f
    @Volatile var vignette = 0f
    @Volatile var skinSmoothing = 0f
    @Volatile var denoise = 0f
    @Volatile var vibrance = 0f
    @Volatile var logProfile = 0 // 0 = Rec.709 (Padrão), 1 = Samsung Galaxy Log, 2 = Apple Log, 3 = Xiaomi MasterCinema, 4 = Sony S-Log3
    @Volatile var logIntensity = 100f // 0f .. 100f
    @Volatile var lutIntensity = 100f // 0f .. 100f

    val mixHue = FloatArray(8)
    val mixSat = FloatArray(8)
    val mixLum = FloatArray(8)
    @Volatile var hasColorMix = false

    fun setColorMixHue(index: Int, value: Float) {
        if (index in 0..7) {
            mixHue[index] = value
            updateHasColorMix()
        }
    }

    fun setColorMixSat(index: Int, value: Float) {
        if (index in 0..7) {
            mixSat[index] = value
            updateHasColorMix()
        }
    }

    fun setColorMixLum(index: Int, value: Float) {
        if (index in 0..7) {
            mixLum[index] = value
            updateHasColorMix()
        }
    }

    fun resetColorMix() {
        for (i in 0..7) {
            mixHue[i] = 0f
            mixSat[i] = 0f
            mixLum[i] = 0f
        }
        hasColorMix = false
    }

    private fun updateHasColorMix() {
        hasColorMix = mixHue.any { it != 0f } || mixSat.any { it != 0f } || mixLum.any { it != 0f }
    }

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

        private const val DIRECT_OES_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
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
            uniform float uGamma;
            uniform float uBlackLevel;
            uniform float uContrast;
            uniform float uBrightness;
            uniform float uClarity;
            uniform float uHue;
            uniform float uVignette;
            uniform float uSkinSmoothing;
            uniform float uDenoise;
            uniform float uVibrance;
            uniform int uHasColorMix;
            uniform float uMixHue[8];
            uniform float uMixSat[8];
            uniform float uMixLum[8];
            uniform int uLogProfile;
            uniform float uLogIntensity;
            uniform float uLutIntensity;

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

            float getBandWeight(float h, float center, float width) {
                float dist = abs(h - center);
                dist = min(dist, 1.0 - dist);
                if (dist < width) {
                    float w = 1.0 - (dist / width);
                    return w * w * (3.0 - 2.0 * w);
                }
                return 0.0;
            }

            vec3 applyColorMix(vec3 hsv) {
                if (uHasColorMix == 0) return hsv;
                
                float w0 = getBandWeight(hsv.x, 0.0,     0.0833);
                float w1 = getBandWeight(hsv.x, 0.08333, 0.0833);
                float w2 = getBandWeight(hsv.x, 0.16667, 0.1100);
                float w3 = getBandWeight(hsv.x, 0.33333, 0.1400);
                float w4 = getBandWeight(hsv.x, 0.50000, 0.1200);
                float w5 = getBandWeight(hsv.x, 0.66667, 0.1200);
                float w6 = getBandWeight(hsv.x, 0.77778, 0.1000);
                float w7 = getBandWeight(hsv.x, 0.88889, 0.1000);

                float totalW = w0 + w1 + w2 + w3 + w4 + w5 + w6 + w7;
                if (totalW > 0.001) {
                    float dH = (w0*uMixHue[0] + w1*uMixHue[1] + w2*uMixHue[2] + w3*uMixHue[3] +
                                w4*uMixHue[4] + w5*uMixHue[5] + w6*uMixHue[6] + w7*uMixHue[7]) / totalW;
                    float dS = (w0*uMixSat[0] + w1*uMixSat[1] + w2*uMixSat[2] + w3*uMixSat[3] +
                                w4*uMixSat[4] + w5*uMixSat[5] + w6*uMixSat[6] + w7*uMixSat[7]) / totalW;
                    float dL = (w0*uMixLum[0] + w1*uMixLum[1] + w2*uMixLum[2] + w3*uMixLum[3] +
                                w4*uMixLum[4] + w5*uMixLum[5] + w6*uMixLum[6] + w7*uMixLum[7]) / totalW;

                    hsv.x = fract(hsv.x + (dH / 100.0) * 0.08333 + 1.0);
                    hsv.y = clamp(hsv.y * (1.0 + dS / 100.0), 0.0, 1.0);
                    hsv.z = clamp(hsv.z * (1.0 + (dL / 100.0) * 0.5), 0.0, 1.0);
                }
                return hsv;
            }

            // Samsung Galaxy Log (Perfil oficial Samsung Galaxy S22+ / S23 / S24 ISOCELL GN5)
            // Sombras abertas em 11% IRE, cinza médio em 43% IRE, altas luzes em 80% e saturação corrigida para 48%
            vec3 toSamsungLog(vec3 c) {
                vec3 logCurve = (log(c * vec3(6.5) + vec3(1.0)) / 2.014903) * vec3(0.69) + vec3(0.11);
                vec3 hsv = rgb2hsv(clamp(logCurve, 0.0, 1.0));
                hsv.y = clamp(hsv.y * 0.48, 0.0, 1.0);
                return clamp(hsv2rgb(hsv), 0.0, 1.0);
            }

            // Apple Log (Perfil oficial iPhone 15/16 Pro ProRes Log)
            // Sombras abertas em 12% IRE, curva flat suave e saturação pastel em ~52%
            vec3 toAppleLog(vec3 c) {
                vec3 logCurve = (log(c * vec3(5.0) + vec3(1.0)) / 1.791759) * vec3(0.66) + vec3(0.12);
                vec3 hsv = rgb2hsv(clamp(logCurve, 0.0, 1.0));
                hsv.y = clamp(hsv.y * 0.52, 0.0, 1.0);
                return clamp(hsv2rgb(hsv), 0.0, 1.0);
            }

            // Xiaomi MasterCinema Log (Perfil cinematográfico Xiaomi 13/14 Ultra)
            // Sombras em 14% IRE, transição linear e saturação flat em ~50%
            vec3 toXiaomiLog(vec3 c) {
                vec3 logCurve = (log(c * vec3(6.0) + vec3(1.0)) / 1.945910) * vec3(0.68) + vec3(0.14);
                vec3 hsv = rgb2hsv(clamp(logCurve, 0.0, 1.0));
                hsv.y = clamp(hsv.y * 0.50, 0.0, 1.0);
                return clamp(hsv2rgb(hsv), 0.0, 1.0);
            }

            // Sony S-Log3 (Perfil de câmeras de cinema Sony FX3 / A7SIII / Venice)
            // Sombras em 10% IRE, cinza médio em 41% IRE, altas luzes em 75% e saturação S-Gamut em ~54%
            vec3 toSonySLog3(vec3 c) {
                vec3 logCurve = (log(c * vec3(7.5) + vec3(1.0)) / 2.140066) * vec3(0.65) + vec3(0.10);
                vec3 hsv = rgb2hsv(clamp(logCurve, 0.0, 1.0));
                hsv.y = clamp(hsv.y * 0.54, 0.0, 1.0);
                return clamp(hsv2rgb(hsv), 0.0, 1.0);
            }

            void main() {
                vec3 c = texture2D(uTexture, vTexCoord).rgb;

                // 1. Nitidez Espacial (Óptica / Lente) - só lê vizinhos se nitidez ou suavização de pele estiverem ativos
                vec3 avgNeighbors = c;
                if (uSharpness != 0.0 || uSkinSmoothing > 0.0) {
                    vec2 offX = vec2(uTexOffset.x * 1.5, 0.0);
                    vec2 offY = vec2(0.0, uTexOffset.y * 1.5);
                    vec3 c_up = texture2D(uTexture, vTexCoord + offY).rgb;
                    vec3 c_dn = texture2D(uTexture, vTexCoord - offY).rgb;
                    vec3 c_lt = texture2D(uTexture, vTexCoord - offX).rgb;
                    vec3 c_rt = texture2D(uTexture, vTexCoord + offX).rgb;
                    avgNeighbors = (c_up + c_dn + c_lt + c_rt) * 0.25;

                    if (uSharpness > 0.0) {
                        vec3 edge = c - avgNeighbors;
                        float amount = (uSharpness / 100.0) * 3.0;
                        c = clamp(c + edge * amount, 0.0, 1.0);
                    } else if (uSharpness < 0.0) {
                        float amount = (-uSharpness / 100.0) * 0.75;
                        c = mix(c, avgNeighbors, amount);
                    }
                }
                
                // 2. Balanço de Branco & Exposição (Ajustes de luz óptica puros)
                if (uTemperature != 5000.0 || uTint != 0.0) {
                    c = adjustWB(c, uTemperature, uTint);
                }
                if (uExposure != 0.0) {
                    c = c * pow(2.0, uExposure);
                }

                // 3. PIPELINE DE COR: SE MODO LOG ESTIVER ATIVO, BYPASS COMPLETO DE MODIFICAÇÕES DE COR
                if (uLogProfile > 0 && uLogIntensity > 0.001) {
                    // Modo LOG Puro: Aplica a curva cinematográfica sem interferência de contraste/saturação/HSL
                    vec3 logC = c;
                    if (uLogProfile == 1) {
                        logC = toSamsungLog(c);
                    } else if (uLogProfile == 2) {
                        logC = toAppleLog(c);
                    } else if (uLogProfile == 3) {
                        logC = toXiaomiLog(c);
                    } else if (uLogProfile == 4) {
                        logC = toSonySLog3(c);
                    }
                    c = mix(c, logC, clamp(uLogIntensity, 0.0, 1.0));
                } else {
                    // Modo Normal (Rec.709): Ajustes manuais criativos ativos
                    if (uBrightness != 0.0) {
                        c = clamp(c + (uBrightness / 100.0) * 0.3, 0.0, 1.0);
                    }
                    
                    float luma = dot(c, vec3(0.299, 0.587, 0.114));
                    if (uHighlights != 0.0) {
                        float highWeight = smoothstep(0.4, 0.95, luma);
                        float hFactor = uHighlights / 100.0;
                        if (hFactor < 0.0) {
                            c = mix(c, c * (1.0 + hFactor * 0.5), highWeight);
                        } else {
                            c = mix(c, 1.0 - (1.0 - c) * (1.0 - hFactor * 0.5), highWeight);
                        }
                    }
                    if (uShadows != 0.0) {
                        float shadowWeight = 1.0 - smoothstep(0.05, 0.6, luma);
                        float sFactor = uShadows / 100.0;
                        if (sFactor > 0.0) {
                            c = mix(c, c + (1.0 - c) * sFactor * 0.45, shadowWeight);
                        } else {
                            c = mix(c, c * (1.0 + sFactor * 0.55), shadowWeight);
                        }
                    }
                    c = clamp(c, 0.0, 1.0);

                    if (uClarity != 0.0) {
                        float midWeight = 1.0 - 2.0 * abs(luma - 0.5);
                        if (midWeight > 0.0) {
                            c = clamp(c + (c - 0.5) * midWeight * (uClarity / 100.0) * 0.5, 0.0, 1.0);
                        }
                    }

                    if (uContrast != 0.0) {
                        float cFactor = 1.0 + (uContrast / 100.0);
                        c = clamp((c - 0.5) * cFactor + 0.5, 0.0, 1.0);
                    }

                    if (uSaturation != 0.0 || uHue != 0.0 || uVibrance != 0.0 || uHasColorMix != 0) {
                        vec3 hsv = rgb2hsv(c);
                        if (uHue != 0.0) hsv.x = fract(hsv.x + uHue / 360.0);
                        if (uHasColorMix != 0 && hsv.y > 0.02) hsv = applyColorMix(hsv);
                        if (uVibrance != 0.0) {
                            float vNorm = uVibrance / 100.0;
                            float skinDist = min(abs(hsv.x - 0.08), 1.0 - abs(hsv.x - 0.08));
                            float skinFactor = smoothstep(0.02, 0.09, skinDist);
                            float protectFactor = mix(0.4, 1.0, skinFactor);
                            if (vNorm > 0.0) {
                                float satBoost = vNorm * (1.0 - hsv.y) * protectFactor;
                                hsv.y = clamp(hsv.y * (1.0 + satBoost * 1.5), 0.0, 1.0);
                            } else {
                                hsv.y = clamp(hsv.y * (1.0 + vNorm), 0.0, 1.0);
                            }
                        }
                        if (uSaturation != 0.0) {
                            hsv.y = clamp(hsv.y * (1.0 + uSaturation / 100.0), 0.0, 1.0);
                        }
                        c = hsv2rgb(hsv);
                    }

                    if (uGamma != 1.0) {
                        c = pow(max(c, vec3(0.0)), vec3(1.0 / uGamma));
                    }
                    if (uBlackLevel != 0.0) {
                        float bl = uBlackLevel / 100.0;
                        c = c * (1.0 - bl) + bl;
                    }

                    if (uSkinSmoothing > 0.0) {
                        vec3 hsvSkin = rgb2hsv(c);
                        if (hsvSkin.x > 0.0 && hsvSkin.x < 0.12 && hsvSkin.y > 0.15 && hsvSkin.z > 0.2) {
                            float smoothFactor = (uSkinSmoothing / 100.0) * 0.65;
                            c = mix(c, avgNeighbors, smoothFactor);
                        }
                    }

                    if (uSaturation > 20.0) {
                        vec3 hsvProt = rgb2hsv(c);
                        if (hsvProt.x > 0.0 && hsvProt.x < 0.12 && hsvProt.y > 0.15 && hsvProt.z > 0.15) {
                            hsvProt.y = min(hsvProt.y, 0.7);
                            c = hsv2rgb(hsvProt);
                        }
                    }

                    if (uVignette > 0.0) {
                        float dist = distance(vFboTexCoord, vec2(0.5, 0.5));
                        if (dist > 0.3) {
                            float vFactor = smoothstep(0.3, 0.85, dist) * (uVignette / 100.0);
                            c = mix(c, c * 0.35, vFactor);
                        }
                    }
                }

                // 4. LUT 3D com controle de intensidade variável
                c = clamp(c, 0.0, 1.0);
                if (uHasLUT != 0 && uLutIntensity > 0.001) {
                    vec3 lutC = applyLUT(c);
                    c = mix(c, lutC, clamp(uLutIntensity, 0.0, 1.0));
                }

                // 5. Estabilização Temporal / Redução de Ruído (só lê FBO anterior se ativo)
                if (uDenoise > 0.0) {
                    vec3 prev = texture2D(uPrevFrame, vFboTexCoord).rgb;
                    if (prev.r == 0.0 && prev.g == 0.0 && prev.b == 0.0) {
                        prev = c;
                    }
                    float temporalBlend = mix(1.0, 0.70, clamp(uDenoise / 100.0, 0.0, 1.0));
                    c = mix(prev, c, temporalBlend);
                }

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
        uTextureHandle = GLES20.glGetUniformLocation(program, "uTexture")
        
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
        uGammaHandle = GLES20.glGetUniformLocation(program, "uGamma")
        uBlackLevelHandle = GLES20.glGetUniformLocation(program, "uBlackLevel")
        uContrastHandle = GLES20.glGetUniformLocation(program, "uContrast")
        uBrightnessHandle = GLES20.glGetUniformLocation(program, "uBrightness")
        uClarityHandle = GLES20.glGetUniformLocation(program, "uClarity")
        uHueHandle = GLES20.glGetUniformLocation(program, "uHue")
        uVignetteHandle = GLES20.glGetUniformLocation(program, "uVignette")
        uSkinSmoothingHandle = GLES20.glGetUniformLocation(program, "uSkinSmoothing")
        uDenoiseHandle = GLES20.glGetUniformLocation(program, "uDenoise")
        uVibranceHandle = GLES20.glGetUniformLocation(program, "uVibrance")
        uHasColorMixHandle = GLES20.glGetUniformLocation(program, "uHasColorMix")
        uMixHueHandle = GLES20.glGetUniformLocation(program, "uMixHue")
        uMixSatHandle = GLES20.glGetUniformLocation(program, "uMixSat")
        uMixLumHandle = GLES20.glGetUniformLocation(program, "uMixLum")
        uLogProfileHandle = GLES20.glGetUniformLocation(program, "uLogProfile")
        uLogIntensityHandle = GLES20.glGetUniformLocation(program, "uLogIntensity")
        uLutIntensityHandle = GLES20.glGetUniformLocation(program, "uLutIntensity")

        copyProgram = createProgram(COPY_VERTEX_SHADER, COPY_FRAGMENT_SHADER)
        if (copyProgram == 0) return
        
        copyPositionHandle = GLES20.glGetAttribLocation(copyProgram, "aPosition")
        copyTexCoordHandle = GLES20.glGetAttribLocation(copyProgram, "aTexCoord")
        copyTextureHandle = GLES20.glGetUniformLocation(copyProgram, "uTexture")

        directProgram = createProgram(VERTEX_SHADER, DIRECT_OES_FRAGMENT_SHADER)
        if (directProgram != 0) {
            directPositionHandle = GLES20.glGetAttribLocation(directProgram, "aPosition")
            directTexCoordHandle = GLES20.glGetAttribLocation(directProgram, "aTexCoord")
            directStMatrixHandle = GLES20.glGetUniformLocation(directProgram, "uSTMatrix")
            directTextureHandle = GLES20.glGetUniformLocation(directProgram, "uTexture")
        }
        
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

        GLES20.glUseProgram(program)

        // Camera Texture
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTextureHandle, 0)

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
        GLES20.glUniform1f(uGammaHandle, gamma)
        GLES20.glUniform1f(uBlackLevelHandle, blackLevel)
        GLES20.glUniform1f(uContrastHandle, contrast)
        GLES20.glUniform1f(uBrightnessHandle, brightness)
        GLES20.glUniform1f(uClarityHandle, clarity)
        GLES20.glUniform1f(uHueHandle, hue)
        GLES20.glUniform1f(uVignetteHandle, vignette)
        GLES20.glUniform1f(uSkinSmoothingHandle, skinSmoothing)
        GLES20.glUniform1f(uDenoiseHandle, denoise)
        GLES20.glUniform1f(uVibranceHandle, vibrance)
        GLES20.glUniform1i(uHasColorMixHandle, if (hasColorMix) 1 else 0)
        GLES20.glUniform1fv(uMixHueHandle, 8, mixHue, 0)
        GLES20.glUniform1fv(uMixSatHandle, 8, mixSat, 0)
        GLES20.glUniform1fv(uMixLumHandle, 8, mixLum, 0)
        GLES20.glUniform1i(uLogProfileHandle, logProfile)
        GLES20.glUniform1f(uLogIntensityHandle, logIntensity / 100.0f)
        GLES20.glUniform1f(uLutIntensityHandle, lutIntensity / 100.0f)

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

    /**
     * Returns true if any color grading, LUT, LOG curve, sharpness, or denoise
     * effect is active and requires the FBO shader pass.
     */
    fun hasActiveEffects(): Boolean {
        return currentLutTextureId != -1 && lutIntensity > 0.001f ||
            (logProfile > 0 && logIntensity > 0.001f) ||
            temperature != 5000f ||
            tint != 0f ||
            exposure != 0f ||
            highlights != 0f ||
            shadows != 0f ||
            sharpness != 0f ||
            saturation != 0f ||
            gamma != 1.0f ||
            blackLevel != 0f ||
            contrast != 0f ||
            brightness != 0f ||
            clarity != 0f ||
            hue != 0f ||
            vignette != 0f ||
            skinSmoothing > 0f ||
            denoise > 0f ||
            vibrance != 0f ||
            hasColorMix
    }

    /**
     * Lightweight passthrough that renders the camera OES texture directly to the
     * target EGL surface without allocating or reading an intermediate FBO.
     */
    fun drawDirectOES(textureId: Int, stMatrix: FloatArray, x: Int, y: Int, width: Int, height: Int) {
        if (directProgram == 0) return

        GLES20.glViewport(x, y, width, height)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(directProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(directTextureHandle, 0)

        GLES20.glEnableVertexAttribArray(directPositionHandle)
        GLES20.glVertexAttribPointer(directPositionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(directTexCoordHandle)
        GLES20.glVertexAttribPointer(directTexCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
        GLES20.glUniformMatrix4fv(directStMatrixHandle, 1, false, stMatrix, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(directPositionHandle)
        GLES20.glDisableVertexAttribArray(directTexCoordHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    fun release() {
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            GLES20.glDeleteProgram(copyProgram)
            if (directProgram != 0) {
                GLES20.glDeleteProgram(directProgram)
                directProgram = 0
            }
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
