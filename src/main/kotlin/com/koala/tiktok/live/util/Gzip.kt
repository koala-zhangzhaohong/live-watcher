package com.koala.tiktok.live.util

import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

object Gzip {
    fun decompress(bytes: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }

    fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
}
