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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.deltacv.visiongraph.engine.ByteMessageTag
import org.deltacv.visiongraph.engine.client.message.PaperVisionEngineMessage
import org.deltacv.visiongraph.engine.client.message.PaperVisionEngineMessageBase
import org.deltacv.visiongraph.engine.client.response.OkResponse
import org.deltacv.visiongraph.engine.client.response.PaperVisionEngineMessageResponse
import org.deltacv.visiongraph.serialization.PolymorphicSerializable
import java.nio.ByteBuffer

val RemoteUiProtocolJson = Json {
    classDiscriminator = "type"
    ignoreUnknownKeys = true
    encodeDefaults = true
}

val REMOTE_UI_BYTE_TAG: ByteMessageTag = ByteMessageTag.fromString("remote-ui")

@Serializable
data class RemoteFileFilterDto(
    val name: String,
    val extensions: List<String>
)

@Serializable
sealed interface RemoteUiMessage {

    @Serializable
    @SerialName("hello")
    data class Hello(
        val protocolVersion: Int = 1,
        val width: Int,
        val height: Int,
        val dpr: Float = 1f,
        val preferredRenderMode: String = "webgl",
        val configJson: String? = null
    ) : RemoteUiMessage

    @Serializable
    @SerialName("welcome")
    data class Welcome(
        val protocolVersion: Int = 1,
        val targetFps: Int,
        val maxInFlightFrames: Int,
        val activeRenderMode: String = "jpeg"
    ) : RemoteUiMessage

    @Serializable
    @SerialName("frameAck")
    data class FrameAck(
        val frameId: Long
    ) : RemoteUiMessage

    @Serializable
    @SerialName("ping")
    data class Ping(
        val timestamp: Long
    ) : RemoteUiMessage

    @Serializable
    @SerialName("pong")
    data class Pong(
        val timestamp: Long
    ) : RemoteUiMessage

    @Serializable
    @SerialName("error")
    data class Error(
        val code: String,
        val message: String
    ) : RemoteUiMessage

    @Serializable
    @SerialName("resize")
    data class Resize(
        val width: Int,
        val height: Int,
        val dpr: Float = 1f
    ) : RemoteUiMessage

    @Serializable
    @SerialName("mouseMove")
    data class MouseMove(
        val x: Float,
        val y: Float
    ) : RemoteUiMessage

    @Serializable
    @SerialName("mouseButton")
    data class MouseButton(
        val button: Int,
        val down: Boolean
    ) : RemoteUiMessage

    @Serializable
    @SerialName("mouseWheel")
    data class MouseWheel(
        val dx: Float,
        val dy: Float
    ) : RemoteUiMessage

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
    ) : RemoteUiMessage

    @Serializable
    @SerialName("charInput")
    data class CharInput(
        val codePoint: Int
    ) : RemoteUiMessage

    @Serializable
    @SerialName("focus")
    data class Focus(
        val focused: Boolean
    ) : RemoteUiMessage

    @Serializable
    @SerialName("cursor")
    data class Cursor(
        val shape: String
    ) : RemoteUiMessage

    @Serializable
    @SerialName("windowTitle")
    data class WindowTitle(
        val title: String
    ) : RemoteUiMessage

    @Serializable
    @SerialName("clipboardSet")
    data class ClipboardSet(
        val text: String
    ) : RemoteUiMessage

    @Serializable
    @SerialName("clipboardPaste")
    data class ClipboardPaste(
        val text: String
    ) : RemoteUiMessage

    @Serializable
    @SerialName("saveConfig")
    data class SaveConfig(
        val configJson: String
    ) : RemoteUiMessage

    @Serializable
    @SerialName("saveFile")
    data class SaveFile(
        val requestId: String,
        val defaultName: String,
        val filters: List<RemoteFileFilterDto>,
        val dataBase64: String? = null,
        val downloadUrl: String? = null
    ) : RemoteUiMessage

    @Serializable
    @SerialName("saveFileResult")
    data class SaveFileResult(
        val requestId: String,
        val status: String
    ) : RemoteUiMessage

    @Serializable
    @SerialName("openFileRequest")
    data class OpenFileRequest(
        val requestId: String,
        val filters: List<RemoteFileFilterDto>,
        val multiple: Boolean = false
    ) : RemoteUiMessage

    @Serializable
    @SerialName("openFileResponse")
    data class OpenFileResponse(
        val requestId: String,
        val status: String,
        val fileName: String? = null,
        val dataBase64: String? = null
    ) : RemoteUiMessage

    @Serializable
    @SerialName("closeRequest")
    data object CloseRequest : RemoteUiMessage

    @Serializable
    @SerialName("bindPrevizTexture")
    data class BindPrevizTexture(
        val sessionName: String,
        val streamId: Int,
        val textureId: Long
    ) : RemoteUiMessage
}

/**
 * Wraps a [RemoteUiMessage] sent from the child VisionGraph process to the host
 * over the existing [PaperVisionEngineMessage] IPC channel.
 */
@Serializable
@PolymorphicSerializable(PaperVisionEngineMessage::class)
class RemoteUiEngineMessage(
    val message: RemoteUiMessage
) : PaperVisionEngineMessageBase()

/**
 * Wraps a [RemoteUiMessage] (AWT/browser input or control event) sent from the host
 * to the child VisionGraph process over the existing IPC channel.
 */
@Serializable
@PolymorphicSerializable(PaperVisionEngineMessageResponse::class)
class RemoteUiEventResponse(
    val message: RemoteUiMessage
) : OkResponse()

/**
 * Child-side transport abstraction used by headless DrawData hosts regardless of
 * whether the frontend is BrowserPlatform or VisionBenchPlugin (Skiko/Browser).
 */
interface RemoteUiTransport {
    val hasActiveClient: Boolean
    val maxInFlightFrames: Int

    fun canSendFrame(): Boolean
    fun sendBinaryPacket(packet: ByteBuffer)
    fun sendDrawDataFrame(buffer: ByteArray, totalSize: Int, payloadSize: Int = totalSize)
    fun sendControl(message: RemoteUiMessage)
    fun pollControl(): RemoteUiMessage?
}

/**
 * Host-side frontend abstraction so VisionBenchPlugin layers remain agnostic
 * between embedded Skiko (Swing) and BrowserPlatform (WebGL2/JPEG).
 */
interface RemoteUiFrontend {
    val prefersRawPrevizPixels: Boolean

    fun onDrawData(packet: ByteBuffer)
    fun onTexturePacket(packet: ByteBuffer)
    fun onControlMessage(message: RemoteUiMessage)
    fun bindInputSink(sink: (RemoteUiMessage) -> Unit)
    fun onClientConnected() {}

    fun updatePrevizRaw(textureId: Long, width: Int, height: Int, rgbBytes: ByteArray) {}
    fun updatePrevizJpeg(textureId: Long, width: Int, height: Int, jpegBytes: ByteArray, size: Int) {}
}
