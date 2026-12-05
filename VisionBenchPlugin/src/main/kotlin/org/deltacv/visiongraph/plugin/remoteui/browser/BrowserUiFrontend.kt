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

package org.deltacv.visiongraph.plugin.remoteui.browser

import org.deltacv.visiongraph.platform.browser.net.BrowserHttpServer
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import org.deltacv.visiongraph.remoteui.BinaryFrameHeader
import org.deltacv.visiongraph.remoteui.RemoteUiFrontend
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.deltacv.visiongraph.remoteui.TexturePacketStore
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * [RemoteUiFrontend] backed by [BrowserHttpServer] + [BrowserWebSocketServer],
 * allowing VisionBenchPlugin to serve VisionGraph in a browser tab using the exact
 * same host abstraction as [org.deltacv.visiongraph.plugin.remoteui.skiko.SkikoDrawDataPanel].
 */
class BrowserUiFrontend(
    val host: String = "127.0.0.1",
    val httpPort: Int = 8080,
    val wsPort: Int = 8081,
    private val token: String? = null,
    targetFps: Int = 60
) : RemoteUiFrontend {

    override val prefersRawPrevizPixels: Boolean = false

    @Volatile
    private var inputSink: ((RemoteUiMessage) -> Unit)? = null

    private val previzSnapshots = ConcurrentHashMap<Long, TexturePacketStore.TextureSnapshot>()
    private val previzStore = TexturePacketStore(
        prefixBytes = 0,
        sendPacket = { wsServer.sendBinaryPacket(it) }
    )

    private val httpServer = BrowserHttpServer(
        host = host,
        port = httpPort,
        wsPort = wsPort,
        token = token
    ) { requestId, fileName, bytes ->
        inputSink?.invoke(
            RemoteUiMessage.OpenFileResponse(
                requestId = requestId,
                status = if (fileName != null) "OK" else "CANCELLED",
                fileName = fileName,
                dataBase64 = if (fileName != null) Base64.getEncoder().encodeToString(bytes) else null
            )
        )
    }

    private val wsServer = BrowserWebSocketServer(
        host = host,
        port = wsPort,
        targetFps = targetFps,
        maxInFlightFrames = 2,
        token = token,
        httpServer = httpServer
    ).apply {
        activeRenderMode = "webgl"
        onClientMessage = { msg -> inputSink?.invoke(msg) }
    }

    fun start() {
        httpServer.start()
        wsServer.start()
    }

    fun stop() {
        runCatching { wsServer.stop(1000) }
        runCatching { httpServer.stop() }
    }

    override fun bindInputSink(sink: (RemoteUiMessage) -> Unit) {
        inputSink = sink
        if (wsServer.hasActiveClient) {
            sink(
                RemoteUiMessage.Hello(
                    protocolVersion = 1,
                    width = 1280,
                    height = 720,
                    dpr = 1f,
                    preferredRenderMode = "webgl"
                )
            )
        }
    }

    override fun onDrawData(packet: ByteBuffer) {
        wsServer.sendBinaryPacket(packet)
    }

    override fun onTexturePacket(packet: ByteBuffer) {
        wsServer.sendBinaryPacket(packet)
    }

    override fun updatePrevizJpeg(textureId: Long, width: Int, height: Int, jpegBytes: ByteArray, size: Int) {
        val snap = previzSnapshots.computeIfAbsent(textureId) {
            previzStore.createSnapshot(size)
        }
        previzStore.updateJpeg(snap, textureId, width, height, false, jpegBytes, size)
    }

    override fun onControlMessage(message: RemoteUiMessage) {
        when (message) {
            is RemoteUiMessage.SaveFile -> {
                val bytes = message.dataBase64?.let { Base64.getDecoder().decode(it) } ?: ByteArray(0)
                if (bytes.size <= 512 * 1024) {
                    wsServer.sendJson(message)
                } else {
                    val url = httpServer.registerDownload(message.defaultName, bytes)
                    wsServer.sendJson(message.copy(dataBase64 = null, downloadUrl = url))
                }
            }
            else -> wsServer.sendJson(message)
        }
    }
}
