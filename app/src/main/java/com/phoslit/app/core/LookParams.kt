package com.phoslit.app.core

import java.nio.FloatBuffer

data class LookParams(
    val lutFileName: String? = null,
    val intensity: Float = 1.0f,
    val grain: Float = 0.08f,
    val halation: Float = 0.15f,
    val vignette: Float = 0.18f
)

data class CubeLut(
    val title: String,
    val size: Int,
    val data: FloatBuffer
)
