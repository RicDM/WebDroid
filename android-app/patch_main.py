import re

with open("app/src/main/java/com/webdroid/app/MainActivity.kt", "r") as f:
    content = f.read()

# Add tvBitrateStatus
content = content.replace("val tvBlurMode = view.findViewById<TextView>(R.id.tvBlurMode)", "val tvBlurMode = view.findViewById<TextView>(R.id.tvBlurMode)\n        val tvBitrateStatus = view.findViewById<TextView>(R.id.tvBitrateStatus)")

# Add a helper to update tvBitrateStatus and btnRes4K visibility
helper = """    private fun updateDynamicUI(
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
    }"""

# Insert the helper
content = content.replace("    private fun updateBlurModeUI", helper + "\n\n    private fun updateBlurModeUI")

# Change bitrate loading
content = content.replace("val bitrate = service.getVideoBitrate()", "val bitrate = service.getBitrateLevel()")
content = content.replace("""            tgBitrate.check(when {
                bitrate <= 2_000_000 -> R.id.btnBitrateLow
                bitrate <= 10_000_000 -> R.id.btnBitrateMedium
                else -> R.id.btnBitrateHigh
            })""", """            tgBitrate.check(when (bitrate) {
                0 -> R.id.btnBitrateLow
                1 -> R.id.btnBitrateMedium
                else -> R.id.btnBitrateHigh
            })""")

# Add btnRes4K resolution
content = content.replace("        cameraService?.let { service ->", "        val btnRes4K = view.findViewById<android.widget.Button>(R.id.btnRes4K)\n\n        cameraService?.let { service ->")

# Add updateDynamicUI call when camera is selected
content = content.replace("""                    service.selectCamera(position)
                    updateBlurModeUI(service, switchBokeh, tvBlurMode)
                }""", """                    service.selectCamera(position)
                    updateBlurModeUI(service, switchBokeh, tvBlurMode)
                    updateDynamicUI(service, btnRes4K, tgResolution, tvBitrateStatus)
                }""")

# Add updateDynamicUI at the end of the init block
content = content.replace("""            // --- Bokeh / Blur ---
            switchBokeh.isChecked = service.isBokehEnabled()
            updateBlurModeUI(service, switchBokeh, tvBlurMode)
        }""", """            // --- Bokeh / Blur ---
            switchBokeh.isChecked = service.isBokehEnabled()
            updateBlurModeUI(service, switchBokeh, tvBlurMode)
            updateDynamicUI(service, btnRes4K, tgResolution, tvBitrateStatus)
        }""")

# Add updateDynamicUI call on tg changes
content = content.replace("""                    R.id.btnRes4K -> cameraService?.setTargetResolution(3840, 2160)
                }
            }
        }""", """                    R.id.btnRes4K -> cameraService?.setTargetResolution(3840, 2160)
                }
                cameraService?.let { updateDynamicUI(it, btnRes4K, tgResolution, tvBitrateStatus) }
            }
        }""")

content = content.replace("""                    R.id.btnFps60 -> cameraService?.setTargetFps(60)
                }
            }
        }""", """                    R.id.btnFps60 -> cameraService?.setTargetFps(60)
                }
                cameraService?.let { updateDynamicUI(it, btnRes4K, tgResolution, tvBitrateStatus) }
            }
        }""")

content = content.replace("""                    R.id.btnBitrateLow -> cameraService?.setVideoBitrate(2_000_000)
                    R.id.btnBitrateMedium -> cameraService?.setVideoBitrate(10_000_000)
                    R.id.btnBitrateHigh -> cameraService?.setVideoBitrate(Int.MAX_VALUE) // CameraEncoder limitará ao máximo
                }
            }
        }""", """                    R.id.btnBitrateLow -> cameraService?.setVideoBitrateLevel(0)
                    R.id.btnBitrateMedium -> cameraService?.setVideoBitrateLevel(1)
                    R.id.btnBitrateHigh -> cameraService?.setVideoBitrateLevel(2)
                }
                cameraService?.let { updateDynamicUI(it, btnRes4K, tgResolution, tvBitrateStatus) }
            }
        }""")


with open("app/src/main/java/com/webdroid/app/MainActivity.kt", "w") as f:
    f.write(content)
print("Done MainActivity")
