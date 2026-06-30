package com.webdroid.app

import android.graphics.Bitmap
import android.graphics.Color
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

object CubeParser {

    class Lut3D(val size: Int, val data: FloatArray) {
        fun sample(r: Float, g: Float, b: Float): FloatArray {
            // Trilinear interpolation
            val rIdx = r * (size - 1)
            val gIdx = g * (size - 1)
            val bIdx = b * (size - 1)

            val r0 = rIdx.toInt().coerceIn(0, size - 1)
            val r1 = (r0 + 1).coerceIn(0, size - 1)
            val g0 = gIdx.toInt().coerceIn(0, size - 1)
            val g1 = (g0 + 1).coerceIn(0, size - 1)
            val b0 = bIdx.toInt().coerceIn(0, size - 1)
            val b1 = (b0 + 1).coerceIn(0, size - 1)

            val rd = rIdx - r0
            val gd = gIdx - g0
            val bd = bIdx - b0

            val c000 = getColor(r0, g0, b0)
            val c100 = getColor(r1, g0, b0)
            val c010 = getColor(r0, g1, b0)
            val c110 = getColor(r1, g1, b0)
            val c001 = getColor(r0, g0, b1)
            val c101 = getColor(r1, g0, b1)
            val c011 = getColor(r0, g1, b1)
            val c111 = getColor(r1, g1, b1)

            val c00 = mix(c000, c100, rd)
            val c10 = mix(c010, c110, rd)
            val c01 = mix(c001, c101, rd)
            val c11 = mix(c011, c111, rd)

            val c0 = mix(c00, c10, gd)
            val c1 = mix(c01, c11, gd)

            return mix(c0, c1, bd)
        }

        private fun getColor(r: Int, g: Int, b: Int): FloatArray {
            val idx = (b * size * size + g * size + r) * 3
            return floatArrayOf(data[idx], data[idx + 1], data[idx + 2])
        }

        private fun mix(c1: FloatArray, c2: FloatArray, a: Float): FloatArray {
            return floatArrayOf(
                c1[0] * (1 - a) + c2[0] * a,
                c1[1] * (1 - a) + c2[1] * a,
                c1[2] * (1 - a) + c2[2] * a
            )
        }
    }

    fun parseCubeAndGenerateBitmap(inputStream: InputStream): Bitmap? {
        val reader = BufferedReader(InputStreamReader(inputStream))
        var size = 0
        val dataList = mutableListOf<Float>()

        try {
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line!!.trim()
                if (l.isEmpty() || l.startsWith("#")) continue

                if (l.startsWith("LUT_3D_SIZE")) {
                    size = l.split(Regex("\\s+"))[1].toInt()
                } else if (l.matches(Regex("^-?\\d*\\.?\\d+\\s+-?\\d*\\.?\\d+\\s+-?\\d*\\.?\\d+$"))) {
                    val parts = l.split(Regex("\\s+"))
                    dataList.add(parts[0].toFloat())
                    dataList.add(parts[1].toFloat())
                    dataList.add(parts[2].toFloat())
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }

        if (size == 0 || dataList.size != size * size * size * 3) {
            return null
        }

        val lut3D = Lut3D(size, dataList.toFloatArray())
        val targetSize = 64
        val targetWidth = targetSize * 8
        val targetHeight = targetSize * 8
        
        val pixels = IntArray(targetWidth * targetHeight)

        for (b in 0 until targetSize) {
            for (g in 0 until targetSize) {
                for (r in 0 until targetSize) {
                    val x = (b % 8) * targetSize + r
                    val y = (b / 8) * targetSize + g

                    val rNorm = r.toFloat() / (targetSize - 1)
                    val gNorm = g.toFloat() / (targetSize - 1)
                    val bNorm = b.toFloat() / (targetSize - 1)

                    val sampled = lut3D.sample(rNorm, gNorm, bNorm)
                    
                    val outR = (sampled[0].coerceIn(0f, 1f) * 255).toInt()
                    val outG = (sampled[1].coerceIn(0f, 1f) * 255).toInt()
                    val outB = (sampled[2].coerceIn(0f, 1f) * 255).toInt()
                    
                    pixels[y * targetWidth + x] = Color.rgb(outR, outG, outB)
                }
            }
        }

        return Bitmap.createBitmap(pixels, targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
    }
}
