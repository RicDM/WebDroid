with open("app/src/main/res/layout/dialog_settings.xml", "r") as f:
    content = f.read()

# Replace the root LinearLayout with a ScrollView
# First, change the root tag
content = content.replace('<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"\n    xmlns:app="http://schemas.android.com/apk/res-auto"\n    android:layout_width="match_parent"\n    android:layout_height="wrap_content"\n    android:orientation="vertical"\n    android:padding="32dp"\n    android:background="@drawable/bg_dialog">', 
'''<ScrollView xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:app="http://schemas.android.com/apk/res-auto"
    android:layout_width="match_parent"
    android:layout_height="wrap_content"
    android:background="@drawable/bg_dialog">

    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:orientation="vertical"
        android:padding="32dp">''')

# Close the ScrollView at the end
content = content.replace('</LinearLayout>', '</LinearLayout>\n</ScrollView>')

with open("app/src/main/res/layout/dialog_settings.xml", "w") as f:
    f.write(content)

print("Done")
