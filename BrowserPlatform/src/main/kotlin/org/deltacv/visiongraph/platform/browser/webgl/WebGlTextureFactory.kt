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

    private sealed interface TextureSnapshot {
        val textureId: Long
        val width: Int
        val height: Int
        val linearFilter: Boolean

        class Raw(
            override val textureId: Long,
            override val width: Int,
            override val height: Int,
            override val linearFilter: Boolean,
            val channels: Int,
            val pixels: ByteArray
        ) : TextureSnapshot

        class Jpeg(
            override val textureId: Long,
            override val width: Int,
            override val height: Int,
            override val linearFilter: Boolean,
            val jpegBytes: ByteArray
        ) : TextureSnapshot
    }

    private val nextId = AtomicLong(2L)
    private val liveTextures = ConcurrentHashMap<Long, TextureSnapshot>()

    fun registerFontAtlas(width: Int, height: Int, rgbaBytes: ByteArray) {
        val snap = TextureSnapshot.Raw(
            textureId = FONT_ATLAS_TEXTURE_ID,
            width = width,
            height = height,
            linearFilter = true,
            channels = 4,
            pixels = rgbaBytes
        )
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
        when (snap) {
            is TextureSnapshot.Raw -> wsServer.sendBinaryPacket(
                BinaryFrameHeader.writeTextureRaw(
                    textureId = snap.textureId,
                    width = snap.width,
                    height = snap.height,
                    channels = snap.channels,
                    linearFilter = snap.linearFilter,
                    pixels = snap.pixels
                )
            )
            is TextureSnapshot.Jpeg -> wsServer.sendBinaryPacket(
                BinaryFrameHeader.writeTextureJpeg(
                    textureId = snap.textureId,
                    width = snap.width,
                    height = snap.height,
                    linearFilter = snap.linearFilter,
                    jpegBytes = snap.jpegBytes
                )
            )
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
        val copy = ByteArray(bytes.remaining())
        bytes.slice().get(copy)

        val (w, h) = MemoryStack.stackPush().use { stack ->
            val buf = stack.malloc(copy.size).put(copy).flip()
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
        tex.setJpeg(copy)
        return tex
    }

    inner class WebGlTexture(
        override val textureId: Long,
        override val width: Int,
        override val height: Int
    ) : PlatformTexture() {

        private var reusableUploadBytes = ByteArray(width * height * 4)
        private var deleted = false

        override fun set(bytes: ByteArray, colorSpace: ColorSpace) {
            if (deleted) return
            val channels = colorSpace.channels
            val expectedSize = width * height * channels
            require(bytes.size >= expectedSize) {
                "Buffer too small (expected >= $expectedSize, got ${bytes.size})"
            }

            if (reusableUploadBytes.size < expectedSize) {
                reusableUploadBytes = ByteArray(expectedSize)
            }

            when (colorSpace) {
                ColorSpace.RGB, ColorSpace.RGBA -> {
                    System.arraycopy(bytes, 0, reusableUploadBytes, 0, expectedSize)
                }
                ColorSpace.BGR -> {
                    var i = 0
                    while (i < expectedSize) {
                        reusableUploadBytes[i] = bytes[i + 2]
                        reusableUploadBytes[i + 1] = bytes[i + 1]
                        reusableUploadBytes[i + 2] = bytes[i]
                        i += 3
                    }
                }
                ColorSpace.BGRA -> {
                    var i = 0
                    while (i < expectedSize) {
                        reusableUploadBytes[i] = bytes[i + 2]
                        reusableUploadBytes[i + 1] = bytes[i + 1]
                        reusableUploadBytes[i + 2] = bytes[i]
                        reusableUploadBytes[i + 3] = bytes[i + 3]
                        i += 4
                    }
                }
            }

            val snap = TextureSnapshot.Raw(
                textureId = textureId,
                width = width,
                height = height,
                linearFilter = false,
                channels = channels,
                pixels = reusableUploadBytes.copyOf(expectedSize)
            )
            liveTextures[textureId] = snap

            wsServer.sendBinaryPacket(
                BinaryFrameHeader.writeTextureRaw(
                    textureId = textureId,
                    width = width,
                    height = height,
                    channels = channels,
                    linearFilter = false,
                    pixels = reusableUploadBytes,
                    payloadLength = expectedSize
                )
            )
        }

        override fun set(bytes: ByteBuffer, colorSpace: ColorSpace) {
            if (deleted) return
            val expectedSize = width * height * colorSpace.channels
            require(bytes.remaining() == expectedSize) {
                "Buffer size mismatch (expected $expectedSize, got ${bytes.remaining()})"
            }
            if (reusableUploadBytes.size < expectedSize) {
                reusableUploadBytes = ByteArray(expectedSize)
            }
            val slice = bytes.slice()
            slice.get(reusableUploadBytes, 0, expectedSize)
            set(reusableUploadBytes, colorSpace)
        }

        override fun setJpeg(bytes: ByteArray) {
            if (deleted) return
            val snap = TextureSnapshot.Jpeg(
                textureId = textureId,
                width = width,
                height = height,
                linearFilter = false,
                jpegBytes = bytes.copyOf()
            )
            liveTextures[textureId] = snap

            wsServer.sendBinaryPacket(
                BinaryFrameHeader.writeTextureJpeg(
                    textureId = textureId,
                    width = width,
                    height = height,
                    linearFilter = false,
                    jpegBytes = bytes
                )
            )
        }

        override fun setJpeg(bytes: ByteBuffer) {
            if (deleted) return
            val len = bytes.remaining()
            val copy = ByteArray(len)
            bytes.slice().get(copy)
            setJpeg(copy)
        }

        override fun delete() {
            if (deleted) return
            deleted = true
            liveTextures.remove(textureId)
            wsServer.sendBinaryPacket(BinaryFrameHeader.writeTextureDelete(textureId))
        }
    }
}
