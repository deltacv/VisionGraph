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

package org.deltacv.visiongraph.engine.bridge

import org.deltacv.visiongraph.engine.client.PaperVisionEngineClient
import org.deltacv.visiongraph.engine.client.message.PaperVisionEngineMessage
import org.deltacv.visiongraph.engine.client.response.PaperVisionEngineMessageResponse
import org.deltacv.visiongraph.util.event.PaperEventHandler
import java.nio.ByteBuffer

interface PaperVisionEngineBridge {
    val isConnected: Boolean

    val canSendBytes: Boolean
        get() = isConnected

    val onClientProcess: PaperEventHandler

    fun connectClient(client: PaperVisionEngineClient)
    fun terminate(client: PaperVisionEngineClient)

    fun broadcastBytes(bytes: ByteArray)
    fun sendBytes(bytes: ByteBuffer) {}

    fun sendMessage(client: PaperVisionEngineClient, message: PaperVisionEngineMessage)
    fun acceptResponse(response: PaperVisionEngineMessageResponse)
}



