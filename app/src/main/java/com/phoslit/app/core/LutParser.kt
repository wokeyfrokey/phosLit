package com.phoslit.app.core

interface LutParser {
    suspend fun parse(bytes: ByteArray, fallbackTitle: String = "Untitled LUT"): CubeLut
    fun createIdentity(size: Int = 17): CubeLut
}
