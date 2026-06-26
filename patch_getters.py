import re

with open("android-app/app/src/main/java/com/webdroid/app/CameraService.kt", "r") as f:
    content = f.read()

# Replace the variables with properties holding a public getter, or just add explicit fun
new_getters = """
    fun getCurrentTargetResolutionWidth() = targetResolutionWidth
    fun getCurrentTargetResolutionHeight() = targetResolutionHeight
    fun getCurrentTargetFps() = targetFps
"""

content = content.replace("    private fun saveSettings() {", new_getters + "\n    private fun saveSettings() {")

with open("android-app/app/src/main/java/com/webdroid/app/CameraService.kt", "w") as f:
    f.write(content)

with open("android-app/app/src/main/java/com/webdroid/app/MainActivity.kt", "r") as f:
    content = f.read()

content = content.replace("service.targetResolutionWidth", "service.getCurrentTargetResolutionWidth()")
content = content.replace("service.targetResolutionHeight", "service.getCurrentTargetResolutionHeight()")
content = content.replace("service.targetFps", "service.getCurrentTargetFps()")

with open("android-app/app/src/main/java/com/webdroid/app/MainActivity.kt", "w") as f:
    f.write(content)

