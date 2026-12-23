package com.phoslit.app.lut

import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LutParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class KotlinLutParser : LutParser {

    override suspend fun parse(bytes: ByteArray, fallbackTitle: String): CubeLut =
        withContext(Dispatchers.Default) {
            CubeLutParser.parse(bytes, fallbackTitle)
        }

    override fun createIdentity(size: Int): CubeLut =
        CubeLutParser.createIdentity(size)
}
