import numpy as np
from PIL import Image
import os

def create_neutral_lut(size=64):
    grid = int(np.round(np.cbrt(size))) # for 64, cbrt is 4. wait, size=64. The total number of cubes is 64. So 8x8 squares.
    # 64 squares total.
    width = 8 * size
    height = 8 * size
    lut = np.zeros((height, width, 3), dtype=np.uint8)
    for b in range(size):
        for g in range(size):
            for r in range(size):
                x = (b % 8) * size + r
                y = (b // 8) * size + g
                lut[y, x, 0] = r * 255 // (size - 1)
                lut[y, x, 1] = g * 255 // (size - 1)
                lut[y, x, 2] = b * 255 // (size - 1)
    return lut

def apply_cinematic(lut):
    out = np.copy(lut).astype(np.float32) / 255.0
    # Increase contrast
    out = np.clip((out - 0.5) * 1.2 + 0.5, 0, 1)
    # Push shadows to teal, highlights to orange
    r, g, b = out[:,:,0], out[:,:,1], out[:,:,2]
    out[:,:,0] = np.clip(r + (1.0 - r) * 0.1 - r * 0.1, 0, 1) # Red adjustments
    out[:,:,1] = np.clip(g + (1.0 - g) * 0.05, 0, 1) # Green adjustments
    out[:,:,2] = np.clip(b + b * 0.2 - (1.0 - b) * 0.1, 0, 1) # Blue adjustments
    return (out * 255).astype(np.uint8)

def apply_bw(lut):
    out = np.copy(lut).astype(np.float32) / 255.0
    r, g, b = out[:,:,0], out[:,:,1], out[:,:,2]
    luma = 0.299 * r + 0.587 * g + 0.114 * b
    out[:,:,0] = luma
    out[:,:,1] = luma
    out[:,:,2] = luma
    out = np.clip((out - 0.5) * 1.5 + 0.5, 0, 1)
    return (out * 255).astype(np.uint8)

def apply_warm(lut):
    out = np.copy(lut).astype(np.float32) / 255.0
    out[:,:,0] = np.clip(out[:,:,0] * 1.1, 0, 1)
    out[:,:,1] = np.clip(out[:,:,1] * 1.05, 0, 1)
    out[:,:,2] = np.clip(out[:,:,2] * 0.9, 0, 1)
    return (out * 255).astype(np.uint8)

os.makedirs('android-app/app/src/main/res/drawable-nodpi', exist_ok=True)

neutral = create_neutral_lut()
cinematic = apply_cinematic(neutral)
bw = apply_bw(neutral)
warm = apply_warm(neutral)

Image.fromarray(neutral).save('android-app/app/src/main/res/drawable-nodpi/lut_neutral.png')
Image.fromarray(cinematic).save('android-app/app/src/main/res/drawable-nodpi/lut_cinematic.png')
Image.fromarray(bw).save('android-app/app/src/main/res/drawable-nodpi/lut_bw.png')
Image.fromarray(warm).save('android-app/app/src/main/res/drawable-nodpi/lut_warm.png')
print("LUTs generated.")
