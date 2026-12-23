package com.phoslit.app.lut

import com.phoslit.app.core.CubeLut
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

object CubeLutParser {

    fun parse(bytes: ByteArray, fallbackTitle: String = "Untitled LUT"): CubeLut {
        var title = fallbackTitle
        var size = -1
        var values: FloatArray? = null
        var valueCount = 0
        val overflowValues = ArrayList<Float>()

        BufferedReader(InputStreamReader(ByteArrayInputStream(bytes), StandardCharsets.UTF_8)).use { reader ->
            var rawLine: String? = reader.readLine()
            while (rawLine != null) {
                val commentIndex = rawLine.indexOf('#')
                val line = (if (commentIndex >= 0) rawLine.substring(0, commentIndex) else rawLine).trim()
                if (line.isNotEmpty()) {
                    when {
                        line.startsWith("TITLE", ignoreCase = true) -> {
                            val parsedTitle = line.substring(5).trim().trim('"').trim()
                            if (parsedTitle.isNotEmpty()) {
                                title = parsedTitle
                            }
                        }

                        line.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                            val tokens = line.split(Regex("\\s+"))
                            require(tokens.size >= 2) { "Invalid LUT_3D_SIZE directive: $line" }
                            val parsedSize = tokens[1].toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid LUT_3D_SIZE value: ${tokens[1]}")
                            require(parsedSize in 2..129) { "Unsupported LUT_3D_SIZE: $parsedSize" }
                            size = parsedSize
                            val expected = size * size * size * 3
                            values = FloatArray(expected)
                            if (overflowValues.isNotEmpty()) {
                                for (v in overflowValues) {
                                    require(valueCount < expected) {
                                        "LUT contains more entries than expected for ${size}x${size}x${size}"
                                    }
                                    values!![valueCount++] = v
                                }
                                overflowValues.clear()
                            }
                        }

                        line.startsWith("DOMAIN_MIN", ignoreCase = true) ||
                            line.startsWith("DOMAIN_MAX", ignoreCase = true) ||
                            line.startsWith("LUT_1D_SIZE", ignoreCase = true) ||
                            line.startsWith("LUT_1D_INPUT_RANGE", ignoreCase = true) ||
                            line.startsWith("LUT_3D_INPUT_RANGE", ignoreCase = true) -> {
                            // Ignored metadata directives per specification
                        }

                        else -> {
                            val parts = line.split(Regex("\\s+"))
                            if (parts.size == 3) {
                                val r = parts[0].toFloatOrNull()
                                val g = parts[1].toFloatOrNull()
                                val b = parts[2].toFloatOrNull()
                                if (r != null && g != null && b != null) {
                                    val arr = values
                                    if (arr != null) {
                                        if (valueCount + 3 <= arr.size) {
                                            arr[valueCount++] = r.coerceIn(0f, 1f)
                                            arr[valueCount++] = g.coerceIn(0f, 1f)
                                            arr[valueCount++] = b.coerceIn(0f, 1f)
                                        } else {
                                            // Record overflow so validation fails accurately
                                            valueCount += 3
                                        }
                                    } else {
                                        overflowValues.add(r.coerceIn(0f, 1f))
                                        overflowValues.add(g.coerceIn(0f, 1f))
                                        overflowValues.add(b.coerceIn(0f, 1f))
                                    }
                                }
                            }
                        }
                    }
                }
                rawLine = reader.readLine()
            }
        }

        require(size > 1) { "Missing or invalid LUT_3D_SIZE in .cube file" }
        val expectedCount = size * size * size * 3
        val dataArray = values
        require(dataArray != null && valueCount == expectedCount) {
            "Invalid 3D LUT entry count: expected $expectedCount floats (${size}^3 * 3), found $valueCount"
        }

        val buffer = ByteBuffer
            .allocateDirect(expectedCount * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buffer.put(dataArray)
        buffer.position(0)

        return CubeLut(title = title, size = size, data = buffer)
    }

    fun createIdentity(size: Int = 17): CubeLut {
        require(size >= 2) { "Identity LUT size must be >= 2" }
        val expectedCount = size * size * size * 3
        val buffer = ByteBuffer
            .allocateDirect(expectedCount * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        val invMax = 1.0f / (size - 1).toFloat()
        for (b in 0 until size) {
            val bf = b * invMax
            for (g in 0 until size) {
                val gf = g * invMax
                for (r in 0 until size) {
                    buffer.put(r * invMax)
                    buffer.put(gf)
                    buffer.put(bf)
                }
            }
        }
        buffer.position(0)
        return CubeLut(title = "Identity", size = size, data = buffer)
    }
}
