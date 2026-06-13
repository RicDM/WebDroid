package com.webdroid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Foreground Service that manages the camera and encoding pipeline.
 *
 * Architecture:
 *   CameraX Preview (with Bokeh or GPU Blur) → SurfaceTexture (OES texture)
 *       → EGL rendering → MediaCodec Surface input → H.265 → TCP → Desktop
 *       → EGL rendering → SurfaceView → Screen display
 *
 * Supports:
 *   - Multiple camera lenses (wide, ultra-wide, telephoto, front)
 *   - Hardware Bokeh (via CameraX Extensions) with GPU blur fallback
 *   - Dynamic resolution/FPS/bitrate control
 */
class CameraService : LifecycleService() {

    private val binder = LocalBinder()
    private val cameraEncoder = CameraEncoder()
    private var wakeLock: PowerManager.WakeLock? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null

    // Multi-camera support
    private var selectedCameraIndex = 0
    private var availableCameraInfoList: List<CameraInfo> = emptyList()

    // EGL pipeline (all accessed on glThread only)
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface? = null
    private var encoderEglSurface: EGLSurface? = null
    private var displayEglSurface: EGLSurface? = null
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var cameraOesTextureId = 0
    private var textureRenderer: TextureRenderer? = null
    private val stMatrix = FloatArray(16)
    @Volatile private var cameraRotationDegrees = 0
    @Volatile private var manualRotation = 0f
    @Volatile private var isMirrored = false

    private var displaySurface: Surface? = null
    @Volatile private var displayWidth = 1
    @Volatile private var displayHeight = 1
    @Volatile private var cameraWidth = 1920
    @Volatile private var cameraHeight = 1080

    // Blur mode tracking
    @Volatile private var isUsingGpuBlur = false
    @Volatile private var isBokehAvailableForCurrentCamera = false

    // Callbacks to notify the Activity
    var onCameraChanged: ((cameraLabel: String, resolution: String) -> Unit)? = null
        set(value) {
            field = value
            if (cameraWidth > 1 && cameraHeight > 1) {
                value?.invoke(getCameraLabel(), "${cameraWidth}x${cameraHeight}")
            }
        }
    var onBlurModeChanged: ((mode: String) -> Unit)? = null
    var onCamerasDiscovered: ((cameras: List<String>) -> Unit)? = null

    inner class LocalBinder : Binder() {
        fun getService(): CameraService = this@CameraService
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "CameraService created")
        loadSettings()
        
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, createNotification())
        acquireWakeLock()

        cameraEncoder.onClientConnected = {
            glHandler?.post {
                if (cameraWidth > 0 && cameraHeight > 0) {
                    cameraEncoder.setFps(targetFps)
                    val encoderSurface = cameraEncoder.initEncoder(cameraWidth, cameraHeight)
                    if (encoderSurface != null) {
                        destroyEglSurface(encoderEglSurface)
                        encoderEglSurface = createEglWindowSurface(encoderSurface)
                        Log.i(TAG, "Encoder EGL surface created for client connection")
                    }
                }
            }
        }

        cameraEncoder.onClientDisconnected = {
            glHandler?.post {
                destroyEglSurface(encoderEglSurface)
                encoderEglSurface = null
                Log.i(TAG, "Encoder EGL surface destroyed due to client disconnect")
            }
        }

        // Pre-initialize camera provider and extensions manager in parallel
        // This runs BEFORE SurfaceView is ready, saving startup time
        preInitializeCamera()

        // Pre-warm GL thread so it's ready when SurfaceView appears
        preWarmGlThread()

        lifecycleScope.launch {
            cameraEncoder.startServer()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP_SERVICE) {
            Log.i(TAG, "Stop service action received")
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "CameraService destroyed")
        releaseGl()
        cameraEncoder.stopServer()
        releaseWakeLock()
    }

    // ==================== Public API ====================

    fun setSurfaceView(surfaceView: SurfaceView) {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                Log.i(TAG, "Display surface created")
                displaySurface = holder.surface
                displayWidth = surfaceView.width.coerceAtLeast(1)
                displayHeight = surfaceView.height.coerceAtLeast(1)
                initGlPipeline()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                displayWidth = width.coerceAtLeast(1)
                displayHeight = height.coerceAtLeast(1)
                glHandler?.post {
                    recreateDisplayEglSurface(holder.surface)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                Log.i(TAG, "Display surface destroyed")
                glHandler?.post {
                    destroyEglSurface(displayEglSurface)
                    displayEglSurface = null
                }
                displaySurface = null
            }
        })
    }

    private var targetResolutionWidth = 1920
    private var targetResolutionHeight = 1080
    private var targetFps = 30
    private var isBokehEnabled = true
    var camera: androidx.camera.core.Camera? = null

    fun getSelectedCameraIndex(): Int = selectedCameraIndex

    fun getCameraLabel(): String {
        if (availableCameraInfoList.isEmpty()) return "Câmera"
        val info = availableCameraInfoList.getOrNull(selectedCameraIndex)
        return getCameraDisplayName(info, selectedCameraIndex)
    }

    /**
     * Returns a list of human-readable camera names for the UI.
     */
    fun getAvailableCameraNames(): List<String> {
        return availableCameraInfoList.mapIndexed { index, info ->
            getCameraDisplayName(info, index)
        }
    }

    /**
     * Select a specific camera by its index in the available cameras list.
     */
    fun selectCamera(index: Int) {
        if (index in availableCameraInfoList.indices && index != selectedCameraIndex) {
            selectedCameraIndex = index
            saveSettings()
            Log.i(TAG, "Switching to camera index $index")
            bindCameraUseCases()
        }
    }

    /**
     * Cycle to the next available camera (for the quick-switch button).
     */
    fun switchCamera() {
        if (availableCameraInfoList.isEmpty()) return
        val nextIndex = (selectedCameraIndex + 1) % availableCameraInfoList.size
        selectCamera(nextIndex)
    }

    fun rotateVideo() {
        manualRotation = (manualRotation + 90f) % 360f
        saveSettings()
        Log.i(TAG, "Manual rotation set to $manualRotation")
    }

    fun flipVideo() {
        isMirrored = !isMirrored
        saveSettings()
        Log.i(TAG, "Mirroring set to $isMirrored")
    }

    fun setTargetResolution(width: Int, height: Int) {
        if (targetResolutionWidth != width || targetResolutionHeight != height) {
            targetResolutionWidth = width
            targetResolutionHeight = height
            saveSettings()
            Log.i(TAG, "Changing resolution to ${width}x${height}")
            Handler(Looper.getMainLooper()).post { bindCameraUseCases() }
        }
    }

    fun setTargetFps(fps: Int) {
        if (targetFps != fps) {
            targetFps = fps
            saveSettings()
            Log.i(TAG, "Changing FPS to $fps")
            Handler(Looper.getMainLooper()).post { bindCameraUseCases() }
        }
    }

    fun setVideoBitrate(bitrate: Int) {
        cameraEncoder.setVideoBitrate(bitrate)
        getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
            .edit().putInt("videoBitrate", bitrate).apply()
    }

    fun setBokehEnabled(enabled: Boolean) {
        if (isBokehEnabled != enabled) {
            isBokehEnabled = enabled
            saveSettings()
            Log.i(TAG, "Bokeh/blur mode enabled: $enabled")
            Handler(Looper.getMainLooper()).post { bindCameraUseCases() }
        }
    }

    fun setBlurIntensity(intensity: Float) {
        val clamped = intensity.coerceIn(1f, 15f)
        glHandler?.post {
            textureRenderer?.blurIntensity = clamped
        }
        getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
            .edit().putFloat("blurIntensity", clamped).apply()
    }

    fun getTargetResolutionWidth() = targetResolutionWidth
    fun getTargetFps() = targetFps
    fun isBokehEnabled() = isBokehEnabled
    fun isUsingGpuBlur() = isUsingGpuBlur
    fun isBokehAvailable() = isBokehAvailableForCurrentCamera
    fun getBlurIntensity(): Float {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        return prefs.getFloat("blurIntensity", 5f)
    }
    fun getVideoBitrate(): Int {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        return prefs.getInt("videoBitrate", 15_000_000)
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        selectedCameraIndex = prefs.getInt("selectedCameraIndex", 0)
        manualRotation = prefs.getFloat("manualRotation", 0f)
        isMirrored = prefs.getBoolean("isMirrored", false)
        targetResolutionWidth = prefs.getInt("targetResolutionWidth", 1920)
        targetResolutionHeight = prefs.getInt("targetResolutionHeight", 1080)
        targetFps = prefs.getInt("targetFps", 30)
        isBokehEnabled = prefs.getBoolean("isBokehEnabled", true)
        
        val savedBitrate = prefs.getInt("videoBitrate", 15_000_000)
        cameraEncoder.setVideoBitrate(savedBitrate)
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        prefs.edit().apply {
            putInt("selectedCameraIndex", selectedCameraIndex)
            putFloat("manualRotation", manualRotation)
            putBoolean("isMirrored", isMirrored)
            putInt("targetResolutionWidth", targetResolutionWidth)
            putInt("targetResolutionHeight", targetResolutionHeight)
            putInt("targetFps", targetFps)
            putBoolean("isBokehEnabled", isBokehEnabled)
        }.apply()
    }

    // ==================== Pre-initialization (Speed Optimization) ====================

    /**
     * Pre-load CameraProvider and ExtensionsManager in parallel during onCreate(),
     * BEFORE the SurfaceView is even created. This eliminates the largest startup delay.
     */
    private fun preInitializeCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            cameraProvider = cameraProviderFuture.get()
            Log.i(TAG, "CameraProvider ready")

            // Discover all available cameras
            discoverCameras()

            // Load Extensions Manager in parallel (no artificial delay)
            val extFuture = ExtensionsManager.getInstanceAsync(this, cameraProvider!!)
            extFuture.addListener({
                extensionsManager = extFuture.get()
                Log.i(TAG, "ExtensionsManager ready")

                // If camera is already bound, rebind with extensions
                if (cameraSurface != null && isBokehEnabled) {
                    bindCameraUseCases()
                }
            }, ContextCompat.getMainExecutor(this))

            // If GL is already set up (SurfaceView was fast), bind camera now
            if (cameraSurface != null) {
                bindCameraUseCases()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Pre-warm the GL thread during onCreate() so it's immediately ready
     * when the SurfaceView appears.
     */
    private fun preWarmGlThread() {
        if (glThread != null) return
        glThread = HandlerThread("WebDroid-GL").also { it.start() }
        glHandler = Handler(glThread!!.looper)
        Log.i(TAG, "GL thread pre-warmed")
    }

    /**
     * Discover all available cameras and build the selection list.
     */
    private fun discoverCameras() {
        val provider = cameraProvider ?: return
        availableCameraInfoList = provider.availableCameraInfos
        Log.i(TAG, "Discovered ${availableCameraInfoList.size} cameras")

        // Validate saved index
        if (selectedCameraIndex >= availableCameraInfoList.size) {
            selectedCameraIndex = 0
        }

        // Notify UI
        val names = getAvailableCameraNames()
        Handler(Looper.getMainLooper()).post {
            onCamerasDiscovered?.invoke(names)
        }
    }

    /**
     * Generate a human-readable name for a camera lens.
     */
    private fun getCameraDisplayName(info: CameraInfo?, index: Int): String {
        if (info == null) return "Câmera $index"

        val facing = try {
            val lensFacing = info.lensFacing
            when (lensFacing) {
                CameraSelector.LENS_FACING_FRONT -> "Frontal"
                CameraSelector.LENS_FACING_BACK -> "Traseira"
                else -> "Câmera"
            }
        } catch (e: Exception) {
            "Câmera"
        }

        // Try to identify ultra-wide, wide, telephoto by intrinsic zoom ratio
        val zoomState = info.zoomState.value
        val minZoom = zoomState?.minZoomRatio ?: 1f

        val lensType = when {
            minZoom < 0.7f -> "Ultra-Wide"
            minZoom > 1.5f -> "Telephoto"
            else -> ""
        }

        return if (lensType.isNotEmpty()) {
            "$facing ($lensType)"
        } else {
            "$facing ${index + 1}"
        }
    }

    // ==================== EGL Pipeline ====================

    private fun initGlPipeline() {
        glHandler?.post {
            if (eglDisplay == null || eglDisplay == EGL14.EGL_NO_DISPLAY) {
                setupEgl()
                setupCameraTexture()
            } else {
                // EGL already set up, just recreate display surface
                displaySurface?.let { recreateDisplayEglSurface(it) }
            }

            // Bind camera on main thread (provider may already be ready)
            Handler(Looper.getMainLooper()).post {
                if (cameraProvider != null) {
                    bindCameraUseCases()
                }
                // else: preInitializeCamera() will call bindCameraUseCases() when ready
            }
        }
    }

    private fun setupEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            Log.e(TAG, "Unable to get EGL display")
            return
        }

        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0]!!

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)

        // Create a small pbuffer to make context current for initial GL setup
        val pbAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)

        // Initialize GL renderer (with blur support)
        val renderer = TextureRenderer()
        renderer.init()
        textureRenderer = renderer

        // Restore blur intensity from prefs
        renderer.blurIntensity = getBlurIntensity()

        // Create display EGL surface
        displaySurface?.let {
            displayEglSurface = createEglWindowSurface(it)
        }

        Log.i(TAG, "EGL pipeline initialized")
    }

    private fun setupCameraTexture() {
        // Create OES texture for camera
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraOesTextureId = textures[0]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraOesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        cameraSurfaceTexture = SurfaceTexture(cameraOesTextureId)
        cameraSurfaceTexture?.setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
        cameraSurface = Surface(cameraSurfaceTexture)

        Log.i(TAG, "Camera SurfaceTexture created (texture=$cameraOesTextureId)")
    }

    /**
     * Called on GL thread when a new camera frame is available.
     * Renders the frame to both the encoder surface and the display surface.
     */
    private fun onFrameAvailable() {
        val st = cameraSurfaceTexture ?: return
        val display = eglDisplay ?: return

        try {
            // Update the texture with the latest camera frame
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            // Apply CameraX's required rotation plus a -90 degree offset to counteract 
            // the SurfaceTexture's automatic rotation to portrait, keeping the image landscape.
            val finalRotation = cameraRotationDegrees - 90f + manualRotation
            android.opengl.Matrix.translateM(stMatrix, 0, 0.5f, 0.5f, 0f)
            android.opengl.Matrix.rotateM(stMatrix, 0, -finalRotation, 0f, 0f, 1f)
            if (isMirrored) {
                // Mirror horizontally across X axis
                android.opengl.Matrix.scaleM(stMatrix, 0, -1f, 1f, 1f)
            }
            android.opengl.Matrix.translateM(stMatrix, 0, -0.5f, -0.5f, 0f)

            // Render to encoder surface (if available)
            encoderEglSurface?.let { surface ->
                EGL14.eglMakeCurrent(display, surface, surface, eglContext)
                textureRenderer?.draw(cameraOesTextureId, stMatrix, 0, 0, cameraWidth, cameraHeight)
                EGLExt.eglPresentationTimeANDROID(display, surface, st.timestamp)
                EGL14.eglSwapBuffers(display, surface)
            }

            // Render to display surface (if available)
            displayEglSurface?.let { surface ->
                EGL14.eglMakeCurrent(display, surface, surface, eglContext)
                
                // Calculate letterboxed viewport to avoid distortion on the phone screen
                val viewRatio = displayWidth.toFloat() / displayHeight.coerceAtLeast(1)
                val camRatio = cameraWidth.toFloat() / cameraHeight.coerceAtLeast(1)
                
                var vpWidth = displayWidth
                var vpHeight = displayHeight
                var vpX = 0
                var vpY = 0

                if (viewRatio > camRatio) {
                    vpWidth = (displayHeight * camRatio).toInt()
                    vpX = (displayWidth - vpWidth) / 2
                } else {
                    vpHeight = (displayWidth / camRatio).toInt()
                    vpY = (displayHeight - vpHeight) / 2
                }

                textureRenderer?.draw(cameraOesTextureId, stMatrix, vpX, vpY, vpWidth, vpHeight)
                EGL14.eglSwapBuffers(display, surface)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error rendering frame", e)
        }
    }

    private fun createEglWindowSurface(surface: Surface): EGLSurface? {
        try {
            if (!surface.isValid) return null
            val attribs = intArrayOf(EGL14.EGL_NONE)
            val eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                Log.e(TAG, "Failed to create EGL window surface")
                return null
            }
            return eglSurface
        } catch (e: Exception) {
            Log.e(TAG, "Surface is invalid or already released", e)
            return null
        }
    }

    private fun recreateDisplayEglSurface(surface: Surface) {
        destroyEglSurface(displayEglSurface)
        displayEglSurface = createEglWindowSurface(surface)
    }

    private fun destroyEglSurface(surface: EGLSurface?) {
        if (surface != null && surface != EGL14.EGL_NO_SURFACE) {
            // Make pbuffer current before destroying
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, surface)
        }
    }

    private fun releaseGl() {
        glHandler?.post {
            try {
                textureRenderer?.release()
                cameraSurface?.release()
                cameraSurfaceTexture?.release()
                if (cameraOesTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(cameraOesTextureId), 0)
                }
                destroyEglSurface(encoderEglSurface)
                destroyEglSurface(displayEglSurface)
                destroyEglSurface(pbufferSurface)
                if (eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing GL", e)
            }
        }
        glThread?.quitSafely()
        try { glThread?.join(1000) } catch (_: Exception) {}
        glThread = null
        glHandler = null
    }

    // ==================== Camera Logic ====================

    private fun bindCameraUseCases() {
        val provider = cameraProvider ?: return

        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(targetResolutionWidth, targetResolutionHeight),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                )
            )
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .build()

        val previewBuilder = Preview.Builder()
            .setResolutionSelector(resolutionSelector)
            .setTargetRotation(android.view.Surface.ROTATION_90)
            
        // Use Camera2Interop to set the target FPS range
        val ext = androidx.camera.camera2.interop.Camera2Interop.Extender(previewBuilder)
        ext.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(targetFps, targetFps))

        val preview = previewBuilder.build()

        // Provide our SurfaceTexture as the preview surface.
        preview.setSurfaceProvider { request ->
            val resolution = request.resolution
            
            // Set SurfaceTexture buffer size to match camera raw resolution
            cameraSurfaceTexture?.setDefaultBufferSize(resolution.width, resolution.height)

            // Listen for transformation info
            request.setTransformationInfoListener(ContextCompat.getMainExecutor(this)) { info ->
                cameraWidth = resolution.width
                cameraHeight = resolution.height
                cameraRotationDegrees = info.rotationDegrees
                Log.i(TAG, "Camera active resolution: ${cameraWidth}x${cameraHeight} (Rot: ${info.rotationDegrees})")

                // Initialize encoder with landscape dimensions
                glHandler?.post {
                    cameraEncoder.setFps(targetFps)
                    val encoderSurface = cameraEncoder.initEncoder(cameraWidth, cameraHeight)
                    if (encoderSurface != null) {
                        destroyEglSurface(encoderEglSurface)
                        encoderEglSurface = createEglWindowSurface(encoderSurface)
                        Log.i(TAG, "Encoder EGL surface created for ${cameraWidth}x${cameraHeight} at $targetFps FPS")
                    }
                }

                // Notify UI
                Handler(Looper.getMainLooper()).post {
                    onCameraChanged?.invoke(getCameraLabel(), "${cameraWidth}x${cameraHeight}")
                }
            }

            // Provide our pre-created Surface to CameraX
            request.provideSurface(cameraSurface!!, ContextCompat.getMainExecutor(this)) { result ->
                Log.d(TAG, "Surface returned by CameraX: ${result.resultCode}")
            }
        }

        // Build camera selector from the selected camera info
        var cameraSelector = buildCameraSelector()

        // Check Bokeh availability for the current camera
        val extMgr = extensionsManager
        isBokehAvailableForCurrentCamera = extMgr != null &&
            extMgr.isExtensionAvailable(cameraSelector, ExtensionMode.BOKEH)

        if (isBokehEnabled && isBokehAvailableForCurrentCamera && extMgr != null) {
            // Use hardware Bokeh
            Log.i(TAG, "Bokeh (Portrait) mode available, using hardware")
            cameraSelector = extMgr.getExtensionEnabledCameraSelector(cameraSelector, ExtensionMode.BOKEH)
            isUsingGpuBlur = false
            glHandler?.post { textureRenderer?.isBlurEnabled = false }
        } else if (isBokehEnabled && !isBokehAvailableForCurrentCamera) {
            // Fallback to GPU blur
            Log.i(TAG, "Bokeh not available for this camera, using GPU blur fallback")
            isUsingGpuBlur = true
            glHandler?.post { textureRenderer?.isBlurEnabled = true }
        } else {
            // No blur
            Log.i(TAG, "Blur/Bokeh disabled")
            isUsingGpuBlur = false
            glHandler?.post { textureRenderer?.isBlurEnabled = false }
        }

        // Notify UI about blur mode
        Handler(Looper.getMainLooper()).post {
            val mode = when {
                isBokehEnabled && isBokehAvailableForCurrentCamera -> "Retrato (Hardware)"
                isBokehEnabled && isUsingGpuBlur -> "Desfoque (GPU)"
                else -> "Desativado"
            }
            onBlurModeChanged?.invoke(mode)
        }

        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, cameraSelector, preview)
            Log.i(TAG, "Camera bound: ${getCameraLabel()}")
        } catch (exc: Exception) {
            Log.e(TAG, "Use case binding failed", exc)
            // If binding fails (e.g., resolution not supported), try fallback
            if (targetResolutionWidth > 1280) {
                Log.w(TAG, "Retrying with lower resolution 1280x720")
                targetResolutionWidth = 1280
                targetResolutionHeight = 720
                bindCameraUseCases()
            }
        }
    }

    /**
     * Build a CameraSelector from the selected camera index.
     */
    private fun buildCameraSelector(): CameraSelector {
        if (availableCameraInfoList.isEmpty()) {
            return CameraSelector.DEFAULT_BACK_CAMERA
        }

        val selectedInfo = availableCameraInfoList.getOrNull(selectedCameraIndex)
        if (selectedInfo == null) {
            selectedCameraIndex = 0
            return CameraSelector.DEFAULT_BACK_CAMERA
        }

        return CameraSelector.Builder()
            .addCameraFilter { cameraInfos ->
                cameraInfos.filter { it == selectedInfo }
            }
            .build()
    }

    // ==================== Notification ====================

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "WebDroid Streaming",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the camera streaming active"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, CameraService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("WebDroid")
            .setContentText("Câmera ativa em segundo plano")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Encerrar", stopPendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    // ==================== WakeLock ====================

    private fun acquireWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WebDroid::StreamingLock")
        wakeLock?.acquire()
        Log.i(TAG, "WakeLock acquired")
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.i(TAG, "WakeLock released")
            }
        }
        wakeLock = null
    }

    companion object {
        private const val TAG = "CameraService"
        private const val CHANNEL_ID = "webdroid_streaming"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP_SERVICE = "com.webdroid.app.action.STOP_SERVICE"
    }
}
