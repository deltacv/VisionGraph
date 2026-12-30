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

package org.deltacv.visiongraph.engine.client

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.deltacv.visiongraph.engine.bridge.PaperVisionEngineBridge
import org.deltacv.visiongraph.engine.client.message.PaperVisionEngineMessage
import org.deltacv.visiongraph.engine.client.message.PaperVisionEngineMessageBase
import org.deltacv.visiongraph.engine.client.response.OkResponse
import org.deltacv.visiongraph.engine.client.response.PaperVisionEngineMessageResponse
import org.deltacv.visiongraph.engine.client.response.StringResponse
import org.deltacv.visiongraph.util.event.PaperEventHandler

private class FakeBridge : PaperVisionEngineBridge {
    override val isConnected: Boolean = true
    override val onClientProcess = PaperEventHandler("FakeBridge-OnClientProcess")
    val sentMessages = mutableListOf<PaperVisionEngineMessage>()

    override fun connectClient(client: PaperVisionEngineClient) {}
    override fun terminate(client: PaperVisionEngineClient) {}
    override fun broadcastBytes(bytes: ByteArray) {}
    override fun sendMessage(client: PaperVisionEngineClient, message: PaperVisionEngineMessage) {
        sentMessages.add(message)
    }
    override fun acceptResponse(response: PaperVisionEngineMessageResponse) {}
}

private class TestMessage(override var persistent: Boolean = false) : PaperVisionEngineMessageBase()

class PaperVisionEngineClientTest : FunSpec({

    test("sendMessage matches response by id and removes non-persistent messages") {
        val bridge = FakeBridge()
        val client = PaperVisionEngineClient(bridge)
        val msg = TestMessage(persistent = false)
        var received: PaperVisionEngineMessageResponse? = null
        msg.onResponse { received = it }

        client.sendMessage(msg)
        bridge.sentMessages.shouldContainExactly(msg)

        val response = OkResponse().apply { id = msg.id }
        client.acceptResponse(response)
        received shouldBe response

        // Second response with same id should not re-trigger the non-persistent message
        received = null
        client.acceptResponse(response)
        received shouldBe null
    }

    test("sendMessage with awaitResponse=false sends without tracking") {
        val bridge = FakeBridge()
        val client = PaperVisionEngineClient(bridge)
        val msg = TestMessage()
        var received = false
        msg.onResponse { received = true }

        client.sendMessage(msg, awaitResponse = false)
        bridge.sentMessages.shouldContainExactly(msg)

        client.acceptResponse(OkResponse().apply { id = msg.id })
        received shouldBe false
    }

    test("unsolicited responses dispatch to setResponseHandlerOf") {
        val client = PaperVisionEngineClient(FakeBridge())
        val received = mutableListOf<String>()
        client.setResponseHandlerOf<StringResponse> { received.add(it.value) }

        client.acceptResponse(StringResponse("hello").apply { id = -1 })
        received.shouldContainExactly("hello")
    }
})
