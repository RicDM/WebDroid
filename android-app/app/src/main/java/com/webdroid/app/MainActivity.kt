package com.webdroid.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.webdroid.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var viewBinding: ActivityMainBinding
    private var cameraService: CameraService? = null
    private var isBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as CameraService.LocalBinder
            cameraService = binder.getService()
            isBound = true
            Log.i(TAG, "Bound to CameraService")

            // Give the service our SurfaceView so it can render camera frames
            cameraService?.setSurfaceView(viewBinding.viewFinder)

            // Setup connection listener
            cameraService?.connectionListener = { connected ->
                runOnUiThread {
                    if (connected) {
                        viewBinding.tvStatus.text = "Conectado!"
                        viewBinding.overlayConnection.animate().alpha(0f).setDuration(500).withEndAction {
                            viewBinding.overlayConnection.visibility = android.view.View.GONE
                        }.start()
                    } else {
                        viewBinding.overlayConnection.visibility = android.view.View.VISIBLE
                        viewBinding.tvStatus.text = "Aguardando Conexão..."
                        viewBinding.overlayConnection.animate().alpha(1f).setDuration(500).start()
                    }
                }
            }
            
            // Set initial state
            if (cameraService?.isClientConnected == true) {
                viewBinding.overlayConnection.visibility = android.view.View.GONE
            }

            // Listen for camera changes
            cameraService?.onCameraChanged = { cameraLabel, resolution ->
                runOnUiThread {
                    viewBinding.tvStatus.text = "$cameraLabel • $resolution"
                }
            }

            // Listen for blur mode changes
            cameraService?.onBlurModeChanged = { mode ->
                runOnUiThread {
                    // Update will be reflected when settings sheet is opened
                    Log.i(TAG, "Blur mode: $mode")
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cameraService = null
            isBound = false
            Log.i(TAG, "Disconnected from CameraService")
        }
    }

    private val activityResultLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val allGranted = permissions.entries.all { it.value }
            if (!allGranted) {
                Toast.makeText(this, "Permissões necessárias não concedidas", Toast.LENGTH_SHORT).show()
            } else {
                startAndBindService()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)

        // Camera controls
        viewBinding.btnSwitchCamera.setOnClickListener {
            cameraService?.switchCamera()
        }
        viewBinding.btnRotateCamera.setOnClickListener {
            cameraService?.rotateVideo()
        }
        viewBinding.btnFlipCamera.setOnClickListener {
            cameraService?.flipVideo()
        }

        viewBinding.btnSettings.setOnClickListener {
            showSettingsBottomSheet()
        }

        viewBinding.btnCloseApp.setOnClickListener {
            val intent = Intent(this, CameraService::class.java).apply {
                action = CameraService.ACTION_STOP_SERVICE
            }
            startService(intent)
            finish()
        }

        // Pinch to zoom and tap to focus
        val scaleGestureDetector = android.view.ScaleGestureDetector(this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    val cameraControl = cameraService?.camera?.cameraControl ?: return false
                    val cameraInfo = cameraService?.camera?.cameraInfo ?: return false
                    val currentZoomRatio = cameraInfo.zoomState.value?.zoomRatio ?: 1f
                    val delta = detector.scaleFactor
                    cameraControl.setZoomRatio(currentZoomRatio * delta)
                    return true
                }

                override fun onScaleEnd(detector: android.view.ScaleGestureDetector) {
                    val cameraInfo = cameraService?.camera?.cameraInfo ?: return
                    val finalZoomRatio = cameraInfo.zoomState.value?.zoomRatio ?: 1f
                    cameraService?.saveZoomRatioForCurrentCamera(finalZoomRatio)
                }
            })

        viewBinding.viewFinder.setOnTouchListener { v, event ->
            v.performClick()
            scaleGestureDetector.onTouchEvent(event)
            if (event.action == android.view.MotionEvent.ACTION_UP) {
                val factory = viewBinding.viewFinder.display?.let {
                    androidx.camera.core.SurfaceOrientedMeteringPointFactory(
                        viewBinding.viewFinder.width.toFloat(),
                        viewBinding.viewFinder.height.toFloat()
                    )
                } ?: return@setOnTouchListener true
                val action = androidx.camera.core.FocusMeteringAction.Builder(
                    factory.createPoint(event.x, event.y)
                ).build()
                cameraService?.camera?.cameraControl?.startFocusAndMetering(action)
            }
            true
        }

        // Check permissions, then start service
        if (allPermissionsGranted()) {
            startAndBindService()
        } else {
            requestPermissions()
        }
    }

    private fun showSettingsBottomSheet() {
        val dialog = android.app.Dialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        dialog.setContentView(view)

        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.5f)

        // Force the dialog width to be 90% of screen width
        val displayMetrics = resources.displayMetrics
        val dialogWidth = (displayMetrics.widthPixels * 0.90).toInt()
        dialog.window?.setLayout(dialogWidth, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)

        val spinnerCamera = view.findViewById<AutoCompleteTextView>(R.id.spinnerCamera)
        val tgResolution = view.findViewById<MaterialButtonToggleGroup>(R.id.tgResolution)
        val tgFps = view.findViewById<MaterialButtonToggleGroup>(R.id.tgFps)
        val tgBitrate = view.findViewById<MaterialButtonToggleGroup>(R.id.tgBitrate)
        val switchBokeh = view.findViewById<SwitchMaterial>(R.id.switchBokeh)
        val tvBlurMode = view.findViewById<TextView>(R.id.tvBlurMode)
        val tvBitrateStatus = view.findViewById<TextView>(R.id.tvBitrateStatus)

        val btnRes4K = view.findViewById<android.widget.Button>(R.id.btnRes4K)

        cameraService?.let { service ->
            // --- Camera Selector ---
            val cameraNames = service.getAvailableCameraNames()
            if (cameraNames.isNotEmpty()) {
                val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, cameraNames)
                spinnerCamera.setAdapter(adapter)
                
                // Set current selection
                val currentIndex = service.getSelectedCameraIndex()
                if (currentIndex in cameraNames.indices) {
                    spinnerCamera.setText(cameraNames[currentIndex], false)
                }

                spinnerCamera.setOnItemClickListener { _, _, position, _ ->
                    service.selectCamera(position)
                    updateBlurModeUI(service, switchBokeh, tvBlurMode)
                    updateDynamicUI(service, btnRes4K, tgResolution, tvBitrateStatus)
                }
            }

            // --- Resolution ---
            tgResolution.check(when (service.getTargetResolutionWidth()) {
                1280 -> R.id.btnRes720
                3840 -> R.id.btnRes4K
                else -> R.id.btnRes1080
            })

            // --- FPS ---
            tgFps.check(if (service.getTargetFps() == 60) R.id.btnFps60 else R.id.btnFps30)
            
            // --- Bitrate ---
            val bitrate = service.getBitrateLevel()
            tgBitrate.check(when (bitrate) {
                0 -> R.id.btnBitrateLow
                1 -> R.id.btnBitrateMedium
                else -> R.id.btnBitrateHigh
            })

            // --- Bokeh / Blur ---
            switchBokeh.isChecked = service.isBokehEnabled()
            updateBlurModeUI(service, switchBokeh, tvBlurMode)
            updateDynamicUI(service, btnRes4K, tgResolution, tvBitrateStatus)
        }

        // Set listeners
        tgResolution.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnRes720 -> cameraService?.setTargetResolution(1280, 720)
                    R.id.btnRes1080 -> cameraService?.setTargetResolution(1920, 1080)
                    R.id.btnRes4K -> cameraService?.setTargetResolution(3840, 2160)
                }
                cameraService?.let { updateDynamicUI(it, btnRes4K, tgResolution, tvBitrateStatus) }
            }
        }

        tgFps.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnFps30 -> cameraService?.setTargetFps(30)
                    R.id.btnFps60 -> cameraService?.setTargetFps(60)
                }
                cameraService?.let { updateDynamicUI(it, btnRes4K, tgResolution, tvBitrateStatus) }
            }
        }

        tgBitrate.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnBitrateLow -> cameraService?.setVideoBitrateLevel(0)
                    R.id.btnBitrateMedium -> cameraService?.setVideoBitrateLevel(1)
                    R.id.btnBitrateHigh -> cameraService?.setVideoBitrateLevel(2)
                }
                cameraService?.let { updateDynamicUI(it, btnRes4K, tgResolution, tvBitrateStatus) }
            }
        }

        switchBokeh.setOnCheckedChangeListener { _, isChecked ->
            cameraService?.setBokehEnabled(isChecked)
            view.postDelayed({
                val btnRes4K = view.findViewById<android.widget.Button>(R.id.btnRes4K)

        cameraService?.let { service ->
                    updateBlurModeUI(service, switchBokeh, tvBlurMode)
                }
            }, 500)
        }

        dialog.show()
    }

    private fun updateDynamicUI(
        service: CameraService, 
        btnRes4K: android.widget.Button,
        tgResolution: com.google.android.material.button.MaterialButtonToggleGroup,
        tvBitrateStatus: android.widget.TextView
    ) {
        val supports4K = service.doesCurrentCameraSupport4K()
        if (supports4K) {
            btnRes4K.visibility = android.view.View.VISIBLE
        } else {
            btnRes4K.visibility = android.view.View.GONE
            if (service.getTargetResolutionWidth() == 3840) {
                // Fallback to 1080p if 4K was selected but is not supported on this lens
                service.setTargetResolution(1920, 1080)
                tgResolution.check(R.id.btnRes1080)
            }
        }
        
        val estMbps = service.getCurrentEstimatedBitrateMbps()
        tvBitrateStatus.text = "Consumo Estimado: ~${String.format("%.1f", estMbps)} Mbps"
    }

    private fun updateBlurModeUI(service: CameraService, switchBokeh: SwitchMaterial, tvBlurMode: TextView) {
        if (!service.isBokehAvailable()) {
            switchBokeh.visibility = View.GONE
            tvBlurMode.visibility = View.GONE
        } else {
            switchBokeh.visibility = View.VISIBLE
            tvBlurMode.visibility = View.VISIBLE
            tvBlurMode.text = if (service.isBokehEnabled()) "Ativado (Hardware)" else "Desativado"
        }
    }

    private fun startAndBindService() {
        val intent = Intent(this, CameraService::class.java)
        // Start as foreground service so it survives screen-off
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun requestPermissions() {
        activityResultLauncher.launch(REQUIRED_PERMISSIONS)
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        // NOTE: We do NOT stop the service here.
        // The foreground service keeps running even after Activity is destroyed (screen off).
    }

    companion object {
        private const val TAG = "WebDroid"
        private val REQUIRED_PERMISSIONS = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.INTERNET
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }
}
