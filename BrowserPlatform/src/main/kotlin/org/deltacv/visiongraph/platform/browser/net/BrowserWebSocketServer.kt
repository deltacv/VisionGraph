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

import org.deltacv.visiongraph.platform.PlatformFileFilter
import org.deltacv.visiongraph.platform.browser.BrowserWindow
import org.deltacv.visiongraph.remoteui.BinaryFrameHeader
import org.deltacv.visiongraph.remoteui.RemoteFileFilterDto
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.deltacv.visiongraph.remoteui.RemoteUiProtocolJson
import org.deltacv.visiongraph.remoteui.RemoteUiTransport
import org.deltacv.visiongraph.util.loggerForThis
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class BrowserWebSocketServer(
    host: String,
    port: Int,
    private val targetFps: Int,
    override val maxInFlightFrames: Int = 2,
    private val token: String? = null,
    private val httpServer: BrowserHttpServer
) : WebSocketServer(InetSocketAddress(host, port)), BrowserWindow.Transport, RemoteUiTransport {

    private val logger by loggerForThis()

    val incomingMessages = ConcurrentLinkedQueue<BrowserMessage>()

    private val sessionLock = Any()

    @Volatile
    private var activeClient: WebSocket? = null

    private val frameIdCounter = AtomicLong(0)
    private val inFlightFrames = AtomicInteger(0)

    @Volatile
    private var lastFrameSentAtMs: Long = 0L

    @Volatile
    var forceNextFrame: Boolean = false

    var onInputWakeup: (() -> Unit)? = null
    var onClientMessage: ((RemoteUiMessage) -> Unit)? = null
    var activeRenderMode: String = "jpeg"

    init {
        isTcpNoDelay = true
    }

    override val hasActiveClient: Boolean
        get() = activeClient?.isOpen == true

    override fun onStart() {
        logger.info("Browser WebSocket server listening on ws://{}:{}", address.hostString, port)
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        if (!validateToken(handshake)) {
            conn.close(4001, "Unauthorized")
            return
        }

        val prev = synchronized(sessionLock) {
            val existing = activeClient
            activeClient = conn
            inFlightFrames.set(0)
            forceNextFrame = true
            existing
        }

        if (prev != null && prev != conn && prev.isOpen) {
            logger.info("Replacing previous browser session with new connection {}", conn.remoteSocketAddress)
            prev.close(4000, "Replaced by newer session")
        }

        logger.info("Browser client connected: {}", conn.remoteSocketAddress)
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        synchronized(sessionLock) {
            if (activeClient == conn) {
                activeClient = null
                inFlightFrames.set(0)
            }
        }
        logger.info("Browser client disconnected (code={}, reason={})", code, reason)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        if (conn != activeClient) return
        try {
            val decoded = RemoteUiProtocolJson.decodeFromString(RemoteUiMessage.serializer(), message)
            when (decoded) {
                is RemoteUiMessage.FrameAck -> {
                    inFlightFrames.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                    onClientMessage?.invoke(decoded)
                    onInputWakeup?.invoke()
                }
                is RemoteUiMessage.Ping -> {
                    sendJson(RemoteUiMessage.Pong(decoded.timestamp))
                }
                is RemoteUiMessage.Hello -> {
                    inFlightFrames.set(0)
                    forceNextFrame = true
                    sendJson(
                        RemoteUiMessage.Welcome(
                            protocolVersion = 1,
                            targetFps = targetFps,
                            maxInFlightFrames = maxInFlightFrames,
                            activeRenderMode = activeRenderMode
                        )
                    )
                    val handler = onClientMessage
                    if (handler != null) handler(decoded) else incomingMessages.add(decoded)
                    onInputWakeup?.invoke()
                }
                else -> {
                    val handler = onClientMessage
                    if (handler != null) handler(decoded) else incomingMessages.add(decoded)
                    onInputWakeup?.invoke()
                }
            }
        } catch (e: Exception) {
            logger.warn("Failed to decode browser message: {}", e.message)
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        logger.error("WebSocket error", ex)
    }

    override fun canSendFrame(): Boolean {
        val client = activeClient ?: return false
        if (!client.isOpen || client.hasBufferedData()) return false

        val inFlight = inFlightFrames.get()
        if (inFlight >= maxInFlightFrames) {
            // Safety valve if an ack was dropped
            if (System.currentTimeMillis() - lastFrameSentAtMs > 500L) {
                inFlightFrames.set(0)
                return true
            }
            return false
        }
        return true
    }

    fun sendBinaryFrame(buffer: ByteArray, totalSize: Int, width: Int, height: Int, jpegSize: Int) {
        val client = activeClient ?: return
        if (!client.isOpen) return

        val frameId = frameIdCounter.incrementAndGet()
        BinaryFrameHeader.write(buffer, frameId, width, height, jpegSize)
        inFlightFrames.incrementAndGet()
        lastFrameSentAtMs = System.currentTimeMillis()

        // Java-WebSocket copies/queues the ByteBuffer slice immediately on send()
        client.send(ByteBuffer.wrap(buffer, 0, totalSize))
    }

    override fun sendDrawDataFrame(buffer: ByteArray, totalSize: Int, payloadSize: Int) {
        val client = activeClient ?: return
        if (!client.isOpen) return

        val frameId = frameIdCounter.incrementAndGet()
        BinaryFrameHeader.putLongBE(buffer, 1, frameId)
        inFlightFrames.incrementAndGet()
        lastFrameSentAtMs = System.currentTimeMillis()

        client.send(ByteBuffer.wrap(buffer, 0, totalSize))
    }

    override fun sendBinaryPacket(packet: ByteBuffer) {
        val client = activeClient ?: return
        if (!client.isOpen) return
        client.send(packet)
    }

    override fun sendControl(message: RemoteUiMessage) = sendJson(message)

    override fun pollControl(): RemoteUiMessage? = incomingMessages.poll()

    fun sendJson(message: RemoteUiMessage) {
        val client = activeClient ?: return
        if (!client.isOpen) return
        client.send(RemoteUiProtocolJson.encodeToString(RemoteUiMessage.serializer(), message))
    }

    override fun sendTitle(title: String) {
        sendJson(RemoteUiMessage.WindowTitle(title))
    }

    override fun sendClipboardSet(text: String) {
        sendJson(RemoteUiMessage.ClipboardSet(text))
    }

    fun sendConfig(configJson: String) {
        sendJson(RemoteUiMessage.SaveConfig(configJson))
    }

    override fun sendSaveFile(
        requestId: String,
        defaultName: String,
        filters: List<PlatformFileFilter>,
        content: ByteArray
    ) {
        val dtoFilters = filters.map { RemoteFileFilterDto(it.name, it.extensions) }
        if (content.size <= 512 * 1024) {
            sendJson(
                RemoteUiMessage.SaveFile(
                    requestId = requestId,
                    defaultName = defaultName,
                    filters = dtoFilters,
                    dataBase64 = Base64.getEncoder().encodeToString(content)
                )
            )
        } else {
            val url = httpServer.registerDownload(defaultName, content)
            sendJson(
                RemoteUiMessage.SaveFile(
                    requestId = requestId,
                    defaultName = defaultName,
                    filters = dtoFilters,
                    downloadUrl = url
                )
            )
        }
    }

    override fun sendOpenFileRequest(requestId: String, filters: List<PlatformFileFilter>) {
        sendJson(
            RemoteUiMessage.OpenFileRequest(
                requestId = requestId,
                filters = filters.map { RemoteFileFilterDto(it.name, it.extensions) },
                multiple = false
            )
        )
    }

    private fun validateToken(handshake: ClientHandshake): Boolean {
        if (token == null) return true
        val descriptor = handshake.resourceDescriptor ?: return false
        val qIdx = descriptor.indexOf('?')
        if (qIdx < 0) return false
        val query = descriptor.substring(qIdx + 1)
        val provided = query.split("&")
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx > 0 && part.substring(0, idx) == "token") {
                    URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                } else null
            }.firstOrNull()
        return provided == token
    }
}
