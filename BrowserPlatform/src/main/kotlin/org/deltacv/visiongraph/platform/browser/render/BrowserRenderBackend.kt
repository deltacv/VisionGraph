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
import imgui.gl3.ImGuiImplGl3
import org.deltacv.visiongraph.VisionGraph
import org.deltacv.visiongraph.platform.PlatformTextureFactory
import org.deltacv.visiongraph.platform.browser.gl.FboRenderTarget
import org.deltacv.visiongraph.platform.browser.gl.OffscreenGlContext
import org.deltacv.visiongraph.platform.browser.gl.createOffscreenGlContext
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import org.deltacv.visiongraph.platform.browser.stream.FrameStreamWorker
import org.deltacv.visiongraph.platform.lwjgl.texture.OpenGLTextureFactory
import org.deltacv.visiongraph.util.ElapsedTime
import org.deltacv.visiongraph.util.MemoryPool
import org.deltacv.visiongraph.util.PooledJpegEncoder

interface BrowserRenderBackend {
    val modeName: String
    val textureFactory: PlatformTextureFactory

    fun initContext()
    fun initAfterVisionGraph(visionGraph: VisionGraph)
    fun beginImGuiFrame()
    fun endImGuiFrameAndStream(
        wsServer: BrowserWebSocketServer,
        idleTimer: ElapsedTime,
        forceResendTimer: ElapsedTime,
        pendingIdleRefinement: Boolean
    ): Boolean

    fun onResize(pixelWidth: Int, pixelHeight: Int)
    fun onClientHello(wsServer: BrowserWebSocketServer) {}
    fun destroy()
}

class JpegStreamBackend(
    private val wsServer: BrowserWebSocketServer,
    initialWidth: Int = 1280,
    initialHeight: Int = 720
) : BrowserRenderBackend {

    companion object {
        private const val INTERACTIVE_QUALITY = 48
        private const val IDLE_QUALITY = 90
        private const val IDLE_REFINE_DELAY_SEC = 0.15
        private const val FORCE_RESEND_SEC = 5.0
    }

    override val modeName: String = "jpeg"
    override val textureFactory: PlatformTextureFactory = OpenGLTextureFactory

    private val glContext: OffscreenGlContext = createOffscreenGlContext()
    private val fbo = FboRenderTarget(initialWidth, initialHeight)
    private val imGuiGl3 = ImGuiImplGl3()

    private val memoryPool = MemoryPool(tierCapacity = 4)
    private val jpegEncoder = PooledJpegEncoder(memoryPool, headerOffset = 21)
    private val streamWorker = FrameStreamWorker(
        memoryPool = memoryPool,
        jpegEncoder = jpegEncoder,
        wsServer = wsServer,
        initialWidth = initialWidth,
        initialHeight = initialHeight
    )

    private var glInitialized = false
    private var imGuiGl3Initialized = false

    override fun initContext() {
        glContext.init()
        glInitialized = true
        fbo.init()
        streamWorker.start()
    }

    override fun initAfterVisionGraph(visionGraph: VisionGraph) {
        val glslVersion = if (System.getProperty("os.name").lowercase().contains("mac")) {
            "#version 150"
        } else {
            "#version 130"
        }
        imGuiGl3.init(glslVersion)
        imGuiGl3Initialized = true
    }

    override fun beginImGuiFrame() {
        imGuiGl3.newFrame()
        ImGui.newFrame()
    }

    override fun endImGuiFrameAndStream(
        wsServer: BrowserWebSocketServer,
        idleTimer: ElapsedTime,
        forceResendTimer: ElapsedTime,
        pendingIdleRefinement: Boolean
    ): Boolean {
        ImGui.render()

        fbo.bindAndClear()
        imGuiGl3.renderDrawData(ImGui.getDrawData())
        fbo.unbind()

        if (!wsServer.hasActiveClient || !wsServer.canSendFrame()) return false

        val shouldRefine = pendingIdleRefinement && idleTimer.seconds >= IDLE_REFINE_DELAY_SEC
        val force = wsServer.forceNextFrame || shouldRefine || forceResendTimer.seconds >= FORCE_RESEND_SEC

        val captureBuffer = streamWorker.acquireGlCaptureBuffer(fbo.rgbByteCount)
        if (!fbo.captureRgbInto(captureBuffer, force)) return false

        wsServer.forceNextFrame = false
        forceResendTimer.reset()

        val quality = if (idleTimer.seconds >= IDLE_REFINE_DELAY_SEC) {
            IDLE_QUALITY
        } else {
            INTERACTIVE_QUALITY
        }

        streamWorker.submitCapturedFrame(fbo.width, fbo.height, quality)
        return shouldRefine
    }

    override fun onResize(pixelWidth: Int, pixelHeight: Int) {
        fbo.resize(pixelWidth, pixelHeight)
        streamWorker.resize(pixelWidth, pixelHeight)
    }

    override fun destroy() {
        runCatching { streamWorker.stop() }
        if (imGuiGl3Initialized) runCatching { imGuiGl3.shutdown() }
        runCatching { jpegEncoder.close() }
        if (glInitialized) {
            runCatching { fbo.destroy() }
            runCatching { glContext.destroy() }
        }
    }
}
