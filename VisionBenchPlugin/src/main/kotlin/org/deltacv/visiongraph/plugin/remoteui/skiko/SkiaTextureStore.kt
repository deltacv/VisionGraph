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

package org.deltacv.visiongraph.plugin.remoteui.skiko

import org.deltacv.visiongraph.remoteui.BinaryFrameHeader
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Shader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

internal class SkiaTextureStore(
    private val bytePool: SyncByteArrayPool
) {
    class Entry(
        val image: Image,
        val shader: Shader,
        val width: Int,
        val height: Int
    ) {
        fun close() {
            shader.close()
            image.close()
        }
    }

    private class PooledPacket(
        val data: ByteArray,
        val length: Int
    )

    private class DirectRgbFrame(
        val textureId: Long,
        val width: Int,
        val height: Int,
        val rgbBytes: ByteArray,
        val length: Int
    )

    private val textures = ConcurrentHashMap<Long, Entry>()
    private val pendingPackets = ConcurrentHashMap<Long, PooledPacket>()
    private val pendingDeletes = ConcurrentLinkedQueue<Long>()
    private val pendingDirectRgb = ConcurrentHashMap<Long, DirectRgbFrame>()
    private val rgbaBuffers = HashMap<Int, ByteArray>()

    fun enqueuePacket(packet: ByteArray, length: Int) {
        if (length < 9) {
            bytePool.recycle(packet)
            return
        }
        val type = packet[0]
        if (type == BinaryFrameHeader.TYPE_TEXTURE_DELETE) {
            val id = BinaryFrameHeader.readLongBE(packet, 1)
            bytePool.recycle(packet)
            pendingPackets.remove(id)?.let { bytePool.recycle(it.data) }
            pendingDirectRgb.remove(id)?.let { bytePool.recycle(it.rgbBytes) }
            pendingDeletes.add(id)
            return
        }
        if (type == BinaryFrameHeader.TYPE_TEXTURE_RAW || type == BinaryFrameHeader.TYPE_TEXTURE_JPEG) {
            val id = BinaryFrameHeader.readLongBE(packet, 1)
            val prev = pendingPackets.put(id, PooledPacket(packet, length))
            if (prev != null) {
                bytePool.recycle(prev.data)
            }
            return
        }
        bytePool.recycle(packet)
    }

    fun enqueueDirectRgb(textureId: Long, width: Int, height: Int, rgbBytes: ByteArray) {
        val len = width * height * 3
        if (len <= 0 || rgbBytes.size < len) return
        val copy = bytePool.borrow(len)
        System.arraycopy(rgbBytes, 0, copy, 0, len)
        val prev = pendingDirectRgb.put(textureId, DirectRgbFrame(textureId, width, height, copy, len))
        if (prev != null) {
            bytePool.recycle(prev.rgbBytes)
        }
    }

    operator fun get(textureId: Long): Entry? = textures[textureId]

    fun processPendingPackets() {
        while (true) {
            val deleteId = pendingDeletes.poll() ?: break
            textures.remove(deleteId)?.close()
        }
        if (pendingPackets.isNotEmpty()) {
            val keys = pendingPackets.keys.toList()
            for (id in keys) {
                val pkt = pendingPackets.remove(id) ?: continue
                try {
                    applyPacket(pkt.data, pkt.length)
                } finally {
                    bytePool.recycle(pkt.data)
                }
            }
        }
        if (pendingDirectRgb.isNotEmpty()) {
            val keys = pendingDirectRgb.keys.toList()
            for (id in keys) {
                val frame = pendingDirectRgb.remove(id) ?: continue
                try {
                    uploadRaw(frame.textureId, frame.width, frame.height, 3, false, frame.rgbBytes, 0, frame.length)
                } finally {
                    bytePool.recycle(frame.rgbBytes)
                }
            }
        }
    }

    private fun applyPacket(packet: ByteArray, length: Int) {
        if (length <= 0) return
        when (packet[0]) {
            BinaryFrameHeader.TYPE_TEXTURE_RAW -> {
                if (length < BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE) return
                val id = BinaryFrameHeader.readLongBE(packet, 1)
                val w = BinaryFrameHeader.readIntBE(packet, 9)
                val h = BinaryFrameHeader.readIntBE(packet, 13)
                val channels = packet[17].toInt() and 0xFF
                val linear = packet[18].toInt() != 0
                val payloadLen = BinaryFrameHeader.readIntBE(packet, 19)
                if (BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + payloadLen > length) return
                uploadRaw(id, w, h, channels, linear, packet, BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, payloadLen)
            }
            BinaryFrameHeader.TYPE_TEXTURE_JPEG -> {
                if (length < BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE) return
                val id = BinaryFrameHeader.readLongBE(packet, 1)
                val linear = packet[17].toInt() != 0
                val payloadLen = BinaryFrameHeader.readIntBE(packet, 18)
                if (BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE + payloadLen > length) return
                val jpeg = packet.copyOfRange(
                    BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE,
                    BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE + payloadLen
                )
                val image = Image.makeFromEncoded(jpeg)
                val sampling = if (linear) SamplingMode.LINEAR else SamplingMode.DEFAULT
                val shader = image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, sampling)
                textures.put(id, Entry(image, shader, image.width, image.height))?.close()
            }
            BinaryFrameHeader.TYPE_TEXTURE_DELETE -> {
                if (length < 9) return
                val id = BinaryFrameHeader.readLongBE(packet, 1)
                textures.remove(id)?.close()
            }
        }
    }

    private fun uploadRaw(
        id: Long,
        w: Int,
        h: Int,
        channels: Int,
        linear: Boolean,
        src: ByteArray,
        offset: Int,
        payloadLen: Int
    ) {
        val rgbaSize = w * h * 4
        if (rgbaSize <= 0) return
        val rgbaScratch = rgbaBuffers.getOrPut(rgbaSize) { ByteArray(rgbaSize) }
        if (channels == 4) {
            System.arraycopy(src, offset, rgbaScratch, 0, minOf(payloadLen, rgbaSize))
        } else if (channels == 3) {
            var s = offset
            var d = 0
            val end = offset + minOf(payloadLen, w * h * 3)
            while (s + 2 < end) {
                rgbaScratch[d] = src[s]
                rgbaScratch[d + 1] = src[s + 1]
                rgbaScratch[d + 2] = src[s + 2]
                rgbaScratch[d + 3] = 0xFF.toByte()
                s += 3
                d += 4
            }
        } else {
            return
        }

        val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
        val image = Image.makeRaster(info, rgbaScratch, w * 4)
        val sampling = if (linear) SamplingMode.LINEAR else SamplingMode.DEFAULT
        val shader = image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, sampling)
        textures.put(id, Entry(image, shader, w, h))?.close()
    }

    fun disposeAll() {
        for (entry in textures.values) entry.close()
        textures.clear()
        for (pkt in pendingPackets.values) bytePool.recycle(pkt.data)
        pendingPackets.clear()
        pendingDeletes.clear()
        for (frame in pendingDirectRgb.values) bytePool.recycle(frame.rgbBytes)
        pendingDirectRgb.clear()
        rgbaBuffers.clear()
    }
}
