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

package org.deltacv.visiongraph.platform.browser

import imgui.ImGui
import imgui.flag.ImGuiConfigFlags
import org.deltacv.visiongraph.VisionGraph
import org.deltacv.visiongraph.editor.modal.IntroModalWindow
import org.deltacv.visiongraph.engine.bridge.PaperVisionEngineBridge
import org.deltacv.visiongraph.platform.browser.input.BrowserInputInjector
import org.deltacv.visiongraph.platform.browser.net.BrowserHttpServer
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import org.deltacv.visiongraph.platform.browser.render.BrowserRenderBackend
import org.deltacv.visiongraph.platform.browser.render.JpegStreamBackend
import org.deltacv.visiongraph.platform.browser.webgl.WebGlDrawDataBackend
import org.deltacv.visiongraph.platform.platformSetup
import org.deltacv.visiongraph.util.ElapsedTime
import org.deltacv.visiongraph.util.loggerForThis
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class BrowserVisionGraphApp(
    private val host: String = "127.0.0.1",
    private val httpPort: Int = 8080,
    private val wsPort: Int = 8081,
    private val token: String? = null,
    private val targetFps: Int = 60,
    private val maxDpr: Float = 2.0f,
    private val renderMode: String = "auto",
    private val showWelcomeWindow: Boolean = true,
    private val bridge: PaperVisionEngineBridge? = null
) {
    companion object {
        private const val MIN_FRAME_INTERVAL_NS = 1_500_000L
    }

    private val logger by loggerForThis()
    private val running = AtomicBoolean(false)

    val browserWindow = BrowserWindow(1280, 720)

    private lateinit var httpServer: BrowserHttpServer
    private lateinit var wsServer: BrowserWebSocketServer
    private lateinit var renderBackend: BrowserRenderBackend
    private lateinit var visionGraph: VisionGraph
    private lateinit var inputInjector: BrowserInputInjector

    private var imGuiContextCreated = false
    private var visionGraphInitialized = false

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

    private fun createRenderBackend(): BrowserRenderBackend {
        return when (renderMode.lowercase()) {
            "jpeg" -> JpegStreamBackend(wsServer)
            "webgl", "auto" -> WebGlDrawDataBackend(wsServer)
            else -> {
                logger.warn("Unknown renderMode '{}', defaulting to webgl", renderMode)
                WebGlDrawDataBackend(wsServer)
            }
        }
    }

    fun run() {
        if (!running.compareAndSet(false, true)) return

        httpServer = BrowserHttpServer(
            host = host,
            port = httpPort,
            wsPort = wsPort,
            token = token
        ) { requestId, fileName, bytes ->
            visionGraph.onUpdate.once {
                browserWindow.completeOpenFile(requestId, fileName, bytes)
            }
        }

        wsServer = BrowserWebSocketServer(
            host = host,
            port = wsPort,
            targetFps = targetFps,
            maxInFlightFrames = 2,
            token = token,
            httpServer = httpServer
        )
        wsServer.onInputWakeup = ::signalWakeup
        browserWindow.transport = wsServer

        renderBackend = createRenderBackend()
        wsServer.activeRenderMode = renderBackend.modeName

        val configManager = BrowserPlatformConfigManager { configJson ->
            wsServer.sendConfig(configJson)
        }

        val setup = platformSetup("Browser-${renderBackend.modeName}") {
            window = browserWindow
            textureFactory = renderBackend.textureFactory
            keys = BrowserKeys
            config = configManager
            showWelcomeWindow = this@BrowserVisionGraphApp.showWelcomeWindow
            engineBridge = bridge
        }
        visionGraph = VisionGraph(setup)

        httpServer.start()
        wsServer.start()

        try {
            renderBackend.initContext()

            ImGui.createContext()
            imGuiContextCreated = true
            val io = ImGui.getIO()
            io.addConfigFlags(ImGuiConfigFlags.NavEnableKeyboard)
            io.setDisplaySize(1280f, 720f)
            io.setDisplayFramebufferScale(1f, 1f)

            visionGraph.init()
            visionGraphInitialized = true

            renderBackend.initAfterVisionGraph(visionGraph)
            visionGraph.firstProcess()

            inputInjector = BrowserInputInjector(
                window = browserWindow,
                keyManager = visionGraph.keyManager,
                wsServer = wsServer,
                maxDpr = maxDpr,
                onClientHello = { hello ->
                    renderBackend.onClientHello(wsServer)
                    if (configManager.applyRemoteConfig(hello.configJson)) {
                        val cfg = configManager.data
                        visionGraph.changeLanguage(cfg.lang)
                        visionGraph.windows.filterIsInstance<IntroModalWindow>().forEach {
                            it.choosingLanguage = cfg.shouldAskForLang
                        }
                        wsServer.forceNextFrame = true
                    }
                }
            ) { pixelW, pixelH, _, _, _ ->
                renderBackend.onResize(pixelW, pixelH)
                wsServer.forceNextFrame = true
            }

            renderLoop()
        } catch (t: Throwable) {
            logger.error("BrowserVisionGraphApp failed", t)
            throw t
        } finally {
            shutdown()
        }
    }

    private fun renderLoop() {
        val frameDurationNs = (1_000_000_000L / targetFps.coerceIn(1, 120))
        val idleTimer = ElapsedTime()
        val forceResendTimer = ElapsedTime()

        var pendingIdleRefinement = false
        var lastTickNs = System.nanoTime()

        logger.info(
            "VisionGraph browser mode ready at http://{}:{} (renderMode={})",
            host, httpPort, renderBackend.modeName
        )

        while (running.get() && !browserWindow.shouldClose) {
            val frameStartNs = System.nanoTime()
            val dtSec = ((frameStartNs - lastTickNs).coerceAtLeast(1L)) / 1_000_000_000f
            lastTickNs = frameStartNs

            inputInjector.drainAndApply()
            if (inputInjector.hadInteractionThisFrame) {
                idleTimer.reset()
                pendingIdleRefinement = true
            }

            ImGui.getIO().setDeltaTime(dtSec.coerceIn(1f / 240f, 0.1f))

            renderBackend.beginImGuiFrame()
            visionGraph.process()

            val refined = renderBackend.endImGuiFrameAndStream(
                wsServer = wsServer,
                idleTimer = idleTimer,
                forceResendTimer = forceResendTimer,
                pendingIdleRefinement = pendingIdleRefinement
            )
            if (refined) {
                pendingIdleRefinement = false
            }

            if (wsServer.hasActiveClient) {
                inputInjector.syncCursorIfChanged()
            }

            val elapsedNs = System.nanoTime() - frameStartNs
            val remainingNs = frameDurationNs - elapsedNs
            if (remainingNs > 500_000L) {
                waitForNextFrameOrInput(elapsedNs, remainingNs)
            }
        }
    }

    private fun waitForNextFrameOrInput(elapsedNs: Long, remainingNs: Long) {
        val minRemaining = (MIN_FRAME_INTERVAL_NS - elapsedNs).coerceAtLeast(0L)
        if (minRemaining > 0L) {
            Thread.sleep(minRemaining / 1_000_000L, (minRemaining % 1_000_000L).toInt())
        }
        val waitNs = remainingNs - minRemaining
        if (waitNs <= 0L) return

        wakeupLock.withLock {
            if (!wakeupSignaled && running.get() && !browserWindow.shouldClose) {
                wakeupCondition.await(waitNs, TimeUnit.NANOSECONDS)
            }
            wakeupSignaled = false
        }
    }

    fun stop() {
        running.set(false)
        signalWakeup()
    }

    private fun shutdown() {
        logger.info("Shutting down BrowserVisionGraphApp")
        if (visionGraphInitialized) runCatching { visionGraph.destroy() }
        if (::renderBackend.isInitialized) runCatching { renderBackend.destroy() }
        if (imGuiContextCreated) runCatching { ImGui.destroyContext() }
        if (::wsServer.isInitialized) runCatching { wsServer.stop(1000) }
        if (::httpServer.isInitialized) runCatching { httpServer.stop() }
    }
}
