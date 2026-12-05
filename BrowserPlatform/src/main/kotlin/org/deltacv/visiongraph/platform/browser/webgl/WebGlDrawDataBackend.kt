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

package org.deltacv.visiongraph.platform.browser.webgl

import imgui.ImGui
import imgui.type.ImInt
import org.deltacv.visiongraph.VisionGraph
import org.deltacv.visiongraph.platform.PlatformTextureFactory
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import org.deltacv.visiongraph.platform.browser.render.BrowserRenderBackend
import org.deltacv.visiongraph.remoteui.DrawDataSerializer
import org.deltacv.visiongraph.remoteui.TexturePacketStore
import org.deltacv.visiongraph.util.ElapsedTime
import org.deltacv.visiongraph.util.loggerForThis

/**
 * Pure-CPU ImGui backend that serializes [imgui.ImDrawData] and [WebGlTextureFactory] updates
 * directly to the browser's WebGL2 renderer (requires zero server-side OpenGL/EGL/GLFW).
 */
class WebGlDrawDataBackend(
    wsServer: BrowserWebSocketServer
) : BrowserRenderBackend {

    companion object {
        private const val FORCE_RESEND_SEC = 5.0
    }

    private val logger by loggerForThis()

    override val modeName: String = "webgl"
    private val webGlTextureFactory = WebGlTextureFactory(wsServer)
    override val textureFactory: PlatformTextureFactory = webGlTextureFactory

    private val serializer = DrawDataSerializer()

    override fun initContext() {
        logger.info("Initialized pure-CPU WebGL DrawData backend (no server OpenGL/EGL/GLFW needed)")
    }

    override fun initAfterVisionGraph(visionGraph: VisionGraph) {
        val w = ImInt()
        val h = ImInt()
        val fonts = ImGui.getIO().fonts
        val pixels = fonts.getTexDataAsRGBA32(w, h)
        fonts.setTexID(TexturePacketStore.FONT_ATLAS_TEXTURE_ID)
        webGlTextureFactory.registerFontAtlas(w.get(), h.get(), pixels)
        fonts.clearTexData()
        logger.info("Built ImGui font atlas ({}x{}) for WebGL streaming", w.get(), h.get())
    }

    override fun beginImGuiFrame() {
        ImGui.newFrame()
    }

    override fun endImGuiFrameAndStream(
        wsServer: BrowserWebSocketServer,
        idleTimer: ElapsedTime,
        forceResendTimer: ElapsedTime,
        pendingIdleRefinement: Boolean
    ): Boolean {
        ImGui.render()

        if (!wsServer.hasActiveClient || !wsServer.canSendFrame()) return false

        val force = wsServer.forceNextFrame || forceResendTimer.seconds >= FORCE_RESEND_SEC
        val frame = serializer.serializeIfChanged(ImGui.getDrawData(), force) ?: return false

        wsServer.forceNextFrame = false
        forceResendTimer.reset()
        wsServer.sendDrawDataFrame(frame.buffer, frame.totalSize)
        return true
    }

    override fun onResize(pixelWidth: Int, pixelHeight: Int) {
        // WebGL client resizes its canvas directly; ImGuiIO displaySize handles projection.
    }

    override fun onClientHello(wsServer: BrowserWebSocketServer) {
        webGlTextureFactory.replayAllTextures()
        wsServer.forceNextFrame = true
    }

    override fun destroy() {
        // No native GPU/GL resources held on server.
    }
}
