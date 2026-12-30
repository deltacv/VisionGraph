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

package org.deltacv.visiongraph.platform.browser.render

import imgui.ImGui
import imgui.type.ImInt
import org.deltacv.visiongraph.platform.browser.net.BrowserHttpServer
import org.deltacv.visiongraph.remoteui.RemoteFileFilterDto
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.deltacv.visiongraph.remoteui.TexturePacketStore
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Shared frame-pacing and wakeup primitive for headless/remote ImGui render loops.
 */
class RemoteUiFramePacer(
    private val minFrameIntervalNs: Long = 1_500_000L
) {
    private val wakeupLock = ReentrantLock()
    private val wakeupCondition = wakeupLock.newCondition()

    @Volatile
    private var wakeupSignaled = false

    fun signalWakeup() {
        wakeupLock.withLock {
            wakeupSignaled = true
            wakeupCondition.signalAll()
        }
    }

    fun waitForNextFrameOrInput(elapsedNs: Long, remainingNs: Long, shouldContinue: () -> Boolean) {
        val minRemaining = (minFrameIntervalNs - elapsedNs).coerceAtLeast(0L)
        if (minRemaining > 0L) {
            Thread.sleep(minRemaining / 1_000_000L, (minRemaining % 1_000_000L).toInt())
        }
        val waitNs = remainingNs - minRemaining
        if (waitNs <= 0L) return

        wakeupLock.withLock {
            if (!wakeupSignaled && shouldContinue()) {
                wakeupCondition.await(waitNs, TimeUnit.NANOSECONDS)
            }
            wakeupSignaled = false
        }
    }
}

/**
 * Builds the ImGui font atlas as RGBA32, binds [TexturePacketStore.FONT_ATLAS_TEXTURE_ID],
 * and registers it in [store].
 */
fun buildAndRegisterImGuiFontAtlas(store: TexturePacketStore): Pair<Int, Int> {
    val w = ImInt()
    val h = ImInt()
    val fonts = ImGui.getIO().fonts
    val pixels = fonts.getTexDataAsRGBA32(w, h)
    fonts.setTexID(TexturePacketStore.FONT_ATLAS_TEXTURE_ID)
    store.registerFontAtlas(w.get(), h.get(), pixels)
    fonts.clearTexData()
    return w.get() to h.get()
}

/**
 * Builds a [RemoteUiMessage.SaveFile] payload, inline Base64 for <= 512 KiB or HTTP download URL otherwise.
 */
fun buildSaveFileMessage(
    httpServer: BrowserHttpServer,
    requestId: String,
    defaultName: String,
    filters: List<RemoteFileFilterDto>,
    bytes: ByteArray
): RemoteUiMessage.SaveFile {
    return if (bytes.size <= 512 * 1024) {
        RemoteUiMessage.SaveFile(
            requestId = requestId,
            defaultName = defaultName,
            filters = filters,
            dataBase64 = Base64.getEncoder().encodeToString(bytes)
        )
    } else {
        val url = httpServer.registerDownload(defaultName, bytes)
        RemoteUiMessage.SaveFile(
            requestId = requestId,
            defaultName = defaultName,
            filters = filters,
            downloadUrl = url
        )
    }
}
