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
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.webdroid.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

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
                updateStatusUI(connected)
            }
            updateStatusUI()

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

    private var activeDialog: android.app.Dialog? = null

    private val cubePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importCubeFile(uri)
        }
    }

    private fun importCubeFile(uri: android.net.Uri) {
        val inputStream = contentResolver.openInputStream(uri) ?: return
        Toast.makeText(this, "Importando e processando .cube...", Toast.LENGTH_LONG).show()
        Thread {
            val bitmap = CubeParser.parseCubeAndGenerateBitmap(inputStream)
            if (bitmap != null) {
                val cursor = contentResolver.query(uri, null, null, null, null)
                var name = "CustomLUT"
                if (cursor != null && cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        name = cursor.getString(index).replace(".cube", "", ignoreCase = true).replace(" ", "_")
                    }
                    cursor.close()
                }
                val filename = "lut_$name.png"
                val file = java.io.File(filesDir, filename)
                val out = java.io.FileOutputStream(file)
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                out.close()
                bitmap.recycle()
                
                runOnUiThread {
                    Toast.makeText(this, "LUT '$name' importado e salvo!", Toast.LENGTH_SHORT).show()
                    cameraService?.setLut(name)
                    // Refresh dialog if open
                    activeDialog?.dismiss()
                    showSettingsBottomSheet()
                }
            } else {
                runOnUiThread {
                    Toast.makeText(this, "Erro ao ler o arquivo .cube ou formato inválido.", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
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

        checkUpdatesSilently()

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

        // Initial status update
        updateStatusUI(false)

        // Check permissions, then start service
        if (allPermissionsGranted()) {
            startAndBindService()
        } else {
            requestPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatusUI()
    }

    fun updateStatusUI(connected: Boolean? = null) {
        val isConn = connected ?: (cameraService?.isClientConnected == true || cameraService?.isStreaming == true)
        if (isConn) {
            runOnUiThread {
                viewBinding.tvStatus.text = "Conectado!"
            }
            return
        }

        // Show cached IP or fallback immediately without blocking the UI thread
        val fastIp = NetworkDiscovery.getCachedIp()
        if (fastIp != null) {
            viewBinding.tvStatus.text = "Aguardando Conexão...\n📶 Wi-Fi: $fastIp:54321 • 🔌 USB"
        } else {
            viewBinding.tvStatus.text = "Aguardando Conexão (USB / Wi-Fi)"
        }

        // Refresh IP in background thread
        Thread {
            try {
                val wifiIp = NetworkDiscovery.getLocalWifiIpAddress(applicationContext)
                runOnUiThread {
                    if (cameraService?.isClientConnected != true && cameraService?.isStreaming != true) {
                        if (wifiIp != null) {
                            viewBinding.tvStatus.text = "Aguardando Conexão...\n📶 Wi-Fi: $wifiIp:54321 • 🔌 USB"
                        } else {
                            viewBinding.tvStatus.text = "Aguardando Conexão (USB / Wi-Fi)"
                        }
                    }
                }
            } catch (_: Exception) {}
        }.start()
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
        val spinnerResolution = view.findViewById<AutoCompleteTextView>(R.id.spinnerResolution)
        val spinnerFps = view.findViewById<AutoCompleteTextView>(R.id.spinnerFps)
        val spinnerLut = view.findViewById<AutoCompleteTextView>(R.id.spinnerLut)
        val tgBitrate = view.findViewById<MaterialButtonToggleGroup>(R.id.tgBitrate)
        val switchBokeh = view.findViewById<SwitchMaterial>(R.id.switchBokeh)
        val tvBlurMode = view.findViewById<TextView>(R.id.tvBlurMode)
        val tvBitrateStatus = view.findViewById<TextView>(R.id.tvBitrateStatus)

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


            }

            // --- Dynamic Resolution ---
            val resolutions = service.getSupportedResolutions()
            val resStrings = resolutions.map { "${it.width}x${it.height}" }
            if (resStrings.isNotEmpty()) {
                val resAdapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, resStrings)
                spinnerResolution.setAdapter(resAdapter)
                
                // Find current selection
                val currentResString = "${service.getCurrentTargetResolutionWidth()}x${service.getCurrentTargetResolutionHeight()}"
                val resIndex = resStrings.indexOf(currentResString)
                if (resIndex != -1) {
                    spinnerResolution.setText(resStrings[resIndex], false)
                } else {
                    // Default to the first (usually smallest) if current not found, or closest
                    spinnerResolution.setText(resStrings.last(), false)
                    service.setTargetResolution(resolutions.last().width, resolutions.last().height)
                }

                spinnerResolution.setOnItemClickListener { _, _, position, _ ->
                    val selectedRes = resolutions[position]
                    service.setTargetResolution(selectedRes.width, selectedRes.height)
                }
            }

            // --- Dynamic FPS ---
            val fpsRanges = service.getSupportedFpsRanges()
            // We usually care about the upper bound (e.g. 30, 60, 120)
            val fpsStrings = fpsRanges.map { "${it.upper} FPS" }.distinct()
            if (fpsStrings.isNotEmpty()) {
                val fpsAdapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, fpsStrings)
                spinnerFps.setAdapter(fpsAdapter)
                
                val currentFpsString = "${service.getCurrentTargetFps()} FPS"
                val fpsIndex = fpsStrings.indexOf(currentFpsString)
                if (fpsIndex != -1) {
                    spinnerFps.setText(fpsStrings[fpsIndex], false)
                } else {
                    spinnerFps.setText(fpsStrings.first(), false)
                    service.setTargetFps(fpsRanges.first().upper)
                }

                spinnerFps.setOnItemClickListener { _, _, position, _ ->
                    // Just parsing the string back for simplicity, or matching index
                    val upperStr = fpsStrings[position].replace(" FPS", "")
                    service.setTargetFps(upperStr.toInt())
                }
            }
            
            // --- Controles de Imagem e Fotografia ---
            val seekTemp = view.findViewById<android.widget.SeekBar>(R.id.seekTemp)
            val seekTint = view.findViewById<android.widget.SeekBar>(R.id.seekTint)
            val seekExp = view.findViewById<android.widget.SeekBar>(R.id.seekExp)
            val seekHigh = view.findViewById<android.widget.SeekBar>(R.id.seekHigh)
            val seekShad = view.findViewById<android.widget.SeekBar>(R.id.seekShad)
            val seekSharp = view.findViewById<android.widget.SeekBar>(R.id.seekSharp)
            val seekSat = view.findViewById<android.widget.SeekBar>(R.id.seekSat)
            val seekVibrance = view.findViewById<android.widget.SeekBar>(R.id.seekVibrance)
            val seekGamma = view.findViewById<android.widget.SeekBar>(R.id.seekGamma)
            val seekBlack = view.findViewById<android.widget.SeekBar>(R.id.seekBlack)
            val seekBright = view.findViewById<android.widget.SeekBar>(R.id.seekBright)
            val seekContrast = view.findViewById<android.widget.SeekBar>(R.id.seekContrast)
            val seekClarity = view.findViewById<android.widget.SeekBar>(R.id.seekClarity)
            val seekHue = view.findViewById<android.widget.SeekBar>(R.id.seekHue)
            val seekSmooth = view.findViewById<android.widget.SeekBar>(R.id.seekSmooth)
            val seekDenoise = view.findViewById<android.widget.SeekBar>(R.id.seekDenoise)
            val seekVignette = view.findViewById<android.widget.SeekBar>(R.id.seekVignette)
            val btnPresetProf = view.findViewById<android.view.View>(R.id.btnPresetProf)
            val btnPresetCine = view.findViewById<android.view.View>(R.id.btnPresetCine)

            val colorSeekBars = listOfNotNull(
                seekHigh, seekShad, seekSat, seekVibrance,
                seekGamma, seekBlack, seekBright, seekContrast,
                seekClarity, seekHue, seekSmooth, seekVignette
            )
            val presetButtons = listOfNotNull(btnPresetProf, btnPresetCine)

            // --- Cinema LOG Profile ---
            val tgLogProfile = view.findViewById<MaterialButtonToggleGroup>(R.id.tgLogProfile)
            val layoutLogIntensity = view.findViewById<android.widget.LinearLayout>(R.id.layoutLogIntensity)
            val seekLogIntensity = view.findViewById<android.widget.SeekBar>(R.id.seekLogIntensity)
            val tvLogIntensityVal = view.findViewById<android.widget.TextView>(R.id.tvLogIntensityVal)
            val tvLogNotice = view.findViewById<android.widget.TextView>(R.id.tvLogNotice)

            fun updateLogControlsState(isLog: Boolean) {
                tvLogNotice?.visibility = if (isLog) View.VISIBLE else View.GONE
                layoutLogIntensity.visibility = if (isLog) View.VISIBLE else View.GONE
                val alphaVal = if (isLog) 0.35f else 1.0f
                val enabledVal = !isLog
                for (sb in colorSeekBars) {
                    sb.isEnabled = enabledVal
                    sb.alpha = alphaVal
                }
                for (btn in presetButtons) {
                    btn.isEnabled = enabledVal
                    btn.alpha = alphaVal
                }
            }

            val currentProfile = service.getLogProfile()
            when (currentProfile) {
                1 -> tgLogProfile.check(R.id.btnLogSamsung)
                2 -> tgLogProfile.check(R.id.btnLogApple)
                3 -> tgLogProfile.check(R.id.btnLogXiaomi)
                4 -> tgLogProfile.check(R.id.btnLogSony)
                else -> tgLogProfile.check(R.id.btnLogOff)
            }
            updateLogControlsState(currentProfile > 0)

            val curInt = service.getLogIntensity().toInt()
            seekLogIntensity.progress = curInt
            tvLogIntensityVal.text = "Intensidade LOG: $curInt%"

            tgLogProfile.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (isChecked) {
                    val newProf = when (checkedId) {
                        R.id.btnLogSamsung -> 1
                        R.id.btnLogApple -> 2
                        R.id.btnLogXiaomi -> 3
                        R.id.btnLogSony -> 4
                        else -> 0
                    }
                    service.setLogProfile(newProf)
                    updateLogControlsState(newProf > 0)
                }
            }

            seekLogIntensity.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    tvLogIntensityVal.text = "Intensidade LOG: $progress%"
                    service.setLogIntensity(progress.toFloat())
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            // --- Color Filter (LUT) ---
            val layoutLutIntensity = view.findViewById<android.widget.LinearLayout>(R.id.layoutLutIntensity)
            val seekLutIntensity = view.findViewById<android.widget.SeekBar>(R.id.seekLutIntensity)
            val tvLutIntensityVal = view.findViewById<android.widget.TextView>(R.id.tvLutIntensityVal)

            val curLutInt = service.getLutIntensity().toInt()
            seekLutIntensity.progress = curLutInt
            tvLutIntensityVal.text = "Intensidade do LUT: $curLutInt%"
            layoutLutIntensity.visibility = if (service.getCurrentLutName() != "Nenhum") View.VISIBLE else View.GONE

            seekLutIntensity.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    tvLutIntensityVal.text = "Intensidade do LUT: $progress%"
                    service.setLutIntensity(progress.toFloat())
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val lutOptions = service.getAvailableLuts()
            val lutAdapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, lutOptions)
            spinnerLut.setAdapter(lutAdapter)
            spinnerLut.setText(service.getCurrentLutName(), false)
            spinnerLut.setOnItemClickListener { _, _, position, _ ->
                service.setLut(lutOptions[position])
                layoutLutIntensity.visibility = if (lutOptions[position] != "Nenhum") View.VISIBLE else View.GONE
            }
            
            spinnerLut.setOnLongClickListener {
                val lutName = spinnerLut.text.toString()
                if (lutName.isNotEmpty() && lutName !in listOf("Nenhum", "Cinematic", "P&B", "Quente")) {
                    val file = java.io.File(filesDir, "lut_$lutName.png")
                    if (file.exists()) {
                        android.app.AlertDialog.Builder(this@MainActivity)
                            .setTitle("Remover LUT")
                            .setMessage("Deseja remover o LUT personalizado '$lutName'?")
                            .setPositiveButton("Sim") { _, _ ->
                                file.delete()
                                service.setLut("Nenhum")
                                dialog.dismiss()
                                showSettingsBottomSheet()
                            }
                            .setNegativeButton("Não", null)
                            .show()
                    }
                }
                true
            }
            
            val btnImportCube = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnImportCube)
            btnImportCube.setOnClickListener {
                cubePickerLauncher.launch(arrayOf("*/*"))
            }

            fun updateSeekBars() {
                service.textureRenderer?.let {
                    seekTemp.progress = (it.temperature - 2500f).toInt()
                    seekTint.progress = (it.tint + 100f).toInt()
                    seekExp.progress = (it.exposure * 10f + 20f).toInt()
                    seekHigh.progress = (it.highlights + 100f).toInt()
                    seekShad.progress = (it.shadows + 100f).toInt()
                    seekSharp.progress = (it.sharpness + 100f).toInt()
                    seekSat.progress = (it.saturation + 100f).toInt()
                    seekVibrance?.progress = (it.vibrance + 100f).toInt()
                    seekGamma.progress = ((it.gamma - 0.5f) * 100f).toInt()
                    seekBlack.progress = (it.blackLevel + 50f).toInt()
                    seekBright?.progress = (it.brightness + 100f).toInt()
                    seekContrast?.progress = (it.contrast + 100f).toInt()
                    seekClarity?.progress = (it.clarity + 100f).toInt()
                    seekHue?.progress = (it.hue + 180f).toInt()
                    seekSmooth?.progress = it.skinSmoothing.toInt()
                    seekDenoise?.progress = it.denoise.toInt()
                    seekVignette?.progress = it.vignette.toInt()
                }
            }

            view.findViewById<android.view.View>(R.id.btnPresetProf)?.setOnClickListener {
                service.textureRenderer?.apply {
                    temperature = 5000f
                    tint = 2f
                    exposure = -0.3f
                    highlights = -20f
                    shadows = 10f
                    sharpness = -15f
                    saturation = -5f
                }
                updateSeekBars()
                service.saveSettings()
                android.widget.Toast.makeText(this, "Preset Professional Aplicado", android.widget.Toast.LENGTH_SHORT).show()
            }
            view.findViewById<android.view.View>(R.id.btnPresetCine)?.setOnClickListener {
                service.textureRenderer?.apply {
                    temperature = 5200f
                    tint = 4f
                    exposure = -0.4f
                    highlights = -25f
                    shadows = 12f
                    sharpness = -20f
                    saturation = -8f
                }
                updateSeekBars()
                service.saveSettings()
                android.widget.Toast.makeText(this, "Preset Cinematic Aplicado", android.widget.Toast.LENGTH_SHORT).show()
            }
            
            // --- Manual Controls ---
            val tvTempVal = view.findViewById<android.widget.TextView>(R.id.tvTempVal)
            seekTemp.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val temp = progress + 2500f
                    tvTempVal.text = "Temperatura: ${temp.toInt()}K"
                    service.textureRenderer?.temperature = temp
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvTintVal = view.findViewById<android.widget.TextView>(R.id.tvTintVal)
            seekTint.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val tint = progress - 100f
                    tvTintVal.text = "Tint: ${tint.toInt()}"
                    service.textureRenderer?.tint = tint
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvExpVal = view.findViewById<android.widget.TextView>(R.id.tvExpVal)
            seekExp.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val exp = (progress - 20) / 10f
                    tvExpVal.text = "Exposição: $exp EV"
                    service.textureRenderer?.exposure = exp
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvHighVal = view.findViewById<android.widget.TextView>(R.id.tvHighVal)
            seekHigh.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val high = progress - 100f
                    tvHighVal.text = "Highlights: ${high.toInt()}%"
                    service.textureRenderer?.highlights = high
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvShadVal = view.findViewById<android.widget.TextView>(R.id.tvShadVal)
            seekShad.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val shad = progress - 100f
                    tvShadVal.text = "Shadows: ${shad.toInt()}%"
                    service.textureRenderer?.shadows = shad
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvSharpVal = view.findViewById<android.widget.TextView>(R.id.tvSharpVal)
            seekSharp.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val sharp = progress - 100f
                    tvSharpVal.text = "Nitidez: ${sharp.toInt()}%"
                    service.textureRenderer?.sharpness = sharp
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvSatVal = view.findViewById<android.widget.TextView>(R.id.tvSatVal)
            seekSat.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val sat = progress - 100f
                    tvSatVal.text = "Saturação: ${sat.toInt()}%"
                    service.textureRenderer?.saturation = sat
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvVibranceVal = view.findViewById<android.widget.TextView>(R.id.tvVibranceVal)
            seekVibrance?.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val vib = progress - 100f
                    tvVibranceVal?.text = "Vibração: ${vib.toInt()}%"
                    service.textureRenderer?.vibrance = vib
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvGammaVal = view.findViewById<android.widget.TextView>(R.id.tvGammaVal)
            seekGamma.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val gamma = 0.5f + (progress / 100f)
                    tvGammaVal.text = "Gamma: ${String.format("%.1f", gamma)}"
                    service.textureRenderer?.gamma = gamma
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvBlackVal = view.findViewById<android.widget.TextView>(R.id.tvBlackVal)
            seekBlack.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val black = progress - 50f
                    tvBlackVal.text = "Nível de Preto: ${black.toInt()}"
                    service.textureRenderer?.blackLevel = black
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvBrightVal = view.findViewById<android.widget.TextView>(R.id.tvBrightVal)
            seekBright?.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val bright = progress - 100f
                    tvBrightVal?.text = "Brilho: ${bright.toInt()}"
                    service.textureRenderer?.brightness = bright
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvContrastVal = view.findViewById<android.widget.TextView>(R.id.tvContrastVal)
            seekContrast?.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val contrast = progress - 100f
                    tvContrastVal?.text = "Contraste: ${contrast.toInt()}"
                    service.textureRenderer?.contrast = contrast
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvClarityVal = view.findViewById<android.widget.TextView>(R.id.tvClarityVal)
            seekClarity?.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val clarity = progress - 100f
                    tvClarityVal?.text = "Claridade: ${clarity.toInt()}"
                    service.textureRenderer?.clarity = clarity
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvHueVal = view.findViewById<android.widget.TextView>(R.id.tvHueVal)
            seekHue?.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val hue = progress - 180f
                    tvHueVal?.text = "Matiz (Hue): ${hue.toInt()}°"
                    service.textureRenderer?.hue = hue
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvSmoothVal = view.findViewById<android.widget.TextView>(R.id.tvSmoothVal)
            seekSmooth?.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val smooth = progress.toFloat()
                    tvSmoothVal?.text = "Suavização de Pele: ${smooth.toInt()}%"
                    service.textureRenderer?.skinSmoothing = smooth
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvDenoiseVal = view.findViewById<android.widget.TextView>(R.id.tvDenoiseVal)
            seekDenoise?.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val denoise = progress.toFloat()
                    tvDenoiseVal?.text = "Redução de Ruído: ${denoise.toInt()}%"
                    service.textureRenderer?.denoise = denoise
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            val tvVignetteVal = view.findViewById<android.widget.TextView>(R.id.tvVignetteVal)
            seekVignette?.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val vignette = progress.toFloat()
                    tvVignetteVal?.text = "Vinheta: ${vignette.toInt()}%"
                    service.textureRenderer?.vignette = vignette
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) { service.saveSettings() }
            })

            // Set Initial Values based on current renderer state
            updateSeekBars()
            
            // Re-populate on camera switch
            spinnerCamera.setOnItemClickListener { _, _, position, _ ->
                service.selectCamera(position)
                // Dismiss dialog and reopen to refresh capabilities easily, or just update adapters.
                // For simplicity, we just close the dialog. The user can reopen to see new limits.
                dialog.dismiss()
            }

            // --- Zoom ---
            val tvZoom = view.findViewById<android.widget.TextView>(R.id.tvZoom)
            val seekZoom = view.findViewById<android.widget.SeekBar>(R.id.seekZoom)
            
            // max zoom ratio arbitrarily set to 5.0 for slider (0 to 100 maps to 1.0 to 5.0)
            val minZoom = 1.0f
            val maxZoom = 5.0f
            
            val initialZoom = service.getCurrentZoomRatio().coerceAtLeast(1f)
            val initialProgress = ((initialZoom - minZoom) / (maxZoom - minZoom) * 100).toInt()
            seekZoom.progress = initialProgress
            tvZoom.text = "Zoom: ${String.format("%.1f", initialZoom)}x"

            seekZoom.setOnSeekBarChangeListener(object: android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val ratio = minZoom + (progress / 100f) * (maxZoom - minZoom)
                    tvZoom.text = "Zoom: ${String.format("%.1f", ratio)}x"
                    service.setZoomRatio(ratio)
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
            })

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
            // We removed dynamic UI update for 4K button, handled automatically via resolution lists
        }

        // Set listeners

        tgBitrate.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnBitrateLow -> cameraService?.setVideoBitrateLevel(0)
                    R.id.btnBitrateMedium -> cameraService?.setVideoBitrateLevel(1)
                    R.id.btnBitrateHigh -> cameraService?.setVideoBitrateLevel(2)
                }
            }
        }

        switchBokeh.setOnCheckedChangeListener { _, isChecked ->
            cameraService?.setBokehEnabled(isChecked)
            view.postDelayed({
                cameraService?.let { service ->
                    updateBlurModeUI(service, switchBokeh, tvBlurMode)
                }
            }, 500)
        }

        // --- GitHub Updates ---
        val tvAppVersion = view.findViewById<TextView>(R.id.tvAppVersion)
        val btnCheckUpdate = view.findViewById<MaterialButton>(R.id.btnCheckUpdate)
        val tvUpdateStatus = view.findViewById<TextView>(R.id.tvUpdateStatus)
        tvAppVersion.text = "Versão atual: ${BuildConfig.VERSION_NAME} (Build #${BuildConfig.VERSION_CODE})"

        btnCheckUpdate.setOnClickListener {
            checkUpdatesFromSettings(btnCheckUpdate, tvUpdateStatus)
        }

        dialog.setOnDismissListener { activeDialog = null }
        activeDialog = dialog
        dialog.show()
    }

    private fun checkUpdatesSilently() {
        lifecycleScope.launch {
            val result = GitHubUpdater.checkForUpdate()
            if (result is GitHubUpdater.CheckResult.UpdateAvailable && !isFinishing && !isDestroyed) {
                showUpdateAvailableDialog(result.release)
            }
        }
    }

    private fun checkUpdatesFromSettings(
        btnCheckUpdate: MaterialButton,
        tvUpdateStatus: TextView
    ) {
        btnCheckUpdate.isEnabled = false
        btnCheckUpdate.text = "Verificando..."
        tvUpdateStatus.visibility = View.VISIBLE
        tvUpdateStatus.text = "Consultando GitHub Releases..."

        lifecycleScope.launch {
            when (val result = GitHubUpdater.checkForUpdate()) {
                is GitHubUpdater.CheckResult.UpdateAvailable -> {
                    tvUpdateStatus.text = "Nova versão disponível: ${result.release.releaseName}"
                    showUpdateAvailableDialog(result.release)
                }
                is GitHubUpdater.CheckResult.UpToDate -> {
                    tvUpdateStatus.text = "Você já está na versão mais recente (Build #${result.currentBuild})."
                }
                is GitHubUpdater.CheckResult.Error -> {
                    tvUpdateStatus.text = result.message
                }
            }
            btnCheckUpdate.isEnabled = true
            btnCheckUpdate.text = "Verificar Atualizações"
        }
    }

    private fun showUpdateAvailableDialog(release: GitHubUpdater.ReleaseInfo) {
        val sizeMb = if (release.apkSizeBytes > 0) {
            String.format("%.1f MB", release.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "tamanho desconhecido"
        }
        val notes = if (release.releaseNotes.isNotBlank()) {
            "\n\nNotas:\n${release.releaseNotes}"
        } else {
            ""
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Atualização disponível")
            .setMessage("Nova build encontrada no GitHub: ${release.releaseName} ($sizeMb).$notes\n\nDeseja baixar e instalar agora?")
            .setPositiveButton("Atualizar") { _, _ ->
                startUpdateDownload(release)
            }
            .setNegativeButton("Depois", null)
            .show()
    }

    private fun startUpdateDownload(release: GitHubUpdater.ReleaseInfo) {
        if (!GitHubUpdater.canInstallPackages(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Permissão necessária")
                .setMessage("Para atualizar o WebDroid diretamente, permita a instalação de apps desconhecidos para o WebDroid nas configurações do Android.")
                .setPositiveButton("Abrir Configurações") { _, _ ->
                    startActivity(GitHubUpdater.createInstallPermissionIntent(this))
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val statusText = TextView(this).apply {
            text = "Baixando ${release.releaseName}..."
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        container.addView(statusText)
        container.addView(progressBar)

        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Baixando atualização")
            .setView(container)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val result = GitHubUpdater.downloadApk(this@MainActivity, release) { percent ->
                if (percent >= 0) {
                    progressBar.isIndeterminate = false
                    progressBar.progress = percent
                    statusText.text = "Baixando ${release.releaseName}... $percent%"
                } else {
                    progressBar.isIndeterminate = true
                    statusText.text = "Baixando ${release.releaseName}..."
                }
            }

            if (!isFinishing && !isDestroyed) {
                progressDialog.dismiss()
                result.onSuccess { apkFile ->
                    try {
                        GitHubUpdater.installApk(this@MainActivity, apkFile)
                    } catch (e: Exception) {
                        Toast.makeText(
                            this@MainActivity,
                            "Erro ao abrir instalador: ${e.localizedMessage}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }.onFailure { error ->
                    Toast.makeText(
                        this@MainActivity,
                        "Erro no download: ${error.localizedMessage}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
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
        if (instance == this) {
            instance = null
        }
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        // NOTE: We do NOT stop the service here.
        // The foreground service keeps running even after Activity is destroyed (screen off).
    }

    companion object {
        private const val TAG = "WebDroid"
        var instance: MainActivity? = null
            private set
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
