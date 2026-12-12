package com.webdroid.app

import android.graphics.Bitmap
import android.util.Log
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.StringTokenizer

object CubeParser {
    private const val TAG = "CubeParser"

    fun parseCubeAndGenerateBitmap(inputStream: InputStream): Bitmap? {
        val reader = BufferedReader(InputStreamReader(inputStream), 32768)
        var size = 0
        var dataArray: FloatArray? = null
        var dataIndex = 0
        var fallbackList: java.util.ArrayList<Float>? = null

        try {
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line!!.trim()
                if (l.isEmpty() || l.startsWith("#")) continue

                // Check for size header: LUT_3D_SIZE <size>
                if (l.startsWith("LUT_3D_SIZE", ignoreCase = true)) {
                    val tokenizer = StringTokenizer(l)
                    tokenizer.nextToken() // Skip LUT_3D_SIZE
                    if (tokenizer.hasMoreTokens()) {
                        size = tokenizer.nextToken().toIntOrNull() ?: 0
                        if (size in 2..256) {
                            dataArray = FloatArray(size * size * size * 3)
                        }
                    }
                    continue
                }

                // Skip non-data metadata keywords (e.g. TITLE, DOMAIN_MIN, DOMAIN_MAX, etc.)
                val firstChar = l[0]
                if (firstChar.isLetter()) {
                    continue
                }

                // Data row: 3 floating point numbers (R G B)
                val tokenizer = StringTokenizer(l)
                if (tokenizer.countTokens() >= 3) {
                    val r = tokenizer.nextToken().toFloatOrNull()
                    val g = tokenizer.nextToken().toFloatOrNull()
                    val b = tokenizer.nextToken().toFloatOrNull()

                    if (r != null && g != null && b != null) {
                        val arr = dataArray
                        if (arr != null && dataIndex + 2 < arr.size) {
                            arr[dataIndex++] = r
                            arr[dataIndex++] = g
                            arr[dataIndex++] = b
                        } else {
                            if (fallbackList == null) {
                                fallbackList = java.util.ArrayList(33 * 33 * 33 * 3)
                            }
                            fallbackList.add(r)
                            fallbackList.add(g)
                            fallbackList.add(b)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception parsing .cube stream", e)
            return null
        }

        if (size == 0 && fallbackList != null) {
            // In case LUT_3D_SIZE was not declared before data, try to deduce cube root
            val numEntries = fallbackList.size / 3
            val cbrt = Math.round(Math.cbrt(numEntries.toDouble())).toInt()
            if (cbrt * cbrt * cbrt == numEntries) {
                size = cbrt
            }
        }

        val totalExpected = size * size * size * 3
        val lutData: FloatArray = when {
            dataArray != null && dataIndex == totalExpected -> dataArray
            fallbackList != null && size > 0 && fallbackList.size == totalExpected -> {
                val arr = FloatArray(fallbackList.size)
                for (i in 0 until fallbackList.size) {
                    arr[i] = fallbackList[i]
                }
                arr
            }
            else -> {
                Log.e(TAG, "Incomplete .cube data: size=$size, indexed=$dataIndex, fallbackCount=${fallbackList?.size ?: 0}")
                return null
            }
        }

        Log.i(TAG, "Parsed .cube successfully with size $size ($totalExpected floats). Building 512x512 LUT texture...")

        // Generate standard 512x512 2D representation (8x8 tiles of 64x64) with trilinear interpolation
        val targetTileSize = 64
        val targetWidth = targetTileSize * 8  // 512
        val targetHeight = targetTileSize * 8 // 512
        val pixels = IntArray(targetWidth * targetHeight)

        val sizeMinusOne = size - 1
        val sizeSq = size * size
        val normFactor = 1.0f / (targetTileSize - 1)

        for (bTile in 0 until targetTileSize) {
            val bNorm = bTile * normFactor
            val bIdx = bNorm * sizeMinusOne
            val b0 = bIdx.toInt().coerceIn(0, sizeMinusOne)
            val b1 = (b0 + 1).coerceIn(0, sizeMinusOne)
            val bd = bIdx - b0

            val quadX = (bTile % 8) * targetTileSize
            val quadY = (bTile / 8) * targetTileSize

            val b0Offset = b0 * sizeSq
            val b1Offset = b1 * sizeSq

            for (gTile in 0 until targetTileSize) {
                val gNorm = gTile * normFactor
                val gIdx = gNorm * sizeMinusOne
                val g0 = gIdx.toInt().coerceIn(0, sizeMinusOne)
                val g1 = (g0 + 1).coerceIn(0, sizeMinusOne)
                val gd = gIdx - g0

                val y = quadY + gTile
                val yRowOffset = y * targetWidth

                val g0b0 = (b0Offset + g0 * size)
                val g1b0 = (b0Offset + g1 * size)
                val g0b1 = (b1Offset + g0 * size)
                val g1b1 = (b1Offset + g1 * size)

                for (rTile in 0 until targetTileSize) {
                    val rNorm = rTile * normFactor
                    val rIdx = rNorm * sizeMinusOne
                    val r0 = rIdx.toInt().coerceIn(0, sizeMinusOne)
                    val r1 = (r0 + 1).coerceIn(0, sizeMinusOne)
                    val rd = rIdx - r0

                    val x = quadX + rTile

                    val i000 = (g0b0 + r0) * 3
                    val i100 = (g0b0 + r1) * 3
                    val i010 = (g1b0 + r0) * 3
                    val i110 = (g1b0 + r1) * 3
                    val i001 = (g0b1 + r0) * 3
                    val i101 = (g0b1 + r1) * 3
                    val i011 = (g1b1 + r0) * 3
                    val i111 = (g1b1 + r1) * 3

                    // Channel 0 (Red)
                    val c00_r = lutData[i000] * (1f - rd) + lutData[i100] * rd
                    val c10_r = lutData[i010] * (1f - rd) + lutData[i110] * rd
                    val c01_r = lutData[i001] * (1f - rd) + lutData[i101] * rd
                    val c11_r = lutData[i011] * (1f - rd) + lutData[i111] * rd
                    val c0_r = c00_r * (1f - gd) + c10_r * gd
                    val c1_r = c01_r * (1f - gd) + c11_r * gd
                    val outR = (c0_r * (1f - bd) + c1_r * bd).coerceIn(0f, 1f)

                    // Channel 1 (Green)
                    val c00_g = lutData[i000 + 1] * (1f - rd) + lutData[i100 + 1] * rd
                    val c10_g = lutData[i010 + 1] * (1f - rd) + lutData[i110 + 1] * rd
                    val c01_g = lutData[i001 + 1] * (1f - rd) + lutData[i101 + 1] * rd
                    val c11_g = lutData[i011 + 1] * (1f - rd) + lutData[i111 + 1] * rd
                    val c0_g = c00_g * (1f - gd) + c10_g * gd
                    val c1_g = c01_g * (1f - gd) + c11_g * gd
                    val outG = (c0_g * (1f - bd) + c1_g * bd).coerceIn(0f, 1f)

                    // Channel 2 (Blue)
                    val c00_b = lutData[i000 + 2] * (1f - rd) + lutData[i100 + 2] * rd
                    val c10_b = lutData[i010 + 2] * (1f - rd) + lutData[i110 + 2] * rd
                    val c01_b = lutData[i001 + 2] * (1f - rd) + lutData[i101 + 2] * rd
                    val c11_b = lutData[i011 + 2] * (1f - rd) + lutData[i111 + 2] * rd
                    val c0_b = c00_b * (1f - gd) + c10_b * gd
                    val c1_b = c01_b * (1f - gd) + c11_b * gd
                    val outB = (c0_b * (1f - bd) + c1_b * bd).coerceIn(0f, 1f)

                    val ir = (outR * 255.0f + 0.5f).toInt()
                    val ig = (outG * 255.0f + 0.5f).toInt()
                    val ib = (outB * 255.0f + 0.5f).toInt()

                    pixels[yRowOffset + x] = (-0x1000000) or (ir shl 16) or (ig shl 8) or ib
                }
            }
        }

        return Bitmap.createBitmap(pixels, targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
    }
}
