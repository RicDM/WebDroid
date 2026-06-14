import re

with open("app/src/main/java/com/webdroid/app/CameraService.kt", "r") as f:
    content = f.read()

# Add supports4K
content = content.replace("val targetZoomRatio: Float? = null", "val targetZoomRatio: Float? = null,\n        val supports4K: Boolean = false")

# Update videoBitrate variable to bitrateLevel
content = content.replace("private var videoBitrate = 15_000_000", "private var bitrateLevel = 1")
content = content.replace("fun getVideoBitrate(): Int = videoBitrate", "fun getBitrateLevel(): Int = bitrateLevel")

# Update discoverCameras helper function
helper_func = """
    private fun check4KSupport(chars: android.hardware.camera2.CameraCharacteristics): Boolean {
        val map = chars.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
        return sizes?.any { it.width >= 3840 && it.height >= 2160 } ?: false
    }

    private fun discoverCameras() {"""
content = content.replace("    private fun discoverCameras() {", helper_func)

# Replace the option additions in discoverCameras
logical_add = """                val logicalSupports4K = check4KSupport(chars)
                options.add(CameraOption("$logicalFacing Principal (Auto)", logicalInfo, null, null, logicalSupports4K))"""
content = content.replace('                options.add(CameraOption("$logicalFacing Principal (Auto)", logicalInfo, null, null))', logical_add)

phys_add = """                        val physSupports4K = check4KSupport(physChars)
                        options.add(CameraOption("$logicalFacing $lensType", logicalInfo, physId, zoomRatio, physSupports4K))"""
content = content.replace('                        options.add(CameraOption("$logicalFacing $lensType", logicalInfo, physId, zoomRatio))', phys_add)


# Update bitrate level saving and passing
set_video_bitrate = """    fun setVideoBitrateLevel(level: Int) {
        bitrateLevel = level
        getSharedPreferences("WebDroidPrefs", Context.MODE_PRIVATE)
            .edit().putInt("bitrateLevel", level).apply()
        Log.i(TAG, "Changing bitrate level to $level, restarting encoder...")
        Handler(Looper.getMainLooper()).post { bindCameraUseCases() }
    }
    
    fun doesCurrentCameraSupport4K(): Boolean {
        return availableCameraOptions.getOrNull(selectedCameraIndex)?.supports4K ?: false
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
    }"""
content = re.sub(r'    fun setVideoBitrate\(bitrate: Int\) \{[\s\S]*?bindCameraUseCases\(\) \}\n    \}', set_video_bitrate, content)

# Change the load setting
content = content.replace('videoBitrate = prefs.getInt("videoBitrate", 15_000_000)', 'bitrateLevel = prefs.getInt("bitrateLevel", 1)')

# Pass calculated bitrate to cameraEncoder
content = content.replace('cameraEncoder.setVideoBitrate(videoBitrate)', 'cameraEncoder.setVideoBitrate(calculateOptimalBitrate(targetResolutionWidth, targetResolutionHeight, targetFps, bitrateLevel))')


with open("app/src/main/java/com/webdroid/app/CameraService.kt", "w") as f:
    f.write(content)

print("Done")
