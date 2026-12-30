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
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import org.deltacv.visiongraph.platform.lwjgl.util.loadImageFromResource
import org.deltacv.visiongraph.remoteui.TexturePacketStore
import org.lwjgl.stb.STBImage.*
import org.lwjgl.system.MemoryStack
import java.nio.ByteBuffer

open class RemoteTextureFactory(
    private val store: TexturePacketStore
) : PlatformTextureFactory {

    fun registerFontAtlas(width: Int, height: Int, rgbaPixels: ByteBuffer) =
        store.registerFontAtlas(width, height, rgbaPixels)

    fun replayAllTextures() = store.replayAllTextures()

    override fun create(width: Int, height: Int, bytes: ByteArray, colorSpace: ColorSpace): PlatformTexture {
        val id = store.allocateTextureId()
        val tex = RemoteTexture(id, width, height)
        tex.set(bytes, colorSpace)
        return tex
    }

    override fun create(width: Int, height: Int, bytes: ByteBuffer, colorSpace: ColorSpace): PlatformTexture {
        val id = store.allocateTextureId()
        val tex = RemoteTexture(id, width, height)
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

        val id = store.allocateTextureId()
        val tex = RemoteTexture(id, w, h)
        tex.setJpeg(bytes)
        return tex
    }

    inner class RemoteTexture(
        override val textureId: Long,
        override val width: Int,
        override val height: Int
    ) : PlatformTexture() {

        private val snapshot = store.createSnapshot(width * height * 4)
        private var deleted = false

        override fun set(bytes: ByteArray, colorSpace: ColorSpace) {
            if (deleted) return
            val channels = colorSpace.channels
            val expectedSize = width * height * channels
            require(bytes.size >= expectedSize) {
                "Buffer too small (expected >= $expectedSize, got ${bytes.size})"
            }
            val swapRB = colorSpace == ColorSpace.BGR || colorSpace == ColorSpace.BGRA
            store.updateRaw(snapshot, textureId, width, height, channels, false, bytes, expectedSize, swapRB)
        }

        override fun set(bytes: ByteBuffer, colorSpace: ColorSpace) {
            if (deleted) return
            val channels = colorSpace.channels
            val expectedSize = width * height * channels
            require(bytes.remaining() == expectedSize) {
                "Buffer size mismatch (expected $expectedSize, got ${bytes.remaining()})"
            }
            val swapRB = colorSpace == ColorSpace.BGR || colorSpace == ColorSpace.BGRA
            store.updateRaw(snapshot, textureId, width, height, channels, false, bytes, expectedSize, swapRB)
        }

        override fun setJpeg(bytes: ByteArray) = setJpeg(bytes, bytes.size)

        override fun setJpeg(bytes: ByteArray, size: Int) {
            if (deleted) return
            val len = size.coerceIn(0, bytes.size)
            store.updateJpeg(snapshot, textureId, width, height, false, bytes, len)
        }

        override fun setJpeg(bytes: ByteBuffer) {
            if (deleted) return
            store.updateJpeg(snapshot, textureId, width, height, false, bytes)
        }

        override fun delete() {
            if (deleted) return
            deleted = true
            store.delete(textureId)
        }
    }
}

class WebGlTextureFactory(
    wsServer: BrowserWebSocketServer
) : RemoteTextureFactory(
    TexturePacketStore(
        prefixBytes = 0,
        sendPacket = { wsServer.sendBinaryPacket(it) }
    )
)
