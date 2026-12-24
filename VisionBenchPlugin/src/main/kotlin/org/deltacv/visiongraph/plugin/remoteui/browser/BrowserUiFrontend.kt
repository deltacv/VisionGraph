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

import org.deltacv.common.util.loggerForThis
import org.deltacv.eocvsim.plugin.api.PluginHttpHandler
import org.deltacv.eocvsim.plugin.api.PluginHttpResponse
import org.deltacv.eocvsim.plugin.api.PluginWsHandler
import org.deltacv.eocvsim.plugin.api.PluginWsSession
import org.deltacv.visiongraph.platform.browser.net.BrowserHttpServer
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import org.deltacv.visiongraph.remoteui.RemoteUiFrontend
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.deltacv.visiongraph.remoteui.RemoteUiProtocolJson
import org.deltacv.visiongraph.remoteui.TexturePacketStore
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * [RemoteUiFrontend] backed by [BrowserHttpServer] + [BrowserWebSocketServer] (standalone)
 * or in-process [PluginHttpHandler] + [PluginWsHandler] callbacks when hosted by VisionBenchServer.
 */
class BrowserUiFrontend(
    val host: String = "127.0.0.1",
    val httpPort: Int = 8080,
    val wsPort: Int = 8081,
    private val token: String? = null,
    private val targetFps: Int = 60,
    private val hostedMode: Boolean = false
) : RemoteUiFrontend {

    private val logger by loggerForThis()

    override val prefersRawPrevizPixels: Boolean = false

    @Volatile
    private var inputSink: ((RemoteUiMessage) -> Unit)? = null

    private val hostedSessionLock = Any()

    @Volatile
    private var activeHostedSession: PluginWsSession? = null

    @Volatile
    private var lastHello: RemoteUiMessage.Hello? = null

    private val previzSnapshots = ConcurrentHashMap<Long, TexturePacketStore.TextureSnapshot>()
    private val previzStore = TexturePacketStore(
        prefixBytes = 0,
        sendPacket = { sendBinary(it) }
    )

    private val httpServer = BrowserHttpServer(
        host = host,
        port = httpPort,
        wsPort = wsPort,
        token = token,
        wsPath = if (hostedMode) "./ws" else null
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

    private val wsServer: BrowserWebSocketServer? = if (hostedMode) {
        null
    } else {
        BrowserWebSocketServer(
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
    }

    fun start() {
        if (hostedMode) return
        httpServer.start()
        wsServer?.start()
    }

    fun stop() {
        if (hostedMode) {
            val session = synchronized(hostedSessionLock) {
                val s = activeHostedSession
                activeHostedSession = null
                s
            }
            runCatching { session?.close(1000, "Editor closed") }
            return
        }
        runCatching { wsServer?.stop(1000) }
        runCatching { httpServer.stop() }
    }

    fun createHttpHandler(): PluginHttpHandler = PluginHttpHandler { request ->
        val response = httpServer.handleRequest(
            method = request.method,
            rawPath = request.path,
            queryString = request.queryString,
            headers = request.headers.mapValues { listOf(it.value) },
            body = request.body
        )
        PluginHttpResponse(
            status = response.status,
            contentType = response.contentType,
            headers = response.headers,
            body = response.body
        )
    }

    fun createWsHandler(): PluginWsHandler = object : PluginWsHandler {
        override fun onConnect(session: PluginWsSession) {
            val prev = synchronized(hostedSessionLock) {
                val existing = activeHostedSession
                activeHostedSession = session
                existing
            }
            if (prev != null && prev.sessionId != session.sessionId) {
                logger.info("Replacing previous hosted browser session {}", prev.sessionId)
                runCatching { prev.close(4000, "Replaced by newer session") }
            }
            logger.info("Hosted browser client connected: {}", session.sessionId)
        }

        override fun onText(session: PluginWsSession, text: String) {
            if (session.sessionId != activeHostedSession?.sessionId) return
            try {
                val decoded = RemoteUiProtocolJson.decodeFromString(RemoteUiMessage.serializer(), text)
                when (decoded) {
                    is RemoteUiMessage.Ping -> {
                        session.sendText(
                            RemoteUiProtocolJson.encodeToString(
                                RemoteUiMessage.serializer(),
                                RemoteUiMessage.Pong(decoded.timestamp)
                            )
                        )
                    }
                    is RemoteUiMessage.Hello -> {
                        lastHello = decoded
                        session.sendText(
                            RemoteUiProtocolJson.encodeToString(
                                RemoteUiMessage.serializer(),
                                RemoteUiMessage.Welcome(
                                    protocolVersion = 1,
                                    targetFps = targetFps,
                                    maxInFlightFrames = 2,
                                    activeRenderMode = "webgl"
                                )
                            )
                        )
                        inputSink?.invoke(decoded)
                    }
                    else -> inputSink?.invoke(decoded)
                }
            } catch (e: Exception) {
                logger.warn("Failed to decode hosted browser message: {}", e.message)
            }
        }

        override fun onClose(session: PluginWsSession, statusCode: Int, reason: String?) {
            synchronized(hostedSessionLock) {
                if (activeHostedSession?.sessionId == session.sessionId) {
                    activeHostedSession = null
                }
            }
            logger.info("Hosted browser client disconnected (code={}, reason={})", statusCode, reason)
        }

        override fun onError(session: PluginWsSession, error: Throwable?) {
            logger.warn("Hosted browser WebSocket error on {}: {}", session.sessionId, error?.message)
        }
    }

    override fun bindInputSink(sink: (RemoteUiMessage) -> Unit) {
        inputSink = sink
        val hasClient = if (hostedMode) activeHostedSession != null else wsServer?.hasActiveClient == true
        if (hasClient) {
            sink(
                lastHello ?: RemoteUiMessage.Hello(
                    protocolVersion = 1,
                    width = 1280,
                    height = 720,
                    dpr = 1f,
                    preferredRenderMode = "webgl"
                )
            )
        }
    }

    override fun onClientConnected() {
        val hasClient = if (hostedMode) activeHostedSession != null else wsServer?.hasActiveClient == true
        val hello = lastHello ?: if (hasClient) {
            RemoteUiMessage.Hello(
                protocolVersion = 1,
                width = 1280,
                height = 720,
                dpr = 1f,
                preferredRenderMode = "webgl"
            )
        } else null
        if (hello != null) {
            inputSink?.invoke(hello)
        }
    }

    private fun sendBinary(packet: ByteBuffer) {
        if (hostedMode) {
            val session = activeHostedSession ?: return
            val copy = ByteArray(packet.remaining())
            packet.slice().get(copy)
            session.sendBinary(copy)
        } else {
            wsServer?.sendBinaryPacket(packet)
        }
    }

    private fun sendTextMessage(message: RemoteUiMessage) {
        if (hostedMode) {
            val session = activeHostedSession ?: return
            session.sendText(RemoteUiProtocolJson.encodeToString(RemoteUiMessage.serializer(), message))
        } else {
            wsServer?.sendJson(message)
        }
    }

    override fun onDrawData(packet: ByteBuffer) {
        sendBinary(packet)
    }

    override fun onTexturePacket(packet: ByteBuffer) {
        sendBinary(packet)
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
                    sendTextMessage(message)
                } else {
                    val url = httpServer.registerDownload(message.defaultName, bytes)
                    sendTextMessage(message.copy(dataBase64 = null, downloadUrl = url))
                }
            }
            else -> sendTextMessage(message)
        }
    }
}
