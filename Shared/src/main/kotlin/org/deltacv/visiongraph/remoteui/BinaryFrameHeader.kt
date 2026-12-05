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

package org.deltacv.visiongraph.remoteui

import java.nio.ByteBuffer

object BinaryFrameHeader {
    const val HEADER_SIZE = 21
    const val TEXTURE_RAW_HEADER_SIZE = 23
    const val TEXTURE_JPEG_HEADER_SIZE = 22
    const val TYPE_JPEG_FULL: Byte = 0x01
    const val TYPE_DRAW_DATA: Byte = 0x02
    const val TYPE_TEXTURE_RAW: Byte = 0x03
    const val TYPE_TEXTURE_JPEG: Byte = 0x04
    const val TYPE_TEXTURE_DELETE: Byte = 0x05

    fun putIntBE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value ushr 24).toByte()
        dst[offset + 1] = (value ushr 16).toByte()
        dst[offset + 2] = (value ushr 8).toByte()
        dst[offset + 3] = value.toByte()
    }

    fun putLongBE(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = (value ushr 56).toByte()
        dst[offset + 1] = (value ushr 48).toByte()
        dst[offset + 2] = (value ushr 40).toByte()
        dst[offset + 3] = (value ushr 32).toByte()
        dst[offset + 4] = (value ushr 24).toByte()
        dst[offset + 5] = (value ushr 16).toByte()
        dst[offset + 6] = (value ushr 8).toByte()
        dst[offset + 7] = value.toByte()
    }

    fun putFloatBE(dst: ByteArray, offset: Int, value: Float) {
        putIntBE(dst, offset, java.lang.Float.floatToRawIntBits(value))
    }

    fun readIntBE(src: ByteArray, offset: Int): Int {
        return ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)
    }

    fun readLongBE(src: ByteArray, offset: Int): Long {
        return ((src[offset].toLong() and 0xFF) shl 56) or
            ((src[offset + 1].toLong() and 0xFF) shl 48) or
            ((src[offset + 2].toLong() and 0xFF) shl 40) or
            ((src[offset + 3].toLong() and 0xFF) shl 32) or
            ((src[offset + 4].toLong() and 0xFF) shl 24) or
            ((src[offset + 5].toLong() and 0xFF) shl 16) or
            ((src[offset + 6].toLong() and 0xFF) shl 8) or
            (src[offset + 7].toLong() and 0xFF)
    }

    fun readFloatBE(src: ByteArray, offset: Int): Float =
        java.lang.Float.intBitsToFloat(readIntBE(src, offset))

    fun write(buffer: ByteArray, frameId: Long, width: Int, height: Int, payloadLength: Int) {
        buffer[0] = TYPE_JPEG_FULL
        putLongBE(buffer, 1, frameId)
        putIntBE(buffer, 9, width)
        putIntBE(buffer, 13, height)
        putIntBE(buffer, 17, payloadLength)
    }

    fun writeTextureRawHeader(
        dst: ByteArray,
        offset: Int = 0,
        textureId: Long,
        width: Int,
        height: Int,
        channels: Int,
        linearFilter: Boolean,
        payloadLength: Int
    ) {
        dst[offset] = TYPE_TEXTURE_RAW
        putLongBE(dst, offset + 1, textureId)
        putIntBE(dst, offset + 9, width)
        putIntBE(dst, offset + 13, height)
        dst[offset + 17] = channels.toByte()
        dst[offset + 18] = if (linearFilter) 1.toByte() else 0.toByte()
        putIntBE(dst, offset + 19, payloadLength)
    }

    fun writeTextureRaw(
        textureId: Long,
        width: Int,
        height: Int,
        channels: Int,
        linearFilter: Boolean,
        pixels: ByteArray,
        payloadLength: Int = pixels.size
    ): ByteBuffer {
        val out = ByteArray(TEXTURE_RAW_HEADER_SIZE + payloadLength)
        writeTextureRawHeader(out, 0, textureId, width, height, channels, linearFilter, payloadLength)
        System.arraycopy(pixels, 0, out, TEXTURE_RAW_HEADER_SIZE, payloadLength)
        return ByteBuffer.wrap(out)
    }

    fun writeTextureJpegHeader(
        dst: ByteArray,
        offset: Int = 0,
        textureId: Long,
        width: Int,
        height: Int,
        linearFilter: Boolean,
        payloadLength: Int
    ) {
        dst[offset] = TYPE_TEXTURE_JPEG
        putLongBE(dst, offset + 1, textureId)
        putIntBE(dst, offset + 9, width)
        putIntBE(dst, offset + 13, height)
        dst[offset + 17] = if (linearFilter) 1.toByte() else 0.toByte()
        putIntBE(dst, offset + 18, payloadLength)
    }

    fun writeTextureJpeg(
        textureId: Long,
        width: Int,
        height: Int,
        linearFilter: Boolean,
        jpegBytes: ByteArray,
        payloadLength: Int = jpegBytes.size
    ): ByteBuffer {
        val out = ByteArray(TEXTURE_JPEG_HEADER_SIZE + payloadLength)
        writeTextureJpegHeader(out, 0, textureId, width, height, linearFilter, payloadLength)
        System.arraycopy(jpegBytes, 0, out, TEXTURE_JPEG_HEADER_SIZE, payloadLength)
        return ByteBuffer.wrap(out)
    }

    fun writeTextureDeleteHeader(dst: ByteArray, offset: Int = 0, textureId: Long) {
        dst[offset] = TYPE_TEXTURE_DELETE
        putLongBE(dst, offset + 1, textureId)
    }

    fun writeTextureDelete(textureId: Long): ByteBuffer {
        val out = ByteArray(9)
        writeTextureDeleteHeader(out, 0, textureId)
        return ByteBuffer.wrap(out)
    }
}
