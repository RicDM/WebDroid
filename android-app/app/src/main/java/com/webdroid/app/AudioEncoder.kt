package com.webdroid.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

class AudioEncoder {

    @Volatile private var isStreaming = false
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var outputStream: OutputStream? = null

    private var audioRecord: AudioRecord? = null
    private var mediaCodec: MediaCodec? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    companion object {
        private const val TAG = "AudioEncoder"
        private const val SAMPLE_RATE = 44100
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    suspend fun startServer() = withContext(Dispatchers.IO) {
        try {
            serverSocket = ServerSocket(54324)
            Log.i(TAG, "Audio TCP Server started on port 54324")

            while (true) {
                val socket = serverSocket?.accept() ?: break
                Log.i(TAG, "Audio client connected from: ${socket.inetAddress}")
                clientSocket = socket
                outputStream = socket.getOutputStream()
                isStreaming = true

                startAudioCaptureAndEncoding()

                isStreaming = false
                stopAudio()
                try { socket.close() } catch (_: Exception) {}
                clientSocket = null
                outputStream = null
                Log.i(TAG, "Audio client disconnected")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Audio Server error", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCaptureAndEncoding() {
        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val bufferSize = minBufferSize

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, // Best for echo/noise cancellation
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )

            val audioSessionId = audioRecord?.audioSessionId
            if (audioSessionId != null && audioSessionId != 0) {
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(audioSessionId)
                    noiseSuppressor?.enabled = true
                    Log.i(TAG, "NoiseSuppressor enabled")
                }
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(audioSessionId)
                    echoCanceler?.enabled = true
                    Log.i(TAG, "AcousticEchoCanceler enabled")
                }
            }

            // Init AAC Encoder
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 64000) // 64kbps
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize)
            // Do not rely on KEY_IS_ADTS as many OEMs ignore it. We will add headers manually.
            format.setInteger(MediaFormat.KEY_IS_ADTS, 0)

            mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            mediaCodec?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            mediaCodec?.start()

            audioRecord?.startRecording()
            Log.i(TAG, "Audio recording and encoding started")

            val audioBuffer = ByteArray(bufferSize)
            val codec = mediaCodec ?: return
            val bufferInfo = MediaCodec.BufferInfo()

            while (isStreaming) {
                val readResult = audioRecord?.read(audioBuffer, 0, minBufferSize) ?: 0
                if (readResult > 0) {
                    val inputBufferIndex = codec.dequeueInputBuffer(10000)
                    if (inputBufferIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputBufferIndex)
                        inputBuffer?.clear()
                        inputBuffer?.put(audioBuffer, 0, readResult)
                        codec.queueInputBuffer(inputBufferIndex, 0, readResult, System.nanoTime() / 1000, 0)
                    }

                    var outputBufferIndex = codec.dequeueOutputBuffer(bufferInfo, 10000)
                    while (outputBufferIndex >= 0) {
                        val outputBuffer = codec.getOutputBuffer(outputBufferIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                            val data = ByteArray(bufferInfo.size + 7)
                            addADTStoPacket(data, data.size)
                            outputBuffer.get(data, 7, bufferInfo.size)
                            
                            try {
                                outputStream?.write(data)
                                outputStream?.flush()
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to send audio chunk, client likely disconnected")
                                isStreaming = false
                                break
                            }
                        }
                        codec.releaseOutputBuffer(outputBufferIndex, false)
                        outputBufferIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
                    }
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error in audio capture/encoding", e)
            isStreaming = false
        }
    }

    private fun addADTStoPacket(packet: ByteArray, packetLen: Int) {
        val profile = 2 // AAC LC
        val freqIdx = 4 // 44.1KHz
        val chanCfg = 1 // CPE (1 channel)

        packet[0] = 0xFF.toByte()
        packet[1] = 0xF9.toByte()
        packet[2] = (((profile - 1) shl 6) + (freqIdx shl 2) + (chanCfg shr 2)).toByte()
        packet[3] = (((chanCfg and 3) shl 6) + (packetLen shr 11)).toByte()
        packet[4] = ((packetLen and 0x7FF) shr 3).toByte()
        packet[5] = (((packetLen and 7) shl 5) + 0x1F).toByte()
        packet[6] = 0xFC.toByte()
    }

    private fun stopAudio() {
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {}
        noiseSuppressor = null

        try {
            echoCanceler?.release()
        } catch (_: Exception) {}
        echoCanceler = null

        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (_: Exception) {}
        mediaCodec = null
    }

    fun stopServer() {
        isStreaming = false
        stopAudio()
        try {
            outputStream?.close()
            clientSocket?.close()
            serverSocket?.close()
        } catch (_: Exception) {}
    }
}
