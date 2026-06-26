import re

with open("android-app/app/src/main/java/com/webdroid/app/MainActivity.kt", "r") as f:
    content = f.read()

# We need to remove the old updateDynamicUI method entirely
update_dynamic_ui = r"    private fun updateDynamicUI\(.*?\}\n\n"
content = re.sub(update_dynamic_ui, "", content, flags=re.DOTALL)

# And fix the first spinnerCamera.setOnItemClickListener which was left behind
# and references btnRes4K which no longer exists.
# We will just remove it, as we added a new one in the previous patch anyway.

old_listener = """                spinnerCamera.setOnItemClickListener { _, _, position, _ ->
                    service.selectCamera(position)
                    updateBlurModeUI(service, switchBokeh, tvBlurMode)
                    updateDynamicUI(service, btnRes4K, tgResolution, tvBitrateStatus)
                }"""

content = content.replace(old_listener, "")

with open("android-app/app/src/main/java/com/webdroid/app/MainActivity.kt", "w") as f:
    f.write(content)
