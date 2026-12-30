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

import org.deltacv.visiongraph.engine.MessageHandlerPaperVisionEngine
import java.util.concurrent.ConcurrentHashMap

/**
 * Decouples RemoteUI protocol routing ([REMOTE_UI_BYTE_TAG], [BinaryFrameHeader],
 * [RemoteUiEngineMessage], and previz texture bindings) from any specific [MessageHandlerPaperVisionEngine]
 * transport implementation (such as IPC WebSockets).
 */
class RemoteUiHost(
    private val engine: MessageHandlerPaperVisionEngine
) {
    @Volatile
    var frontend: RemoteUiFrontend? = null
        private set

    private val previzTextureBindings = ConcurrentHashMap<String, Long>()

    init {
        engine.setMessageHandlerOf<RemoteUiEngineMessage> {
            val uiMsg = message.message
            if (uiMsg is RemoteUiMessage.BindPrevizTexture) {
                previzTextureBindings["${uiMsg.sessionName}:${uiMsg.streamId}"] = uiMsg.textureId
            } else {
                frontend?.onControlMessage(uiMsg)
            }
        }

        engine.setBytesHandlerOf(REMOTE_UI_BYTE_TAG) { _, payload ->
            val currentFrontend = frontend ?: return@setBytesHandlerOf
            if (!payload.hasRemaining()) return@setBytesHandlerOf
            when (payload.get(payload.position())) {
                BinaryFrameHeader.TYPE_DRAW_DATA -> currentFrontend.onDrawData(payload)
                BinaryFrameHeader.TYPE_TEXTURE_RAW,
                BinaryFrameHeader.TYPE_TEXTURE_JPEG,
                BinaryFrameHeader.TYPE_TEXTURE_DELETE -> currentFrontend.onTexturePacket(payload)
            }
        }
    }

    fun attachFrontend(frontend: RemoteUiFrontend?) {
        this.frontend = frontend
        frontend?.bindInputSink { uiMsg ->
            engine.sendResponse(RemoteUiEventResponse(uiMsg))
        }
    }

    fun notifyClientConnected() {
        frontend?.onClientConnected()
    }

    fun resolvePrevizTextureId(sessionName: String, streamId: Int): Long? =
        previzTextureBindings["$sessionName:$streamId"]

    fun clearPrevizTextureBindings(sessionName: String) {
        val prefix = "$sessionName:"
        previzTextureBindings.keys.removeIf { it.startsWith(prefix) }
    }
}
