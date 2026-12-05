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

package org.deltacv.visiongraph.platform.browser.webgl

import org.deltacv.visiongraph.platform.ColorSpace
import org.deltacv.visiongraph.platform.PlatformTexture
import org.deltacv.visiongraph.platform.PlatformTextureFactory
import org.deltacv.visiongraph.platform.browser.net.BinaryFrameHeader
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import org.deltacv.visiongraph.platform.lwjgl.util.loadImageFromResource
import org.lwjgl.stb.STBImage.*
import org.lwjgl.system.MemoryStack
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class WebGlTextureFactory(
    private val wsServer: BrowserWebSocketServer
) : PlatformTextureFactory {

    companion object {
        const val FONT_ATLAS_TEXTURE_ID = 1L
    }

    /**
     * Holds a pre-framed WebSocket packet (`[header | payload]`) so both live uploads
     * and [replayAllTextures] send directly without copying or per-frame allocations.
     */
    private class TextureSnapshot(
        var packet: ByteArray,
        var packetSize: Int
    )

    private val nextId = AtomicLong(2L)
    private val liveTextures = ConcurrentHashMap<Long, TextureSnapshot>()

    fun registerFontAtlas(width: Int, height: Int, rgbaPixels: ByteBuffer) {
        val payloadLength = rgbaPixels.remaining()
        val packetSize = BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + payloadLength
        val packet = ByteArray(packetSize)
        BinaryFrameHeader.writeTextureRawHeader(
            dst = packet,
            textureId = FONT_ATLAS_TEXTURE_ID,
            width = width,
            height = height,
            channels = 4,
            linearFilter = true,
            payloadLength = payloadLength
        )
        rgbaPixels.slice().get(packet, BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, payloadLength)

        val snap = TextureSnapshot(packet, packetSize)
        liveTextures[FONT_ATLAS_TEXTURE_ID] = snap
        sendSnapshot(snap)
    }

    fun replayAllTextures() {
        liveTextures[FONT_ATLAS_TEXTURE_ID]?.let { sendSnapshot(it) }
        for ((id, snap) in liveTextures) {
            if (id != FONT_ATLAS_TEXTURE_ID) {
                sendSnapshot(snap)
            }
        }
    }

    private fun sendSnapshot(snap: TextureSnapshot) {
        synchronized(snap) {
            wsServer.sendBinaryPacket(ByteBuffer.wrap(snap.packet, 0, snap.packetSize))
        }
    }

    override fun create(width: Int, height: Int, bytes: ByteArray, colorSpace: ColorSpace): PlatformTexture {
        val id = nextId.getAndIncrement()
        val tex = WebGlTexture(id, width, height)
        tex.set(bytes, colorSpace)
        return tex
    }

    override fun create(width: Int, height: Int, bytes: ByteBuffer, colorSpace: ColorSpace): PlatformTexture {
        val id = nextId.getAndIncrement()
        val tex = WebGlTexture(id, width, height)
        tex.set(bytes, colorSpace)
        return tex
    }

    override fun create(resource: String): PlatformTexture {
        val image = loadImageFromResource(resource)
        return try {
            create(image.width, image.height, image.buffer, ColorSpace.RGBA)
        } finally {
            stbi_image_free(image.buffer)
        }
    }

    override fun createFromJpegBytes(bytes: ByteBuffer): PlatformTexture {
        val len = bytes.remaining()
        val (w, h) = MemoryStack.stackPush().use { stack ->
            val buf = if (bytes.isDirect) {
                bytes.slice()
            } else {
                stack.malloc(len).put(bytes.slice()).flip()
            }
            val comp = stack.mallocInt(1)
            val wPtr = stack.mallocInt(1)
            val hPtr = stack.mallocInt(1)
            if (!stbi_info_from_memory(buf, wPtr, hPtr, comp)) {
                throw RuntimeException("Failed to inspect JPEG header: ${stbi_failure_reason()}")
            }
            wPtr.get(0) to hPtr.get(0)
        }

        val id = nextId.getAndIncrement()
        val tex = WebGlTexture(id, w, h)
        tex.setJpeg(bytes)
        return tex
    }

    inner class WebGlTexture(
        override val textureId: Long,
        override val width: Int,
        override val height: Int
    ) : PlatformTexture() {

        private val snapshot = TextureSnapshot(
            packet = ByteArray(BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + width * height * 4),
            packetSize = 0
        )
        private var deleted = false

        private fun ensurePacketCapacity(needed: Int) {
            if (snapshot.packet.size < needed) {
                snapshot.packet = ByteArray(needed)
            }
        }

        private fun swizzleInPlace(buf: ByteArray, offset: Int, length: Int, colorSpace: ColorSpace) {
            when (colorSpace) {
                ColorSpace.BGR -> {
                    var i = offset
                    val end = offset + length
                    while (i < end) {
                        val b = buf[i]
                        buf[i] = buf[i + 2]
                        buf[i + 2] = b
                        i += 3
                    }
                }
                ColorSpace.BGRA -> {
                    var i = offset
                    val end = offset + length
                    while (i < end) {
                        val b = buf[i]
                        buf[i] = buf[i + 2]
                        buf[i + 2] = b
                        i += 4
                    }
                }
                ColorSpace.RGB, ColorSpace.RGBA -> Unit
            }
        }

        override fun set(bytes: ByteArray, colorSpace: ColorSpace) {
            if (deleted) return
            val channels = colorSpace.channels
            val expectedSize = width * height * channels
            require(bytes.size >= expectedSize) {
                "Buffer too small (expected >= $expectedSize, got ${bytes.size})"
            }

            val totalSize = BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + expectedSize
            synchronized(snapshot) {
                ensurePacketCapacity(totalSize)
                val packet = snapshot.packet
                BinaryFrameHeader.writeTextureRawHeader(
                    dst = packet,
                    textureId = textureId,
                    width = width,
                    height = height,
                    channels = channels,
                    linearFilter = false,
                    payloadLength = expectedSize
                )
                System.arraycopy(bytes, 0, packet, BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, expectedSize)
                swizzleInPlace(packet, BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, expectedSize, colorSpace)
                snapshot.packetSize = totalSize
                liveTextures[textureId] = snapshot
                wsServer.sendBinaryPacket(ByteBuffer.wrap(packet, 0, totalSize))
            }
        }

        override fun set(bytes: ByteBuffer, colorSpace: ColorSpace) {
            if (deleted) return
            val channels = colorSpace.channels
            val expectedSize = width * height * channels
            require(bytes.remaining() == expectedSize) {
                "Buffer size mismatch (expected $expectedSize, got ${bytes.remaining()})"
            }

            val totalSize = BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + expectedSize
            synchronized(snapshot) {
                ensurePacketCapacity(totalSize)
                val packet = snapshot.packet
                BinaryFrameHeader.writeTextureRawHeader(
                    dst = packet,
                    textureId = textureId,
                    width = width,
                    height = height,
                    channels = channels,
                    linearFilter = false,
                    payloadLength = expectedSize
                )
                bytes.slice().get(packet, BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, expectedSize)
                swizzleInPlace(packet, BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, expectedSize, colorSpace)
                snapshot.packetSize = totalSize
                liveTextures[textureId] = snapshot
                wsServer.sendBinaryPacket(ByteBuffer.wrap(packet, 0, totalSize))
            }
        }

        override fun setJpeg(bytes: ByteArray) = setJpeg(bytes, bytes.size)

        override fun setJpeg(bytes: ByteArray, size: Int) {
            if (deleted) return
            val len = size.coerceIn(0, bytes.size)
            val totalSize = BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE + len
            synchronized(snapshot) {
                ensurePacketCapacity(totalSize)
                val packet = snapshot.packet
                BinaryFrameHeader.writeTextureJpegHeader(
                    dst = packet,
                    textureId = textureId,
                    width = width,
                    height = height,
                    linearFilter = false,
                    payloadLength = len
                )
                System.arraycopy(bytes, 0, packet, BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE, len)
                snapshot.packetSize = totalSize
                liveTextures[textureId] = snapshot
                wsServer.sendBinaryPacket(ByteBuffer.wrap(packet, 0, totalSize))
            }
        }

        override fun setJpeg(bytes: ByteBuffer) {
            if (deleted) return
            val len = bytes.remaining()
            val totalSize = BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE + len
            synchronized(snapshot) {
                ensurePacketCapacity(totalSize)
                val packet = snapshot.packet
                BinaryFrameHeader.writeTextureJpegHeader(
                    dst = packet,
                    textureId = textureId,
                    width = width,
                    height = height,
                    linearFilter = false,
                    payloadLength = len
                )
                bytes.slice().get(packet, BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE, len)
                snapshot.packetSize = totalSize
                liveTextures[textureId] = snapshot
                wsServer.sendBinaryPacket(ByteBuffer.wrap(packet, 0, totalSize))
            }
        }

        override fun delete() {
            if (deleted) return
            deleted = true
            liveTextures.remove(textureId)
            wsServer.sendBinaryPacket(BinaryFrameHeader.writeTextureDelete(textureId))
        }
    }
}
