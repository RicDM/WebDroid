import re

with open("app/src/main/java/com/webdroid/app/CameraService.kt", "r") as f:
    content = f.read()

# Replace variables
content = content.replace("private var availableCameraInfoList: List<CameraInfo> = emptyList()", 
'''data class CameraOption(
        val name: String,
        val logicalInfo: androidx.camera.core.CameraInfo,
        val physicalId: String? = null
    )
    private var availableCameraOptions: List<CameraOption> = emptyList()''')

content = content.replace("val info = availableCameraInfoList.getOrNull(selectedCameraIndex)", "val info = availableCameraOptions.getOrNull(selectedCameraIndex)?.logicalInfo")
content = content.replace("if (availableCameraInfoList.isEmpty())", "if (availableCameraOptions.isEmpty())")
content = content.replace("availableCameraInfoList.indices", "availableCameraOptions.indices")
content = content.replace("availableCameraInfoList.size", "availableCameraOptions.size")

# bindCameraUseCases
bind_func_old = """        val cameraSelector = CameraSelector.Builder()
            .requireLensFacing(selectedInfo.lensFacing)
            .build()"""

bind_func_new = """        val selectorBuilder = CameraSelector.Builder()
            .requireLensFacing(selectedInfo.lensFacing)
            
        val currentOption = availableCameraOptions.getOrNull(selectedCameraIndex)
        if (currentOption?.physicalId != null) {
            selectorBuilder.setPhysicalCameraId(currentOption.physicalId)
        }
        val cameraSelector = selectorBuilder.build()"""

content = content.replace(bind_func_old, bind_func_new)

# getAvailableCameraNames
get_names_old = """    fun getAvailableCameraNames(): List<String> {
        return availableCameraInfoList.mapIndexed { index, info ->
            getCameraDisplayName(info, index)
        }
    }"""
    
get_names_new = """    fun getAvailableCameraNames(): List<String> {
        return availableCameraOptions.map { it.name }
    }"""
content = content.replace(get_names_old, get_names_new)


# discoverCameras
discover_old = """    private fun discoverCameras() {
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
    }"""

discover_new = """    private fun discoverCameras() {
        val provider = cameraProvider ?: return
        val options = mutableListOf<CameraOption>()
        val cameraManager = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager

        provider.availableCameraInfos.forEach { logicalInfo ->
            val logicalFacing = try {
                when (logicalInfo.lensFacing) {
                    CameraSelector.LENS_FACING_FRONT -> "Frontal"
                    CameraSelector.LENS_FACING_BACK -> "Traseira"
                    else -> "Externa"
                }
            } catch (e: Exception) { "Câmera" }

            try {
                val camera2Info = androidx.camera.camera2.interop.Camera2CameraInfo.from(logicalInfo)
                val logicalId = camera2Info.cameraId
                
                val chars = cameraManager.getCameraCharacteristics(logicalId)
                val physicalIds = chars.physicalCameraIds

                // Add the logical camera itself
                options.add(CameraOption("$logicalFacing Principal (Auto)", logicalInfo, null))

                if (physicalIds.isNotEmpty()) {
                    for (physId in physicalIds) {
                        val physChars = cameraManager.getCameraCharacteristics(physId)
                        val focalLengths = physChars.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        var lensType = "Lente $physId"
                        if (focalLengths != null && focalLengths.isNotEmpty()) {
                            val fl = focalLengths[0]
                            lensType = when {
                                fl < 3.0f -> "Ultrawide"
                                fl > 6.0f -> "Telephoto"
                                else -> "Principal"
                            }
                        }
                        options.add(CameraOption("$logicalFacing $lensType (ID: $physId)", logicalInfo, physId))
                    }
                }
            } catch (e: Exception) {
                options.add(CameraOption("$logicalFacing", logicalInfo, null))
            }
        }

        availableCameraOptions = options
        Log.i(TAG, "Discovered ${availableCameraOptions.size} camera options")

        // Validate saved index
        if (selectedCameraIndex >= availableCameraOptions.size) {
            selectedCameraIndex = 0
        }

        // Notify UI
        val names = getAvailableCameraNames()
        Handler(Looper.getMainLooper()).post {
            onCamerasDiscovered?.invoke(names)
        }
    }"""
    
content = content.replace(discover_old, discover_new)

# Remove getCameraDisplayName
import re
content = re.sub(r'    private fun getCameraDisplayName.*?return "\$facing\$lensType\$suffix"\n    }', '', content, flags=re.DOTALL)

# Remove blur logic
content = re.sub(r'    fun isUsingGpuBlur\(\) = isBlurEnabled.*?getSharedPreferences\("WebDroidPrefs", Context.MODE_PRIVATE\)\n        return prefs.getInt\("videoBitrate", 15_000_000\)\n    \}', 
'''    fun getVideoBitrate(): Int {
        val prefs = getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
        return prefs.getInt("videoBitrate", 15_000_000)
    }''', content, flags=re.DOTALL)

content = content.replace("textureRenderer?.isBlurEnabled = isBlurEnabled && isBokehAvailableForCurrentCamera == false", "")
content = content.replace("textureRenderer?.blurIntensity = blurIntensity", "")

with open("app/src/main/java/com/webdroid/app/CameraService.kt", "w") as f:
    f.write(content)

print("Done")
