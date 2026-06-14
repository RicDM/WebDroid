from PIL import Image
import os

sizes = {
    'mdpi': 48,
    'hdpi': 72,
    'xhdpi': 96,
    'xxhdpi': 144,
    'xxxhdpi': 192
}

src_image_path = "/home/rdm/.gemini/antigravity-ide/brain/c2a179f0-8bf9-44cf-8987-cc1add032908/webdroid_icon_1781468604678.png"
base_dir = "app/src/main/res"

img = Image.open(src_image_path).convert("RGBA")

for density, size in sizes.items():
    resized = img.resize((size, size), Image.Resampling.LANCZOS)
    
    # Save standard
    out_dir = os.path.join(base_dir, f"mipmap-{density}")
    os.makedirs(out_dir, exist_ok=True)
    
    resized.save(os.path.join(out_dir, "ic_launcher.png"))
    resized.save(os.path.join(out_dir, "ic_launcher_round.png"))

print("Icons generated successfully!")
