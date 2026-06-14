with open("app/src/main/java/com/webdroid/app/CameraService.kt", "r") as f:
    content = f.read()

replacement = """    private var targetResolutionHeight = 1080
    private var targetFps = 30
    private var isBokehEnabled = true
    private var bitrateLevel = 1

    fun getBitrateLevel(): Int = bitrateLevel"""

content = content.replace("""    private var targetResolutionHeight = 1080
    private var targetFps = 30
    private var isBokehEnabled = true""", replacement)

with open("app/src/main/java/com/webdroid/app/CameraService.kt", "w") as f:
    f.write(content)
