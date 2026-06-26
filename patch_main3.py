import re

with open("android-app/app/src/main/java/com/webdroid/app/MainActivity.kt", "r") as f:
    content = f.read()

# Replace block from updateDynamicUI(service, btnRes4K, tgResolution, tvBitrateStatus) to end of switchBokeh
old_block = """            updateDynamicUI(service, btnRes4K, tgResolution, tvBitrateStatus)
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
        }"""

new_block = """            // We removed dynamic UI update for 4K button, handled automatically via resolution lists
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
        }"""

content = content.replace(old_block, new_block)

with open("android-app/app/src/main/java/com/webdroid/app/MainActivity.kt", "w") as f:
    f.write(content)
