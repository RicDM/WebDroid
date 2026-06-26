import re

with open("android-app/app/src/main/res/layout/dialog_settings.xml", "r") as f:
    content = f.read()

# Replace tgResolution and tgFps with TextInputLayout and AutoCompleteTextView
res_block_old = """                <com.google.android.material.button.MaterialButtonToggleGroup
                    android:id="@+id/tgResolution"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginBottom="16dp"
                    app:singleSelection="true"
                    app:selectionRequired="true">
                    <com.google.android.material.button.MaterialButton
                        android:id="@+id/btnRes720"
                        style="@style/Widget.MaterialComponents.Button.OutlinedButton"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_weight="1"
                        android:text="720p" />
                    <com.google.android.material.button.MaterialButton
                        android:id="@+id/btnRes1080"
                        style="@style/Widget.MaterialComponents.Button.OutlinedButton"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_weight="1"
                        android:text="1080p" />
                    <com.google.android.material.button.MaterialButton
                        android:id="@+id/btnRes4K"
                        style="@style/Widget.MaterialComponents.Button.OutlinedButton"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_weight="1"
                        android:text="4K" />
                </com.google.android.material.button.MaterialButtonToggleGroup>"""

res_block_new = """                <com.google.android.material.textfield.TextInputLayout
                    style="@style/Widget.MaterialComponents.TextInputLayout.OutlinedBox.ExposedDropdownMenu"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginBottom="16dp"
                    app:boxStrokeColor="#00E5FF"
                    app:boxBackgroundColor="#1A000000"
                    app:endIconTint="#DDDDDD"
                    android:textColorHint="#AAAAAA">
                    <AutoCompleteTextView
                        android:id="@+id/spinnerResolution"
                        android:layout_width="match_parent"
                        android:layout_height="wrap_content"
                        android:inputType="none"
                        android:textColor="#FFFFFF"
                        android:padding="12dp"
                        android:background="@null" />
                </com.google.android.material.textfield.TextInputLayout>"""

fps_block_old = """                <com.google.android.material.button.MaterialButtonToggleGroup
                    android:id="@+id/tgFps"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    app:singleSelection="true"
                    app:selectionRequired="true">
                    <com.google.android.material.button.MaterialButton
                        android:id="@+id/btnFps30"
                        style="@style/Widget.MaterialComponents.Button.OutlinedButton"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_weight="1"
                        android:text="30 FPS" />
                    <com.google.android.material.button.MaterialButton
                        android:id="@+id/btnFps60"
                        style="@style/Widget.MaterialComponents.Button.OutlinedButton"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_weight="1"
                        android:text="60 FPS" />
                </com.google.android.material.button.MaterialButtonToggleGroup>"""

fps_block_new = """                <com.google.android.material.textfield.TextInputLayout
                    style="@style/Widget.MaterialComponents.TextInputLayout.OutlinedBox.ExposedDropdownMenu"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    app:boxStrokeColor="#00E5FF"
                    app:boxBackgroundColor="#1A000000"
                    app:endIconTint="#DDDDDD"
                    android:textColorHint="#AAAAAA">
                    <AutoCompleteTextView
                        android:id="@+id/spinnerFps"
                        android:layout_width="match_parent"
                        android:layout_height="wrap_content"
                        android:inputType="none"
                        android:textColor="#FFFFFF"
                        android:padding="12dp"
                        android:background="@null" />
                </com.google.android.material.textfield.TextInputLayout>"""

content = content.replace(res_block_old, res_block_new)
content = content.replace(fps_block_old, fps_block_new)

with open("android-app/app/src/main/res/layout/dialog_settings.xml", "w") as f:
    f.write(content)
