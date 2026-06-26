import re

with open("android-app/app/src/main/java/com/webdroid/app/MainActivity.kt", "r") as f:
    content = f.read()

# Replace the views fetch logic
old_views = """        val tgResolution = view.findViewById<MaterialButtonToggleGroup>(R.id.tgResolution)
        val tgFps = view.findViewById<MaterialButtonToggleGroup>(R.id.tgFps)
        val tgBitrate = view.findViewById<MaterialButtonToggleGroup>(R.id.tgBitrate)
        val switchBokeh = view.findViewById<SwitchMaterial>(R.id.switchBokeh)
        val tvBlurMode = view.findViewById<TextView>(R.id.tvBlurMode)
        val tvBitrateStatus = view.findViewById<TextView>(R.id.tvBitrateStatus)

        val btnRes4K = view.findViewById<android.widget.Button>(R.id.btnRes4K)"""

new_views = """        val spinnerResolution = view.findViewById<AutoCompleteTextView>(R.id.spinnerResolution)
        val spinnerFps = view.findViewById<AutoCompleteTextView>(R.id.spinnerFps)
        val tgBitrate = view.findViewById<MaterialButtonToggleGroup>(R.id.tgBitrate)
        val switchBokeh = view.findViewById<SwitchMaterial>(R.id.switchBokeh)
        val tvBlurMode = view.findViewById<TextView>(R.id.tvBlurMode)
        val tvBitrateStatus = view.findViewById<TextView>(R.id.tvBitrateStatus)"""

content = content.replace(old_views, new_views)

# Now, we need to rewrite the initialization of resolution and FPS.
# The easiest way is to use a regex to replace everything between "            // --- Resolution ---"
# and "            // --- Bitrate ---"
pattern = r"            // --- Resolution ---.*?// --- Bitrate ---"

new_logic = """            // --- Dynamic Resolution ---
            val resolutions = service.getSupportedResolutions()
            val resStrings = resolutions.map { "${it.width}x${it.height}" }
            if (resStrings.isNotEmpty()) {
                val resAdapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, resStrings)
                spinnerResolution.setAdapter(resAdapter)
                
                // Find current selection
                val currentResString = "${service.targetResolutionWidth}x${service.targetResolutionHeight}"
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
                
                val currentFpsString = "${service.targetFps} FPS"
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
            
            // Re-populate on camera switch
            spinnerCamera.setOnItemClickListener { _, _, position, _ ->
                service.selectCamera(position)
                // Dismiss dialog and reopen to refresh capabilities easily, or just update adapters.
                // For simplicity, we just close the dialog. The user can reopen to see new limits.
                dialog.dismiss()
            }

            // --- Bitrate ---"""

content = re.sub(pattern, new_logic, content, flags=re.DOTALL)

with open("android-app/app/src/main/java/com/webdroid/app/MainActivity.kt", "w") as f:
    f.write(content)
