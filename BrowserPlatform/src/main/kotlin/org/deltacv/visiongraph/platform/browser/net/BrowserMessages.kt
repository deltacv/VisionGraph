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

package org.deltacv.visiongraph.platform.browser.net

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder

val BrowserProtocolJson = Json {
    classDiscriminator = "type"
    ignoreUnknownKeys = true
    encodeDefaults = true
}

object BinaryFrameHeader {
    const val HEADER_SIZE = 21
    const val TYPE_JPEG_FULL: Byte = 0x01
    const val TYPE_DRAW_DATA: Byte = 0x02
    const val TYPE_TEXTURE_RAW: Byte = 0x03
    const val TYPE_TEXTURE_JPEG: Byte = 0x04
    const val TYPE_TEXTURE_DELETE: Byte = 0x05

    fun write(buffer: ByteArray, frameId: Long, width: Int, height: Int, payloadLength: Int) {
        val bb = ByteBuffer.wrap(buffer, 0, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        bb.put(TYPE_JPEG_FULL)
        bb.putLong(frameId)
        bb.putInt(width)
        bb.putInt(height)
        bb.putInt(payloadLength)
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
        val bb = ByteBuffer.allocate(23 + payloadLength).order(ByteOrder.BIG_ENDIAN)
        bb.put(TYPE_TEXTURE_RAW)
        bb.putLong(textureId)
        bb.putInt(width)
        bb.putInt(height)
        bb.put(channels.toByte())
        bb.put(if (linearFilter) 1.toByte() else 0.toByte())
        bb.putInt(payloadLength)
        bb.put(pixels, 0, payloadLength)
        bb.flip()
        return bb
    }

    fun writeTextureJpeg(
        textureId: Long,
        width: Int,
        height: Int,
        linearFilter: Boolean,
        jpegBytes: ByteArray,
        payloadLength: Int = jpegBytes.size
    ): ByteBuffer {
        val bb = ByteBuffer.allocate(22 + payloadLength).order(ByteOrder.BIG_ENDIAN)
        bb.put(TYPE_TEXTURE_JPEG)
        bb.putLong(textureId)
        bb.putInt(width)
        bb.putInt(height)
        bb.put(if (linearFilter) 1.toByte() else 0.toByte())
        bb.putInt(payloadLength)
        bb.put(jpegBytes, 0, payloadLength)
        bb.flip()
        return bb
    }

    fun writeTextureDelete(textureId: Long): ByteBuffer {
        val bb = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
        bb.put(TYPE_TEXTURE_DELETE)
        bb.putLong(textureId)
        bb.flip()
        return bb
    }
}

@Serializable
data class FileFilterDto(
    val name: String,
    val extensions: List<String>
)

@Serializable
sealed interface BrowserMessage {

    @Serializable
    @SerialName("hello")
    data class Hello(
        val protocolVersion: Int = 1,
        val width: Int,
        val height: Int,
        val dpr: Float = 1f,
        val preferredRenderMode: String = "webgl"
    ) : BrowserMessage

    @Serializable
    @SerialName("welcome")
    data class Welcome(
        val protocolVersion: Int = 1,
        val targetFps: Int,
        val maxInFlightFrames: Int,
        val activeRenderMode: String = "jpeg"
    ) : BrowserMessage

    @Serializable
    @SerialName("frameAck")
    data class FrameAck(
        val frameId: Long
    ) : BrowserMessage

    @Serializable
    @SerialName("ping")
    data class Ping(
        val timestamp: Long
    ) : BrowserMessage

    @Serializable
    @SerialName("pong")
    data class Pong(
        val timestamp: Long
    ) : BrowserMessage

    @Serializable
    @SerialName("error")
    data class Error(
        val code: String,
        val message: String
    ) : BrowserMessage

    @Serializable
    @SerialName("resize")
    data class Resize(
        val width: Int,
        val height: Int,
        val dpr: Float = 1f
    ) : BrowserMessage

    @Serializable
    @SerialName("mouseMove")
    data class MouseMove(
        val x: Float,
        val y: Float
    ) : BrowserMessage

    @Serializable
    @SerialName("mouseButton")
    data class MouseButton(
        val button: Int,
        val down: Boolean
    ) : BrowserMessage

    @Serializable
    @SerialName("mouseWheel")
    data class MouseWheel(
        val dx: Float,
        val dy: Float
    ) : BrowserMessage

    @Serializable
    @SerialName("key")
    data class Key(
        val code: String,
        val down: Boolean,
        val repeat: Boolean = false,
        val ctrl: Boolean = false,
        val shift: Boolean = false,
        val alt: Boolean = false,
        val meta: Boolean = false
    ) : BrowserMessage

    @Serializable
    @SerialName("charInput")
    data class CharInput(
        val codePoint: Int
    ) : BrowserMessage

    @Serializable
    @SerialName("focus")
    data class Focus(
        val focused: Boolean
    ) : BrowserMessage

    @Serializable
    @SerialName("cursor")
    data class Cursor(
        val shape: String
    ) : BrowserMessage

    @Serializable
    @SerialName("windowTitle")
    data class WindowTitle(
        val title: String
    ) : BrowserMessage

    @Serializable
    @SerialName("clipboardSet")
    data class ClipboardSet(
        val text: String
    ) : BrowserMessage

    @Serializable
    @SerialName("clipboardPaste")
    data class ClipboardPaste(
        val text: String
    ) : BrowserMessage

    @Serializable
    @SerialName("saveFile")
    data class SaveFile(
        val requestId: String,
        val defaultName: String,
        val filters: List<FileFilterDto>,
        val dataBase64: String? = null,
        val downloadUrl: String? = null
    ) : BrowserMessage

    @Serializable
    @SerialName("saveFileResult")
    data class SaveFileResult(
        val requestId: String,
        val status: String
    ) : BrowserMessage

    @Serializable
    @SerialName("openFileRequest")
    data class OpenFileRequest(
        val requestId: String,
        val filters: List<FileFilterDto>,
        val multiple: Boolean = false
    ) : BrowserMessage

    @Serializable
    @SerialName("openFileResponse")
    data class OpenFileResponse(
        val requestId: String,
        val status: String,
        val fileName: String? = null,
        val dataBase64: String? = null,
        val uploadUrl: String? = null
    ) : BrowserMessage
}
