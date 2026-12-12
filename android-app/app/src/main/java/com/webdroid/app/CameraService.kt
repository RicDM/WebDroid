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
import androidx.annotation.RequiresApi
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
import kotlinx.coroutines.Dispatchers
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
    var connectionListener: ((Boolean) -> Unit)? = null
    var isClientConnected: Boolean = false
        private set

    val isStreaming: Boolean
        get() = cameraEncoder.isStreaming || isClientConnected

    private val binder = LocalBinder()
    private val cameraEncoder = CameraEncoder()

    private var wakeLock: PowerManager.WakeLock? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var isThermalThrottling = false

    private var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null
    private var previewUseCase: Preview? = null

    // Multi-camera support
    private var selectedCameraIndex = 0
    data class CameraOption(
        val name: String,
        val logicalInfo: androidx.camera.core.CameraInfo,
        val physicalId: String? = null,
        val targetZoomRatio: Float? = null,
        val supports4K: Boolean = false
    )
    private var availableCameraOptions: List<CameraOption> = emptyList()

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
    var textureRenderer: TextureRenderer? = null
    private val stMatrix = FloatArray(16)
    @Volatile private var cameraRotationDegrees = 0
    @Volatile private var manualRotation = 0f
    @Volatile private var isMirrored = false
    @Volatile private var deviceRotation = android.view.Surface.ROTATION_90
    private var orientationEventListener: android.view.OrientationEventListener? = null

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

        cameraEncoder.commandListener = object : CameraEncoder.CommandListener {
            override fun onCommandReceived(command: String) {
                // E.g., CMD:SET_RES:1920:1080
                val parts = command.trim().split(":", limit = 4)
                if (parts.size >= 2 && parts[0] == "CMD") {
                    when (parts[1]) {
                        "SET_RES" -> {
                            if (parts.size == 4) {
                                val w = parts[2].toIntOrNull()
                                val h = parts[3].toIntOrNull()
                                if (w != null && h != null) {
                                    setTargetResolution(w, h)
                                }
                            }
                        }
                        "SET_FPS" -> {
                            if (parts.size == 3) {
                                val fps = parts[2].toIntOrNull()
                                if (fps != null) {
                                    setTargetFps(fps)
                                }
                            }
                        }
                        "SET_BITRATE" -> {
                            if (parts.size == 3) {
                                val level = parts[2].toIntOrNull()
                                if (level != null) {
                                    setVideoBitrateLevel(level)
                                }
                            }
                        }
                        "TOGGLE_BOKEH" -> {
                            setBokehEnabled(!isBokehEnabled())
                        }
                        "SET_LUT" -> {
                            if (parts.size == 3) {
                                val lutName = parts[2]
                                Handler(Looper.getMainLooper()).post { setLut(lutName) }
                            }
                        }
                        "SET_TEMP" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.temperature = it } }
                        "SET_TINT" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.tint = it } }
                        "SET_EXPOSURE" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.exposure = it } }
                        "SET_HIGHLIGHTS" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.highlights = it } }
                        "SET_SHADOWS" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.shadows = it } }
                        "SET_SHARPNESS" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.sharpness = it } }
                        "SET_SATURATION" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.saturation = it } }
                        "SET_GAMMA" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.gamma = it } }
                        "SET_BLACKLEVEL" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.blackLevel = it } }
                        "SET_CONTRAST" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.contrast = it } }
                        "SET_BRIGHTNESS" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.brightness = it } }
                        "SET_CLARITY" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.clarity = it } }
                        "SET_HUE" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.hue = it } }
                        "SET_VIGNETTE" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.vignette = it } }
                        "SET_SMOOTHING" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.skinSmoothing = it } }
                        "SET_DENOISE" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.denoise = it } }
                        "SET_VIBRANCE" -> { parts[2].toFloatOrNull()?.let { textureRenderer?.vibrance = it } }
                        "SET_LOG_PROFILE" -> {
                            parts[2].toIntOrNull()?.let {
                                textureRenderer?.logProfile = it
                                saveSettings()
                            }
                        }
                        "SET_LOG_INTENSITY" -> {
                            parts[2].toFloatOrNull()?.let {
                                textureRenderer?.logIntensity = it
                                saveSettings()
                            }
                        }
                        "SET_LUT_INTENSITY" -> {
                            parts[2].toFloatOrNull()?.let {
                                textureRenderer?.lutIntensity = it.coerceIn(0f, 100f)
                                saveSettings()
                            }
                        }
                        "RESET_COLOR_MIX" -> { textureRenderer?.resetColorMix() }
                        "SET_ZOOM" -> {
                            parts[2].toFloatOrNull()?.let { ratio ->
                                Handler(Looper.getMainLooper()).post { setZoomRatio(ratio) }
                            }
                        }
                        "IMPORT_CUBE" -> {
                            if (parts.size >= 4) {
                                val lutName = parts[2]
                                val base64Data = parts[3]
                                Thread {
                                    try {
                                        val bytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                                        val inputStream = java.io.ByteArrayInputStream(bytes)
                                        val bitmap = CubeParser.parseCubeAndGenerateBitmap(inputStream)
                                        if (bitmap != null) {
                                            val safeName = lutName.replace(".cube", "", ignoreCase = true).replace(".CUBE", "").replace(" ", "_")
                                            val file = java.io.File(filesDir, "lut_$safeName.png")
                                            val out = java.io.FileOutputStream(file)
                                            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                                            out.close()
                                            bitmap.recycle()
                                            Handler(Looper.getMainLooper()).post { 
                                                setLut(safeName)
                                            }
                                            val luts = getAvailableLuts().joinToString(";")
                                            cameraEncoder.sendCommandReply("REPLY:LUTS:${luts}")
                                            cameraEncoder.sendCommandReply("REPLY:CURRENT_LUT:${safeName}")
                                            Log.i(TAG, "LUT '$safeName' importado e aplicado com sucesso!")
                                        } else {
                                            Log.e(TAG, "CubeParser falhou ao processar '$lutName'")
                                            cameraEncoder.sendCommandReply("REPLY:ERROR:Falha ao converter .cube (formato incompatível)")
                                        }
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error importing CUBE via TCP", e)
                                        cameraEncoder.sendCommandReply("REPLY:ERROR:Erro ao importar LUT: ${e.message}")
                                    }
                                }.start()
                            }
                        }
                        "GET_CAMERAS" -> {
                            val names = getAvailableCameraNames().joinToString(";")
                            cameraEncoder.sendCommandReply("REPLY:CAMERAS:${names}")
                        }
                        "GET_LUTS" -> {
                            val luts = getAvailableLuts().joinToString(";")
                            cameraEncoder.sendCommandReply("REPLY:LUTS:${luts}")
                        }
                        "SET_CAMERA" -> {
                            if (parts.size == 3) {
                                val idx = parts[2].toIntOrNull()
                                if (idx != null) {
                                    Handler(Looper.getMainLooper()).post { selectCamera(idx) }
                                }
                            }
                        }
                        "QUIT_APP" -> {
                            Log.i(TAG, "QUIT_APP received from desktop. Closing app on phone...")
                            Handler(Looper.getMainLooper()).post {
                                try {
                                    MainActivity.instance?.finishAffinity()
                                } catch (_: Exception) {}
                                stopSelf()
                                android.os.Process.killProcess(android.os.Process.myPid())
                            }
                        }
                        else -> {
                            if (parts[1].startsWith("SET_MIX_HUE_")) {
                                val idx = parts[1].removePrefix("SET_MIX_HUE_").toIntOrNull()
                                val v = parts.getOrNull(2)?.toFloatOrNull()
                                if (idx != null && v != null && idx in 0..7) {
                                    textureRenderer?.setColorMixHue(idx, v)
                                }
                            } else if (parts[1].startsWith("SET_MIX_SAT_")) {
                                val idx = parts[1].removePrefix("SET_MIX_SAT_").toIntOrNull()
                                val v = parts.getOrNull(2)?.toFloatOrNull()
                                if (idx != null && v != null && idx in 0..7) {
                                    textureRenderer?.setColorMixSat(idx, v)
                                }
                            } else if (parts[1].startsWith("SET_MIX_LUM_")) {
                                val idx = parts[1].removePrefix("SET_MIX_LUM_").toIntOrNull()
                                val v = parts.getOrNull(2)?.toFloatOrNull()
                                if (idx != null && v != null && idx in 0..7) {
                                    textureRenderer?.setColorMixLum(idx, v)
                                }
                            }
                        }
                    }
                }
            }
        }

        super.onCreate()
        Log.i(TAG, "CameraService created")
        loadSettings()
        
        createNotificationChannel()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, 
                    createNotification(), 
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
            } else {
                startForeground(NOTIFICATION_ID, createNotification())
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start foreground with camera type: ${e.message}, trying fallback")
            try {
                startForeground(NOTIFICATION_ID, createNotification())
            } catch (e2: Exception) {
                Log.e(TAG, "Failed standard startForeground: ${e2.message}")
            }
        }
        acquireWakeLock()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
                handleThermalStatusChanged(status)
            }
            powerManager.addThermalStatusListener(thermalListener!!)
        }

        cameraEncoder.onClientConnected = {
            isClientConnected = true
            Handler(Looper.getMainLooper()).post { connectionListener?.invoke(true) }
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
            isClientConnected = false
            Handler(Looper.getMainLooper()).post { connectionListener?.invoke(false) }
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

        orientationEventListener = object : android.view.OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == android.view.OrientationEventListener.ORIENTATION_UNKNOWN) return
                val newRotation = when (orientation) {
                    in 45..134 -> android.view.Surface.ROTATION_270
                    in 225..314 -> android.view.Surface.ROTATION_90
                    else -> return // Ignore portrait modes
                }
                
                if (deviceRotation != newRotation) {
                    deviceRotation = newRotation
                    previewUseCase?.targetRotation = newRotation
                }
            }
        }
        orientationEventListener?.enable()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                cameraEncoder.startServer()
            } catch (e: Exception) {
                Log.e(TAG, "Error in cameraEncoder.startServer", e)
            }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                NetworkDiscovery.startDiscoveryResponder(applicationContext)
            } catch (e: Exception) {
                Log.e(TAG, "Error in NetworkDiscovery.startDiscoveryResponder", e)
            }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListener != null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            powerManager.removeThermalStatusListener(thermalListener!!)
        }
        orientationEventListener?.disable()
        releaseGl()
        cameraEncoder.stopServer()
        releaseWakeLock()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun handleThermalStatusChanged(status: Int) {
        Log.i(TAG, "Thermal status changed to: $status")
        when (status) {
            PowerManager.THERMAL_STATUS_SEVERE, PowerManager.THERMAL_STATUS_CRITICAL, PowerManager.THERMAL_STATUS_EMERGENCY -> {
                if (!isThermalThrottling) {
                    isThermalThrottling = true
                    Log.w(TAG, "Device is getting too hot! Throttling down FPS and Bitrate.")
                    // Fallback to 30 FPS and lowest bitrate to save device
                    if (targetFps > 30) {
                        setTargetFps(30)
                    }
                    if (bitrateLevel > 0) {
                        setVideoBitrateLevel(0)
                    }
                }
            }
            PowerManager.THERMAL_STATUS_NONE, PowerManager.THERMAL_STATUS_LIGHT -> {
                if (isThermalThrottling) {
                    isThermalThrottling = false
                    Log.i(TAG, "Device cooled down. Restoring settings from preferences.")
                    loadSettings()
                    Handler(Looper.getMainLooper()).post { bindCameraUseCases() }
                }
            }
        }
    }

    // ==================== Public API ====================

    private fun handleSurfaceCreated(surface: Surface, width: Int, height: Int) {
        if (displaySurface != null) return // Evita inicializar múltiplas vezes
        Log.i(TAG, "Display surface created")
        displaySurface = surface
        displayWidth = width.coerceAtLeast(1)
        displayHeight = height.coerceAtLeast(1)
        initGlPipeline()
    }

    fun setSurfaceView(surfaceView: SurfaceView) {
        val holder = surfaceView.holder
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                handleSurfaceCreated(holder.surface, surfaceView.width, surfaceView.height)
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

        // Correção do Bug Xiaomi: Se a Surface já estiver válida (criada antes do callback), inicializa imediatamente
        if (holder.surface != null && holder.surface.isValid) {
            Log.i(TAG, "Display surface is already valid, initializing immediately")
            handleSurfaceCreated(holder.surface, surfaceView.width, surfaceView.height)
        }
    }

    private var targetResolutionWidth = 1920
    private var targetResolutionHeight = 1080
    private var targetFps = 30
    private var isBokehEnabled = true
    private var bitrateLevel = 1
    private var currentLutName: String = "Nenhum"

    fun getAvailableLuts(): List<String> {
        val list = mutableListOf("Nenhum", "Cinematic", "P&B", "Quente")
        val files = filesDir.listFiles()
        if (files != null) {
            for (f in files) {
                if (f.name.startsWith("lut_") && f.name.endsWith(".png")) {
                    val lutName = f.name.removePrefix("lut_").removeSuffix(".png")
                    if (!list.contains(lutName)) {
                        list.add(lutName)
                    }
                }
            }
        }
        return list
    }

    fun setLut(lutName: String) {
        currentLutName = lutName
        getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
            .edit().putString("currentLutName", lutName).apply()
        
        glHandler?.post {
            val display = eglDisplay ?: return@post
            val context = eglContext ?: return@post
            val curSurface = displayEglSurface ?: encoderEglSurface ?: pbufferSurface ?: return@post
            EGL14.eglMakeCurrent(display, curSurface, curSurface, context)

            val resId = when (lutName) {
                "Neutral" -> R.drawable.lut_neutral
                "Cinematic" -> R.drawable.lut_cinematic
                "P&B" -> R.drawable.lut_bw
                "Quente" -> R.drawable.lut_warm
                else -> 0
            }
            if (resId != 0) {
                val options = android.graphics.BitmapFactory.Options()
                options.inScaled = false
                val bitmap = android.graphics.BitmapFactory.decodeResource(resources, resId, options)
                textureRenderer?.setLutBitmap(bitmap)
                bitmap?.recycle()
            } else if (lutName != "Nenhum") {
                val file = java.io.File(filesDir, "lut_$lutName.png")
                if (file.exists()) {
                    val options = android.graphics.BitmapFactory.Options()
                    options.inScaled = false
                    val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath, options)
                    textureRenderer?.setLutBitmap(bitmap)
                    bitmap?.recycle()
                } else {
                    textureRenderer?.setLutBitmap(null)
                }
            } else {
                textureRenderer?.setLutBitmap(null)
            }
        }
    }
    
    fun getCurrentLutName(): String = currentLutName

    fun getBitrateLevel(): Int = bitrateLevel
    var camera: androidx.camera.core.Camera? = null

    fun getSelectedCameraIndex(): Int = selectedCameraIndex

    fun getCameraLabel(): String {
        if (availableCameraOptions.isEmpty()) return "Câmera"
        val option = availableCameraOptions.getOrNull(selectedCameraIndex)
        return option?.name ?: "Câmera"
    }

    /**
     * Returns a list of human-readable camera names for the UI.
     */

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    fun getSupportedResolutions(): List<android.util.Size> {
        val option = availableCameraOptions.getOrNull(selectedCameraIndex) ?: return emptyList()
        val cam2Info = androidx.camera.camera2.interop.Camera2CameraInfo.from(option.logicalInfo)
        val map = cam2Info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        // We use ImageFormat.PRIVATE since CameraX uses that under the hood for Video/Preview usually
        val sizes = map?.getOutputSizes(android.graphics.ImageFormat.PRIVATE) ?: return emptyList()
        // Sort from lowest to highest
        return sizes.toList().sortedBy { it.width * it.height }
    }

    fun getSupportedFpsRanges(): List<android.util.Range<Int>> {
        val option = availableCameraOptions.getOrNull(selectedCameraIndex) ?: return emptyList()
        val cameraManager = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        
        try {
            val cam2Info = androidx.camera.camera2.interop.Camera2CameraInfo.from(option.logicalInfo)
            val logicalId = cam2Info.cameraId
            val idToQuery = option.physicalId ?: logicalId
            
            val chars = cameraManager.getCameraCharacteristics(idToQuery)
            val aeRanges = chars.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()
            
            // Extract unique ranges. If 60 is hidden in high speed, let's just add it manually if high speed supports it.
            val map = chars.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val highSpeedRanges = try {
                map?.highSpeedVideoFpsRanges?.toList() ?: emptyList()
            } catch (e: Exception) { emptyList() }
            
            val allRanges = mutableListOf<android.util.Range<Int>>()
            allRanges.addAll(aeRanges)
            allRanges.addAll(highSpeedRanges)
            
            return allRanges
        } catch (e: Exception) {
            Log.e(TAG, "Error getting fps ranges", e)
            return emptyList()
        }
    }

    fun getAvailableCameraNames(): List<String> {
        return availableCameraOptions.map { it.name }
    }

    /**
     * Select a specific camera by its index in the available cameras list.
     */
    fun selectCamera(index: Int) {
        if (index in availableCameraOptions.indices && index != selectedCameraIndex) {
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
        if (availableCameraOptions.isEmpty()) return
        val nextIndex = (selectedCameraIndex + 1) % availableCameraOptions.size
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

    fun setVideoBitrateLevel(level: Int) {
        bitrateLevel = level
        getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
            .edit().putInt("bitrateLevel", level).apply()
        Log.i(TAG, "Changing bitrate level to $level, restarting encoder...")
        Handler(Looper.getMainLooper()).post { bindCameraUseCases() }
    }
    
    fun doesCurrentCameraSupport4K(): Boolean {
        return availableCameraOptions.getOrNull(selectedCameraIndex)?.supports4K ?: false
    }

    fun setZoomRatio(ratio: Float) {
        camera?.cameraControl?.setZoomRatio(ratio)
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        prefs.edit().putFloat("zoom_cam_$selectedCameraIndex", ratio).apply()
        Log.i(TAG, "Zoom changed to $ratio")
    }
    
    fun getCurrentZoomRatio(): Float {
        return getSavedZoomRatioForCurrentCamera()
    }
    
    fun getCurrentEstimatedBitrateMbps(): Float {
        val bps = calculateOptimalBitrate(targetResolutionWidth, targetResolutionHeight, targetFps, bitrateLevel)
        return bps / 1_000_000f
    }
    
    private fun calculateOptimalBitrate(width: Int, height: Int, fps: Int, level: Int): Int {
        val pixelsPerSec = width * height * fps.toLong()
        
        // Base multipliers for HEVC (H.265)
        val multiplier = when (level) {
            0 -> 0.05f // Min
            1 -> 0.10f // Med
            else -> 0.25f // Max
        }
        
        var bitrate = (pixelsPerSec * multiplier).toInt()
        
        // Caps (to avoid absolute insanity on 4K Max)
        val maxCap = when (level) {
            0 -> 10_000_000
            1 -> 20_000_000
            else -> 50_000_000
        }
        if (bitrate > maxCap) bitrate = maxCap
        if (bitrate < 1_000_000) bitrate = 1_000_000 // floor 1mbps
        
        return bitrate
    }

    fun setBokehEnabled(enabled: Boolean) {
        if (isBokehEnabled != enabled) {
            isBokehEnabled = enabled
            saveSettings()
            Log.i(TAG, "Bokeh/blur mode enabled: $enabled")
            Handler(Looper.getMainLooper()).post { bindCameraUseCases() }
        }
    }

    fun isBokehEnabled() = isBokehEnabled
    fun isBokehAvailable() = isBokehAvailableForCurrentCamera

    fun getVideoBitrate(): Int {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        return prefs.getInt("videoBitrate", 15_000_000)
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        selectedCameraIndex = prefs.getInt("selectedCameraIndex", -1)
        manualRotation = prefs.getFloat("manualRotation", 0f)
        isMirrored = prefs.getBoolean("isMirrored", false)
        targetResolutionWidth = prefs.getInt("targetResolutionWidth", 1920)
        targetResolutionHeight = prefs.getInt("targetResolutionHeight", 1080)
        targetFps = prefs.getInt("targetFps", 30)
        isBokehEnabled = prefs.getBoolean("isBokehEnabled", true)
        currentLutName = prefs.getString("currentLutName", "Nenhum") ?: "Nenhum"
        
        val savedTemp = prefs.getFloat("temperature", 5000f)
        val savedTint = prefs.getFloat("tint", 0f)
        val savedExp = prefs.getFloat("exposure", 0f)
        val savedHigh = prefs.getFloat("highlights", 0f)
        val savedShad = prefs.getFloat("shadows", 0f)
        val savedSharp = prefs.getFloat("sharpness", 0f)
        val savedSat = prefs.getFloat("saturation", 0f)
        val savedGamma = prefs.getFloat("gamma", 1.0f)
        val savedBlack = prefs.getFloat("blackLevel", 0f)
        val savedContrast = prefs.getFloat("contrast", 0f)
        val savedBright = prefs.getFloat("brightness", 0f)
        val savedClarity = prefs.getFloat("clarity", 0f)
        val savedHue = prefs.getFloat("hue", 0f)
        val savedVignette = prefs.getFloat("vignette", 0f)
        val savedSmooth = prefs.getFloat("skinSmoothing", 0f)
        val savedDenoise = prefs.getFloat("denoise", 50f)
        val savedVibrance = prefs.getFloat("vibrance", 0f)
        
        // Se o renderer já existir, aplica. Se não, no init() será aplicado.
        textureRenderer?.let {
            it.temperature = savedTemp
            it.tint = savedTint
            it.exposure = savedExp
            it.highlights = savedHigh
            it.shadows = savedShad
            it.sharpness = savedSharp
            it.saturation = savedSat
            it.gamma = savedGamma
            it.blackLevel = savedBlack
            it.contrast = savedContrast
            it.brightness = savedBright
            it.clarity = savedClarity
            it.hue = savedHue
            it.vignette = savedVignette
            it.skinSmoothing = savedSmooth
            it.denoise = savedDenoise
            it.vibrance = savedVibrance
            it.logProfile = prefs.getInt("logProfile", 0)
            it.logIntensity = prefs.getFloat("logIntensity", 100f)
            it.lutIntensity = prefs.getFloat("lutIntensity", 100f)

            for (i in 0..7) {
                it.setColorMixHue(i, prefs.getFloat("mixHue_$i", 0f))
                it.setColorMixSat(i, prefs.getFloat("mixSat_$i", 0f))
                it.setColorMixLum(i, prefs.getFloat("mixLum_$i", 0f))
            }
        }
        
        val savedBitrate = prefs.getInt("videoBitrate", 15_000_000)
        cameraEncoder.setVideoBitrate(savedBitrate)
    }


    fun getSavedZoomRatioForCurrentCamera(): Float {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        return prefs.getFloat("zoom_ratio_$selectedCameraIndex", -1f)
    }

    fun saveZoomRatioForCurrentCamera(ratio: Float) {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        prefs.edit().putFloat("zoom_ratio_$selectedCameraIndex", ratio).apply()
    }


    fun getCurrentTargetResolutionWidth() = targetResolutionWidth
    fun getCurrentTargetResolutionHeight() = targetResolutionHeight
    fun getCurrentTargetFps() = targetFps

    fun getLogProfile(): Int = textureRenderer?.logProfile ?: 0
    fun setLogProfile(profile: Int) {
        textureRenderer?.logProfile = profile
        saveSettings()
    }
    fun getLogIntensity(): Float = textureRenderer?.logIntensity ?: 100f
    fun setLogIntensity(intensity: Float) {
        textureRenderer?.logIntensity = intensity
        saveSettings()
    }
    fun getLutIntensity(): Float = textureRenderer?.lutIntensity ?: 100f
    fun setLutIntensity(intensity: Float) {
        textureRenderer?.lutIntensity = intensity.coerceIn(0f, 100f)
        saveSettings()
    }

    fun saveSettings() {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        prefs.edit().apply {
            putInt("selectedCameraIndex", selectedCameraIndex)
            putFloat("manualRotation", manualRotation)
            putBoolean("isMirrored", isMirrored)
            putInt("targetResolutionWidth", targetResolutionWidth)
            putInt("targetResolutionHeight", targetResolutionHeight)
            putInt("targetFps", targetFps)
            putBoolean("isBokehEnabled", isBokehEnabled)
            textureRenderer?.let {
                putFloat("temperature", it.temperature)
                putFloat("tint", it.tint)
                putFloat("exposure", it.exposure)
                putFloat("highlights", it.highlights)
                putFloat("shadows", it.shadows)
                putFloat("sharpness", it.sharpness)
                putFloat("saturation", it.saturation)
                putFloat("gamma", it.gamma)
                putFloat("blackLevel", it.blackLevel)
                putFloat("contrast", it.contrast)
                putFloat("brightness", it.brightness)
                putFloat("clarity", it.clarity)
                putFloat("hue", it.hue)
                putFloat("vignette", it.vignette)
                putFloat("skinSmoothing", it.skinSmoothing)
                putFloat("denoise", it.denoise)
                putFloat("vibrance", it.vibrance)
                putInt("logProfile", it.logProfile)
                putFloat("logIntensity", it.logIntensity)
                putFloat("lutIntensity", it.lutIntensity)
                for (i in 0..7) {
                    putFloat("mixHue_$i", it.mixHue[i])
                    putFloat("mixSat_$i", it.mixSat[i])
                    putFloat("mixLum_$i", it.mixLum[i])
                }
            }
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

    fun startFocusAndMetering(x: Float, y: Float, width: Int, height: Int) {
        val cameraControl = camera?.cameraControl ?: return
        val factory = androidx.camera.core.SurfaceOrientedMeteringPointFactory(width.toFloat(), height.toFloat())
        val point = factory.createPoint(x, y)
        val action = androidx.camera.core.FocusMeteringAction.Builder(point, androidx.camera.core.FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        cameraControl.startFocusAndMetering(action)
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

    private fun check4KSupport(chars: android.hardware.camera2.CameraCharacteristics): Boolean {
        val map = chars.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
        return sizes?.any { it.width >= 3840 && it.height >= 2160 } ?: false
    }

    private fun discoverCameras() {
        val provider = cameraProvider ?: return
        val options = mutableListOf<CameraOption>()
        val cameraManager = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager

        provider.availableCameraInfos.forEach { logicalInfo ->
            val logicalFacing = try {
                when (logicalInfo.lensFacing) {
                    androidx.camera.core.CameraSelector.LENS_FACING_FRONT -> "Frontal"
                    androidx.camera.core.CameraSelector.LENS_FACING_BACK -> "Traseira"
                    else -> "Externa"
                }
            } catch (e: Exception) { "Câmera" }

            try {
                val camera2Info = androidx.camera.camera2.interop.Camera2CameraInfo.from(logicalInfo)
                val logicalId = camera2Info.cameraId
                
                val chars = cameraManager.getCameraCharacteristics(logicalId)
                val physicalIds = chars.physicalCameraIds

                // Add the logical camera itself
                val logicalSupports4K = check4KSupport(chars)
                options.add(CameraOption("$logicalFacing Wide (Principal 1x)", logicalInfo, null, 1.0f, logicalSupports4K))

                if (physicalIds.isNotEmpty()) {
                    for (physId in physicalIds) {
                        val physChars = cameraManager.getCameraCharacteristics(physId)
                        val focalLengths = physChars.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        var lensType = "Lente $physId"
                        var zoomRatio = 1.0f
                        
                        if (focalLengths != null && focalLengths.isNotEmpty()) {
                            val fl = focalLengths[0]
                            when {
                                fl < 3.0f -> {
                                    lensType = "Ultrawide (0.6x)"
                                    zoomRatio = 0.6f
                                }
                                fl > 6.0f -> {
                                    lensType = "Telephoto (3x)"
                                    zoomRatio = 3.0f
                                }
                                else -> {
                                    lensType = "Wide (Principal 1x)"
                                    zoomRatio = 1.0f
                                }
                            }
                        }
                        val physSupports4K = check4KSupport(physChars)
                        options.add(CameraOption("$logicalFacing $lensType", logicalInfo, physId, zoomRatio, physSupports4K))
                    }
                }
            } catch (e: Exception) {
                options.add(CameraOption(logicalFacing, logicalInfo, null))
            }
        }

        availableCameraOptions = options
        Log.i(TAG, "Discovered ${availableCameraOptions.size} camera options")

        // Define a câmera Traseira Wide (Principal 1x) como padrão
        if (selectedCameraIndex < 0 || selectedCameraIndex >= availableCameraOptions.size) {
            val wideIdx = availableCameraOptions.indexOfFirst { opt ->
                opt.logicalInfo.lensFacing == androidx.camera.core.CameraSelector.LENS_FACING_BACK &&
                opt.name.contains("Wide", ignoreCase = true) &&
                !opt.name.contains("Ultrawide", ignoreCase = true)
            }
            selectedCameraIndex = if (wideIdx != -1) wideIdx else 0
        }

        // Notify UI
        val names = getAvailableCameraNames()
        cameraEncoder.sendCommandReply("REPLY:CAMERAS:${names.joinToString(";")}")
        Handler(Looper.getMainLooper()).post {
            onCamerasDiscovered?.invoke(names)
        }
    }

    /**
     * Generate a human-readable name for a camera lens.
     */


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

        var configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 10,
            EGL14.EGL_GREEN_SIZE, 10,
            EGL14.EGL_BLUE_SIZE, 10,
            EGL14.EGL_ALPHA_SIZE, 2,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)

        if (numConfigs[0] == 0) {
            Log.w(TAG, "10-bit EGL config failed, falling back to 8-bit")
            configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        }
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
        
        // Restore loaded settings to the new renderer
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        renderer.temperature = prefs.getFloat("temperature", 5000f)
        renderer.tint = prefs.getFloat("tint", 0f)
        renderer.exposure = prefs.getFloat("exposure", 0f)
        renderer.highlights = prefs.getFloat("highlights", 0f)
        renderer.shadows = prefs.getFloat("shadows", 0f)
        renderer.sharpness = prefs.getFloat("sharpness", 0f)
        renderer.saturation = prefs.getFloat("saturation", 0f)
        renderer.gamma = prefs.getFloat("gamma", 1.0f)
        renderer.blackLevel = prefs.getFloat("blackLevel", 0f)
        renderer.contrast = prefs.getFloat("contrast", 0f)
        renderer.brightness = prefs.getFloat("brightness", 0f)
        renderer.clarity = prefs.getFloat("clarity", 0f)
        renderer.hue = prefs.getFloat("hue", 0f)
        renderer.vignette = prefs.getFloat("vignette", 0f)
        renderer.skinSmoothing = prefs.getFloat("skinSmoothing", 0f)
        renderer.denoise = prefs.getFloat("denoise", 50f)
        
        // Load initial LUT
        setLut(currentLutName)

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
        val context = eglContext ?: return

        try {
            // ALWAYS make a valid EGL surface current BEFORE calling updateTexImage()!
            val currentSurface = displayEglSurface ?: encoderEglSurface ?: pbufferSurface ?: return
            if (!EGL14.eglMakeCurrent(display, currentSurface, currentSurface, context)) {
                return
            }

            // ALWAYS drain the latest frame so the Camera HAL buffer queue never blocks!
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            if (cameraWidth <= 0 || cameraHeight <= 0) {
                return
            }

            if (encoderEglSurface == null && displayEglSurface == null) {
                return
            }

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

            // Apply the heavy GLSL pipeline and temporal stabilization ONCE per frame into an FBO
            if (encoderEglSurface != null) {
                EGL14.eglMakeCurrent(display, encoderEglSurface, encoderEglSurface, context)
            } else if (displayEglSurface != null) {
                EGL14.eglMakeCurrent(display, displayEglSurface, displayEglSurface, context)
            }
            textureRenderer?.processToFBO(cameraOesTextureId, stMatrix, cameraWidth, cameraHeight)

            // Render to encoder surface (if available)
            encoderEglSurface?.let { surface ->
                EGL14.eglMakeCurrent(display, surface, surface, context)
                textureRenderer?.drawFBO(0, 0, cameraWidth, cameraHeight)
                EGLExt.eglPresentationTimeANDROID(display, surface, st.timestamp)
                EGL14.eglSwapBuffers(display, surface)
            }

            // Render to display surface (if available)
            displayEglSurface?.let { surface ->
                EGL14.eglMakeCurrent(display, surface, surface, context)
                
                val camRatio = cameraWidth.toFloat() / cameraHeight.toFloat()
                val viewRatio = displayWidth.toFloat() / displayHeight.toFloat()
                var vpX = 0
                var vpY = 0
                var vpWidth = displayWidth
                var vpHeight = displayHeight

                if (viewRatio > camRatio) {
                    vpWidth = (displayHeight * camRatio).toInt()
                    vpX = (displayWidth - vpWidth) / 2
                } else {
                    vpHeight = (displayWidth / camRatio).toInt()
                    vpY = (displayHeight - vpHeight) / 2
                }

                textureRenderer?.drawFBO(vpX, vpY, vpWidth, vpHeight)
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
            .setTargetRotation(deviceRotation)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                // To safely use HDR, we must query supported ranges first. 
                // Forcing it can cause bindToLifecycle to throw IllegalArgumentException.
                // previewBuilder.setDynamicRange(androidx.camera.core.DynamicRange.HLG_10_BIT)
                Log.i(TAG, "HDR 10-bit dynamic range request disabled for compatibility")
            } catch (e: Exception) {
                Log.w(TAG, "Dynamic range HLG_10_BIT not supported or failed: ${e.message}")
            }
        }
            
        // Use Camera2Interop to set the target FPS range
        val ext = androidx.camera.camera2.interop.Camera2Interop.Extender(previewBuilder)
        ext.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(targetFps, targetFps))

        val preview = previewBuilder.build()
        previewUseCase = preview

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
        } else {
            // No blur
            Log.i(TAG, "Blur/Bokeh disabled")
        }

        // Notify UI about blur mode
        Handler(Looper.getMainLooper()).post {
            val mode = when {
                isBokehEnabled && isBokehAvailableForCurrentCamera -> "Retrato (Hardware)"
                else -> "Desativado"
            }
            onBlurModeChanged?.invoke(mode)
        }

        try {
            provider.unbindAll()
            val newCamera = provider.bindToLifecycle(this, cameraSelector, preview)
            camera = newCamera
            Log.i(TAG, "Camera bound: ${getCameraLabel()}")
            
            val savedZoom = getSavedZoomRatioForCurrentCamera()
            if (savedZoom > 0f) {
                newCamera.cameraControl.setZoomRatio(savedZoom)
                Log.i(TAG, "Applied saved user zoom ratio: $savedZoom")
            } else {
                val isXiaomi = android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)
                if (isXiaomi) {
                    val selectedOption = availableCameraOptions.getOrNull(selectedCameraIndex)
                    if (selectedOption?.targetZoomRatio != null) {
                        newCamera.cameraControl.setZoomRatio(selectedOption.targetZoomRatio)
                        Log.i(TAG, "Xiaomi detected: Applied forced zoom ratio: ${selectedOption.targetZoomRatio}")
                    }
                }
            }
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
        if (availableCameraOptions.isEmpty()) {
            return CameraSelector.DEFAULT_BACK_CAMERA
        }

        val selectedOption = availableCameraOptions.getOrNull(selectedCameraIndex)
        if (selectedOption == null) {
            selectedCameraIndex = 0
            return CameraSelector.DEFAULT_BACK_CAMERA
        }

        val builder = CameraSelector.Builder()
            .requireLensFacing(selectedOption.logicalInfo.lensFacing)

        val isXiaomi = android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)
        if (!isXiaomi && selectedOption.physicalId != null) {
            // For Samsung and others, set physical ID natively.
            builder.setPhysicalCameraId(selectedOption.physicalId)
        }
        
        return builder.build()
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
