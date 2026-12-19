package com.webdroid.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.concurrent.thread
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket

/**
 * H.265 encoder using Surface input mode.
 * Instead of receiving raw YUV byte arrays, the encoder exposes a Surface
 * that callers render to directly via EGL. This is more efficient and
 * allows capturing post-processed frames (e.g., with Bokeh applied).
 */
class CameraEncoder {
    interface CommandListener {
        fun onCommandReceived(command: String)
    }

    var commandListener: CommandListener? = null


    @Volatile private var mediaCodec: MediaCodec? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var commandSocket: ServerSocket? = null
    @Volatile private var commandClientSocket: Socket? = null
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var outputStream: OutputStream? = null
    @Volatile var isStreaming = false
        private set

    private var encoderWidth = 0
    private var encoderHeight = 0
    private var inputSurface: Surface? = null

    var onClientConnected: (() -> Unit)? = null
    var onClientDisconnected: (() -> Unit)? = null

    suspend fun startServer() = withContext(Dispatchers.IO) {
        try {
            serverSocket = ServerSocket(54321)
            commandSocket = ServerSocket(54322)
            Log.i(TAG, "TCP Servers started on ports 54321 and 54322")

            launch(Dispatchers.IO) {
                while (true) {
                    try {
                        val cmdClient = commandSocket?.accept() ?: break
                        cmdClient.tcpNoDelay = true
                        cmdClient.keepAlive = true
                        commandClientSocket = cmdClient
                        Log.i(TAG, "Command client connected from: ${cmdClient.inetAddress}")
                        val reader = BufferedReader(InputStreamReader(cmdClient.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            commandListener?.onCommandReceived(line)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Command socket error", e)
                    }
                }
            }

            while (true) {
                val socket = serverSocket?.accept() ?: break
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.sendBufferSize = 512 * 1024
                Log.i(TAG, "Desktop client connected from: ${socket.inetAddress}")
                clientSocket = socket
                outputStream = socket.getOutputStream()
                isStreaming = true

                // Notify service to initialize the encoder on connection
                onClientConnected?.invoke()

                var waitCount = 0
                while (mediaCodec == null && isStreaming) {
                    kotlinx.coroutines.delay(100)
                    waitCount++
                    if (waitCount % 10 == 0) {
                        Log.d(TAG, "Waiting for encoder... (${waitCount * 100}ms)")
                    }
                }

                if (mediaCodec != null) {
                    Log.i(TAG, "Encoder ready, starting drain loop")
                    drainEncoder()
                }

                isStreaming = false
                try { socket.close() } catch (_: Exception) {}
                outputStream = null
                clientSocket = null

                // Release encoder to save resources when disconnected
                releaseEncoder()
                onClientDisconnected?.invoke()

                Log.i(TAG, "Client disconnected, waiting for new connection...")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Server error", e)
        }
    }

    private var currentBitrate = 15_000_000 // default 15 Mbps
    private var currentFps = 30 // default 30 fps

    /**
     * Update target FPS for future encoder initializations.
     */
    fun setFps(fps: Int) {
        currentFps = fps
    }

    /**
     * Dynamically update the video bitrate without restarting the encoder.
     */
    fun setVideoBitrate(bitrate: Int) {
        currentBitrate = bitrate
        try {
            val params = android.os.Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate)
            mediaCodec?.setParameters(params)
            Log.i(TAG, "Dynamic bitrate changed to: $bitrate")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update bitrate", e)
        }
    }

    fun releaseEncoder() {
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (_: Exception) {}
        mediaCodec = null
        inputSurface?.release()
        inputSurface = null
        encoderWidth = 0
        encoderHeight = 0
    }

    /**
     * Initializes the HEVC encoder in Surface input mode.
     * Returns the input Surface that callers should render camera frames to.
     */
    fun initEncoder(width: Int, height: Int): Surface? {
        if (encoderWidth == width && encoderHeight == height && inputSurface != null && mediaCodec != null) {
            return inputSurface
        }

        releaseEncoder()

        try {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            
            val capabilities = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            val maxSupportedBitrate = capabilities.videoCapabilities.bitrateRange.upper
            val finalBitrate = if (currentBitrate > maxSupportedBitrate) maxSupportedBitrate else currentBitrate

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                val is10BitSupported = capabilities.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
                if (is10BitSupported) {
                    try {
                        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                    } catch (e: Exception) {
                        Log.w(TAG, "HDR 10-bit configuration for encoder skipped", e)
                    }
                } else {
                    Log.w(TAG, "HEVCProfileMain10 not supported by this codec, falling back to SDR")
                }
            }
            format.setInteger(MediaFormat.KEY_BIT_RATE, finalBitrate) 
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, currentFps)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            format.setInteger(MediaFormat.KEY_LATENCY, 0)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }

            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

            // createInputSurface() must be called AFTER configure() but BEFORE start()
            val surface = codec.createInputSurface()
            codec.start()

            encoderWidth = width
            encoderHeight = height
            inputSurface = surface
            mediaCodec = codec

            Log.i(TAG, "HEVC Encoder initialized (Surface mode): ${width}x${height}, ${finalBitrate/1_000_000} Mbps")
            return surface
        } catch (e: Exception) {
            Log.e(TAG, "Failed to init encoder", e)
            return null
        }
    }

    fun getInputSurface(): Surface? = inputSurface


    fun sendCommandReply(msg: String) {
        try {
            commandClientSocket?.getOutputStream()?.let { out ->
                out.write((msg + "\n").toByteArray())
                out.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending reply", e)
        }
    }
    private suspend fun drainEncoder() = withContext(Dispatchers.IO) {
        val codec = mediaCodec ?: return@withContext
        val bufferInfo = MediaCodec.BufferInfo()
        var reusableBuffer = ByteArray(256 * 1024)
        var frameCount = 0

        while (isStreaming) {
            try {
                val index = codec.dequeueOutputBuffer(bufferInfo, 10000)
                if (index >= 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && bufferInfo.size > 0) {
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        if (bufferInfo.size > reusableBuffer.size) {
                            reusableBuffer = ByteArray(bufferInfo.size)
                        }
                        buffer.get(reusableBuffer, 0, bufferInfo.size)

                        outputStream?.write(reusableBuffer, 0, bufferInfo.size)
                        outputStream?.flush()

                        frameCount++
                        if (frameCount == 1) Log.i(TAG, "First encoded frame sent! size=${bufferInfo.size}")
                        if (frameCount % 300 == 0) Log.d(TAG, "Sent $frameCount frames")
                    }
                    codec.releaseOutputBuffer(index, false)
                } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, "Encoder format changed: ${codec.outputFormat}")
                }
            } catch (e: Exception) {
                if (e !is java.net.SocketException && e !is java.io.IOException) {
                    Log.e(TAG, "MediaCodec or Encoder error", e)
                } else {
                    Log.i(TAG, "Client disconnected cleanly")
                }
                isStreaming = false
                try {
                    codec.stop()
                    codec.release()
                } catch (_: Exception) {}
                if (mediaCodec == codec) {
                    mediaCodec = null
                    inputSurface?.release()
                    inputSurface = null
                }
                break
            }
        }
        Log.i(TAG, "Drain loop ended after $frameCount frames")
    }

    fun stopServer() {
        isStreaming = false
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
            mediaCodec = null
            inputSurface?.release()
            inputSurface = null
            encoderWidth = 0
            encoderHeight = 0
            outputStream?.close()
            clientSocket?.close()
            serverSocket?.close()
            commandSocket?.close()
            commandSocket = null
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping server", e)
        }
    }

    companion object {
        private const val TAG = "CameraEncoder"
    }
}
