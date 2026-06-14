with open("app/src/main/java/com/webdroid/app/CameraEncoder.kt", "r") as f:
    content = f.read()

# Add BITRATE_MODE_VBR
replacement = """            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, finalBitrate) 
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)"""

content = content.replace("""            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, finalBitrate) """, replacement)

with open("app/src/main/java/com/webdroid/app/CameraEncoder.kt", "w") as f:
    f.write(content)
print("Done")
