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

package org.deltacv.visiongraph.plugin.remoteui

import org.deltacv.visiongraph.engine.ByteMessages
import org.deltacv.visiongraph.engine.client.PaperVisionEngineClient
import org.deltacv.visiongraph.remoteui.BinaryFrameHeader
import org.deltacv.visiongraph.remoteui.REMOTE_UI_BYTE_TAG
import org.deltacv.visiongraph.remoteui.RemoteUiEngineMessage
import org.deltacv.visiongraph.remoteui.RemoteUiEventResponse
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.deltacv.visiongraph.remoteui.RemoteUiTransport
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Higher-level [RemoteUiTransport] layered on top of [PaperVisionEngineClient] and
 * [org.deltacv.visiongraph.engine.bridge.PaperVisionEngineBridge], using [ByteMessages]
 * framing for binary packets.
 */
class RemoteUiClientTransport(
    private val engineClient: PaperVisionEngineClient,
    private val onWakeup: () -> Unit
) : RemoteUiTransport {

    private val incomingUiMessages = ConcurrentLinkedQueue<RemoteUiMessage>()
    private val uiFrameIdCounter = AtomicLong(0)
    private val inFlightFrames = AtomicInteger(0)

    @Volatile
    private var lastFrameSentAtMs = 0L

    val prefixBytes: Int = ByteMessages.headerSize(REMOTE_UI_BYTE_TAG)

    override val hasActiveClient: Boolean
        get() = engineClient.bridge.isConnected

    override val maxInFlightFrames: Int = 2

    init {
        engineClient.setResponseHandlerOf<RemoteUiEventResponse> { response ->
            when (val uiMsg = response.message) {
                is RemoteUiMessage.FrameAck -> {
                    inFlightFrames.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                    onWakeup()
                }
                else -> {
                    incomingUiMessages.add(uiMsg)
                    onWakeup()
                }
            }
        }
    }

    override fun canSendFrame(): Boolean {
        if (!engineClient.bridge.canSendBytes) return false
        val inFlight = inFlightFrames.get()
        if (inFlight >= maxInFlightFrames) {
            if (System.currentTimeMillis() - lastFrameSentAtMs > 500L) {
                inFlightFrames.set(0)
                return true
            }
            return false
        }
        return true
    }

    override fun sendBinaryPacket(packet: ByteBuffer) {
        engineClient.bridge.sendBytes(packet)
    }

    override fun sendDrawDataFrame(buffer: ByteArray, totalSize: Int, payloadSize: Int) {
        if (!engineClient.bridge.isConnected) return
        val frameId = uiFrameIdCounter.incrementAndGet()
        BinaryFrameHeader.putLongBE(buffer, prefixBytes + 1, frameId)
        ByteMessages.writeHeader(REMOTE_UI_BYTE_TAG, 0, payloadSize, ByteBuffer.wrap(buffer))
        inFlightFrames.incrementAndGet()
        lastFrameSentAtMs = System.currentTimeMillis()
        engineClient.bridge.sendBytes(ByteBuffer.wrap(buffer, 0, totalSize))
    }

    override fun sendControl(message: RemoteUiMessage) {
        engineClient.sendMessage(RemoteUiEngineMessage(message), awaitResponse = false)
    }

    override fun pollControl(): RemoteUiMessage? = incomingUiMessages.poll()
}
