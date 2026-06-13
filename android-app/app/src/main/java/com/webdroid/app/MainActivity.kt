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
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
        val bottomSheetDialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_settings, null)
        bottomSheetDialog.setContentView(view)

        val spinnerCamera = view.findViewById<Spinner>(R.id.spinnerCamera)
        val rgResolution = view.findViewById<android.widget.RadioGroup>(R.id.rgResolution)
        val rgFps = view.findViewById<android.widget.RadioGroup>(R.id.rgFps)
        val rgBitrate = view.findViewById<android.widget.RadioGroup>(R.id.rgBitrate)
        val switchBokeh = view.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.switchBokeh)
        val tvBlurMode = view.findViewById<TextView>(R.id.tvBlurMode)
        val layoutBlurIntensity = view.findViewById<View>(R.id.layoutBlurIntensity)
        val seekBlurIntensity = view.findViewById<SeekBar>(R.id.seekBlurIntensity)

        cameraService?.let { service ->
            // --- Camera Selector ---
            val cameraNames = service.getAvailableCameraNames()
            if (cameraNames.isNotEmpty()) {
                val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, cameraNames)
                adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                spinnerCamera.adapter = adapter
                spinnerCamera.setSelection(service.getSelectedCameraIndex())
                spinnerCamera.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                        service.selectCamera(position)
                        // Update blur mode indicator after camera switch
                        updateBlurModeUI(service, tvBlurMode, layoutBlurIntensity)
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }

            // --- Resolution ---
            rgResolution.check(if (service.getTargetResolutionWidth() == 1280) R.id.rbRes720 else R.id.rbRes1080)

            // --- FPS ---
            rgFps.check(if (service.getTargetFps() == 60) R.id.rbFps60 else R.id.rbFps30)
            
            // --- Bitrate ---
            val bitrate = service.getVideoBitrate()
            rgBitrate.check(when {
                bitrate <= 2_000_000 -> R.id.rbBitrateLow
                bitrate <= 5_000_000 -> R.id.rbBitrateMedium
                else -> R.id.rbBitrateHigh
            })

            // --- Bokeh / Blur ---
            switchBokeh.isChecked = service.isBokehEnabled()
            updateBlurModeUI(service, tvBlurMode, layoutBlurIntensity)

            // --- Blur Intensity ---
            seekBlurIntensity.progress = service.getBlurIntensity().toInt()
        }

        // Set listeners
        rgResolution.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.rbRes720 -> cameraService?.setTargetResolution(1280, 720)
                R.id.rbRes1080 -> cameraService?.setTargetResolution(1920, 1080)
            }
        }

        rgFps.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.rbFps30 -> cameraService?.setTargetFps(30)
                R.id.rbFps60 -> cameraService?.setTargetFps(60)
            }
        }

        rgBitrate.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.rbBitrateLow -> cameraService?.setVideoBitrate(2_000_000)
                R.id.rbBitrateMedium -> cameraService?.setVideoBitrate(5_000_000)
                R.id.rbBitrateHigh -> cameraService?.setVideoBitrate(15_000_000)
            }
        }

        switchBokeh.setOnCheckedChangeListener { _, isChecked ->
            cameraService?.setBokehEnabled(isChecked)
            // Delay update to let the service reconfigure
            view.postDelayed({
                cameraService?.let { service ->
                    updateBlurModeUI(service, tvBlurMode, layoutBlurIntensity)
                }
            }, 500)
        }

        seekBlurIntensity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    cameraService?.setBlurIntensity(progress.toFloat())
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        bottomSheetDialog.show()
    }

    private fun updateBlurModeUI(service: CameraService, tvBlurMode: TextView, layoutBlurIntensity: View) {
        val mode = when {
            service.isBokehEnabled() && service.isBokehAvailable() -> "Modo: Retrato (Hardware)"
            service.isBokehEnabled() && service.isUsingGpuBlur() -> "Modo: Desfoque (GPU)"
            service.isBokehEnabled() -> "Modo: Detectando..."
            else -> "Modo: Desativado"
        }
        tvBlurMode.text = mode

        // Show blur intensity slider only when GPU blur is active
        layoutBlurIntensity.visibility = if (service.isUsingGpuBlur() && service.isBokehEnabled()) {
            View.VISIBLE
        } else {
            View.GONE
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
