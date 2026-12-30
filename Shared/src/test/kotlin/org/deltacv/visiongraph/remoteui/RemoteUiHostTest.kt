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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.deltacv.visiongraph.engine.ByteMessageTag
import org.deltacv.visiongraph.engine.ByteMessages
import org.deltacv.visiongraph.engine.MessageHandlerPaperVisionEngine
import org.deltacv.visiongraph.engine.client.response.PaperVisionEngineMessageResponse
import java.nio.ByteBuffer

private class RecordingEngine : MessageHandlerPaperVisionEngine() {
    val sentResponses = mutableListOf<PaperVisionEngineMessageResponse>()
    override fun sendBytes(bytes: ByteArray) {}
    override fun sendResponse(response: PaperVisionEngineMessageResponse) {
        sentResponses.add(response)
    }
}

private class RecordingFrontend : RemoteUiFrontend {
    override val prefersRawPrevizPixels: Boolean = false
    val drawDataTypes = mutableListOf<Byte>()
    val textureTypes = mutableListOf<Byte>()
    val controlMessages = mutableListOf<RemoteUiMessage>()
    var connectedCount = 0
    var sink: ((RemoteUiMessage) -> Unit)? = null

    override fun bindInputSink(sink: (RemoteUiMessage) -> Unit) {
        this.sink = sink
    }

    override fun onClientConnected() {
        connectedCount++
    }

    override fun onDrawData(packet: ByteBuffer) {
        drawDataTypes.add(packet.get(packet.position()))
    }

    override fun onTexturePacket(packet: ByteBuffer) {
        textureTypes.add(packet.get(packet.position()))
    }

    override fun onControlMessage(message: RemoteUiMessage) {
        controlMessages.add(message)
    }
}

class RemoteUiHostTest : FunSpec({

    test("routes REMOTE_UI_BYTE_TAG draw and texture frames to attached frontend") {
        val engine = RecordingEngine()
        val host = RemoteUiHost(engine)
        val frontend = RecordingFrontend()
        host.attachFrontend(frontend)

        val drawBytes = ByteMessages.toBytes(REMOTE_UI_BYTE_TAG, 0, byteArrayOf(BinaryFrameHeader.TYPE_DRAW_DATA, 1, 2))
        val texRaw = ByteMessages.toBytes(REMOTE_UI_BYTE_TAG, 0, byteArrayOf(BinaryFrameHeader.TYPE_TEXTURE_RAW, 3))
        val texJpeg = ByteMessages.toBytes(REMOTE_UI_BYTE_TAG, 0, byteArrayOf(BinaryFrameHeader.TYPE_TEXTURE_JPEG, 4))
        val texDel = ByteMessages.toBytes(REMOTE_UI_BYTE_TAG, 0, byteArrayOf(BinaryFrameHeader.TYPE_TEXTURE_DELETE, 5))
        val unrelated = ByteMessages.toBytes(ByteMessageTag.fromString("other-tag"), 0, byteArrayOf(BinaryFrameHeader.TYPE_DRAW_DATA))

        listOf(drawBytes, texRaw, texJpeg, texDel, unrelated).forEach {
            engine.acceptBytes(ByteBuffer.wrap(it))
        }

        frontend.drawDataTypes.shouldContainExactly(BinaryFrameHeader.TYPE_DRAW_DATA)
        frontend.textureTypes.shouldContainExactly(
            BinaryFrameHeader.TYPE_TEXTURE_RAW,
            BinaryFrameHeader.TYPE_TEXTURE_JPEG,
            BinaryFrameHeader.TYPE_TEXTURE_DELETE
        )
    }

    test("tracks BindPrevizTexture bindings and forwards other control messages") {
        val engine = RecordingEngine()
        val host = RemoteUiHost(engine)
        val frontend = RecordingFrontend()
        host.attachFrontend(frontend)

        engine.acceptMessage(RemoteUiEngineMessage(RemoteUiMessage.BindPrevizTexture("sessA", 0, 42L)))
        engine.acceptMessage(RemoteUiEngineMessage(RemoteUiMessage.WindowTitle("Hello")))

        host.resolvePrevizTextureId("sessA", 0) shouldBe 42L
        frontend.controlMessages.shouldContainExactly(RemoteUiMessage.WindowTitle("Hello"))

        host.clearPrevizTextureBindings("sessA")
        host.resolvePrevizTextureId("sessA", 0).shouldBeNull()
    }

    test("frontend input sink wraps events in RemoteUiEventResponse") {
        val engine = RecordingEngine()
        val host = RemoteUiHost(engine)
        val frontend = RecordingFrontend()
        host.attachFrontend(frontend)

        frontend.sink?.invoke(RemoteUiMessage.CloseRequest)
        host.notifyClientConnected()

        engine.sentResponses.size shouldBe 1
        (engine.sentResponses[0] as RemoteUiEventResponse).message shouldBe RemoteUiMessage.CloseRequest
        frontend.connectedCount shouldBe 1
    }
})
