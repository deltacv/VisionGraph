/*
 * VisionGraph
 * Copyright (C) 2026 Sebastian Erives, deltacv
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.deltacv.visiongraph.platform.browser.stream

import org.deltacv.mackjpeg.PixelFormat
import org.lwjgl.stb.STBIWriteCallback
import org.lwjgl.stb.STBImageWrite.stbi_write_jpg_to_func
import org.lwjgl.system.MemoryUtil

/**
 * Zero-dynamic-allocation JPEG fallback using LWJGL STB ImageWrite.
 * Writes directly into [outBuffer] starting at [headerOffset].
 */
object StbJpegFallback {

    fun encodeRgb(
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        quality: Int,
        outBuffer: ByteArray,
        headerOffset: Int
    ): Int = encode(rgbBytes, width, height, PixelFormat.RGB, quality, outBuffer, headerOffset)

    fun encode(
        pixelBytes: ByteArray,
        width: Int,
        height: Int,
        pixelFormat: PixelFormat,
        quality: Int,
        outBuffer: ByteArray,
        headerOffset: Int
    ): Int {
        val channels = if (pixelFormat == PixelFormat.GRAY) 1 else 3
        val pixelSize = width * height * channels
        val nativeIn = MemoryUtil.memAlloc(pixelSize)
        var writePos = headerOffset
        var overflow = false

        val callback = STBIWriteCallback.create { _, data, size ->
            if (writePos + size > outBuffer.size) {
                overflow = true
                return@create
            }
            MemoryUtil.memByteBuffer(data, size).get(outBuffer, writePos, size)
            writePos += size
        }

        return try {
            nativeIn.put(pixelBytes, 0, pixelSize).flip()
            val ok = stbi_write_jpg_to_func(callback, 0L, width, height, channels, nativeIn, quality.coerceIn(1, 100)) != 0
            if (ok && !overflow) writePos - headerOffset else 0
        } finally {
            callback.free()
            MemoryUtil.memFree(nativeIn)
        }
    }
}
