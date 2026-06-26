import re

with open("android-app/app/src/main/java/com/webdroid/app/CameraService.kt", "r") as f:
    content = f.read()

# Fix getSupportedResolutions and getSupportedFpsRanges
old_methods = """    fun getSupportedResolutions(): List<android.util.Size> {
        val option = availableCameraOptions.getOrNull(selectedCameraIndex) ?: return emptyList()
        val map = option.cameraInfo.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        // We use ImageFormat.PRIVATE since CameraX uses that under the hood for Video/Preview usually
        val sizes = map?.getOutputSizes(android.graphics.ImageFormat.PRIVATE) ?: return emptyList()
        // Sort from lowest to highest
        return sizes.sortedBy { it.width * it.height }
    }

    fun getSupportedFpsRanges(): List<android.util.Range<Int>> {
        val option = availableCameraOptions.getOrNull(selectedCameraIndex) ?: return emptyList()
        val ranges = option.cameraInfo.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        return ranges?.toList() ?: emptyList()
    }"""

new_methods = """    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    fun getSupportedResolutions(): List<android.util.Size> {
        val option = availableCameraOptions.getOrNull(selectedCameraIndex) ?: return emptyList()
        val cam2Info = androidx.camera.camera2.interop.Camera2CameraInfo.from(option.logicalInfo)
        val map = cam2Info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        // We use ImageFormat.PRIVATE since CameraX uses that under the hood for Video/Preview usually
        val sizes = map?.getOutputSizes(android.graphics.ImageFormat.PRIVATE) ?: return emptyList()
        // Sort from lowest to highest
        return sizes.toList().sortedBy { it.width * it.height }
    }

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    fun getSupportedFpsRanges(): List<android.util.Range<Int>> {
        val option = availableCameraOptions.getOrNull(selectedCameraIndex) ?: return emptyList()
        val cam2Info = androidx.camera.camera2.interop.Camera2CameraInfo.from(option.logicalInfo)
        val ranges = cam2Info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        return ranges?.toList() ?: emptyList()
    }"""

content = content.replace(old_methods, new_methods)

with open("android-app/app/src/main/java/com/webdroid/app/CameraService.kt", "w") as f:
    f.write(content)
