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

import imgui.ImGui
import imgui.flag.ImGuiConfigFlags
import org.deltacv.visiongraph.VisionGraph
import org.deltacv.visiongraph.engine.ByteMessages
import org.deltacv.visiongraph.platform.PlatformFileFilter
import org.deltacv.visiongraph.platform.browser.BrowserKeys
import org.deltacv.visiongraph.platform.browser.BrowserWindow
import org.deltacv.visiongraph.platform.browser.input.BrowserInputInjector
import org.deltacv.visiongraph.platform.browser.render.RemoteUiFramePacer
import org.deltacv.visiongraph.platform.browser.render.buildAndRegisterImGuiFontAtlas
import org.deltacv.visiongraph.platform.browser.webgl.RemoteTextureFactory
import org.deltacv.visiongraph.platform.platformSetup
import org.deltacv.visiongraph.plugin.engine.EOCVSimIpcEngineBridge
import org.deltacv.visiongraph.remoteui.DrawDataSerializer
import org.deltacv.visiongraph.remoteui.REMOTE_UI_BYTE_TAG
import org.deltacv.visiongraph.remoteui.RemoteFileFilterDto
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.deltacv.visiongraph.remoteui.TexturePacketStore
import org.deltacv.visiongraph.util.ElapsedTime
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Headless CPU-only [VisionGraph] host for [VisionGraphIpcMain] that streams
 * `ImDrawData` and textures over [EOCVSimIpcEngineBridge] (`RemoteUiTransport`).
 *
 * Reuses [BrowserWindow], [BrowserKeys], [BrowserInputInjector], [RemoteTextureFactory],
 * [RemoteUiFramePacer], and [buildAndRegisterImGuiFontAtlas] from `:BrowserPlatform`.
 */
class HeadlessRemoteUiApp(
    private val bridge: EOCVSimIpcEngineBridge,
    showWelcomeWindow: Boolean = false,
    private val targetFps: Int = 60,
    private val maxDpr: Float = 2.0f
) {
    companion object {
        private const val FORCE_RESEND_SEC = 5.0
    }

    private val running = AtomicBoolean(false)
    private val framePacer = RemoteUiFramePacer()

    @Volatile
    private var forceNextFrame = true

    val remoteWindow = BrowserWindow(1280, 720)

    private val prefixBytes = ByteMessages.headerSize(REMOTE_UI_BYTE_TAG)
    private lateinit var uiTransport: RemoteUiClientTransport

    private val textureStore = TexturePacketStore(
        prefixBytes = prefixBytes,
        writePrefix = { dst, payloadSize ->
            ByteMessages.writeHeader(REMOTE_UI_BYTE_TAG, 0, payloadSize, ByteBuffer.wrap(dst))
        },
        sendPacket = { packet ->
            if (::uiTransport.isInitialized) {
                uiTransport.sendBinaryPacket(packet)
            }
        }
    )
    private val textureFactory = RemoteTextureFactory(textureStore)
    private val serializer = DrawDataSerializer(prefixBytes = prefixBytes)

    val visionGraph: VisionGraph = VisionGraph(
        platformSetup("RemoteUI-DrawData") {
            window = remoteWindow
            textureFactory = this@HeadlessRemoteUiApp.textureFactory
            keys = BrowserKeys
            this.showWelcomeWindow = showWelcomeWindow
            engineBridge = bridge
        }
    )

    init {
        remoteWindow.transport = object : BrowserWindow.Transport {
            override fun sendTitle(title: String) {
                uiTransport.sendControl(RemoteUiMessage.WindowTitle(title))
            }

            override fun sendClipboardSet(text: String) {
                uiTransport.sendControl(RemoteUiMessage.ClipboardSet(text))
            }

            override fun sendSaveFile(
                requestId: String,
                defaultName: String,
                filters: List<PlatformFileFilter>,
                content: ByteArray
            ) {
                uiTransport.sendControl(
                    RemoteUiMessage.SaveFile(
                        requestId = requestId,
                        defaultName = defaultName,
                        filters = filters.map { RemoteFileFilterDto(it.name, it.extensions) },
                        dataBase64 = Base64.getEncoder().encodeToString(content)
                    )
                )
            }

            override fun sendOpenFileRequest(requestId: String, filters: List<PlatformFileFilter>) {
                uiTransport.sendControl(
                    RemoteUiMessage.OpenFileRequest(
                        requestId = requestId,
                        filters = filters.map { RemoteFileFilterDto(it.name, it.extensions) },
                        multiple = false
                    )
                )
            }

            override fun sendCloseRequest() {
                uiTransport.sendControl(RemoteUiMessage.CloseRequest)
            }
        }
    }

    private lateinit var inputInjector: BrowserInputInjector
    private val boundPrevizTextures = HashMap<String, Long>()

    fun signalWakeup() = framePacer.signalWakeup()

    fun requestFrameNow() {
        forceNextFrame = true
        signalWakeup()
    }

    fun run() {
        if (!running.compareAndSet(false, true)) return

        var imGuiCreated = false
        var vgInitialized = false

        try {
            ImGui.createContext()
            imGuiCreated = true
            val io = ImGui.getIO()
            io.addConfigFlags(ImGuiConfigFlags.NavEnableKeyboard)
            io.setDisplaySize(1280f, 720f)
            io.setDisplayFramebufferScale(1f, 1f)

            visionGraph.init()
            vgInitialized = true
            uiTransport = RemoteUiClientTransport(visionGraph.engineClient, ::signalWakeup)

            buildAndRegisterImGuiFontAtlas(textureStore)
            visionGraph.firstProcess()

            inputInjector = BrowserInputInjector(
                window = remoteWindow,
                keyManager = visionGraph.keyManager,
                pollMessage = uiTransport::pollControl,
                sendControl = uiTransport::sendControl,
                maxDpr = maxDpr,
                onClientHello = {
                    boundPrevizTextures.clear()
                    textureStore.replayAllTextures()
                    forceNextFrame = true
                },
                onResizeFramebuffer = { _, _, _, _, _ ->
                    forceNextFrame = true
                }
            )

            renderLoop()
        } finally {
            running.set(false)
            if (vgInitialized) runCatching { visionGraph.destroy() }
            if (imGuiCreated) runCatching { ImGui.destroyContext() }
        }
    }

    fun stop() {
        running.set(false)
        signalWakeup()
    }

    private fun renderLoop() {
        val frameDurationNs = 1_000_000_000L / targetFps.coerceIn(1, 120)
        val forceResendTimer = ElapsedTime()
        var lastTickNs = System.nanoTime()

        while (running.get() && !remoteWindow.shouldClose) {
            val frameStartNs = System.nanoTime()
            val dtSec = ((frameStartNs - lastTickNs).coerceAtLeast(1L)) / 1_000_000_000f
            lastTickNs = frameStartNs

            inputInjector.drainAndApply()
            ImGui.getIO().setDeltaTime(dtSec.coerceIn(1f / 240f, 0.1f))

            ImGui.newFrame()
            visionGraph.process()
            ImGui.render()

            if (uiTransport.hasActiveClient && uiTransport.canSendFrame()) {
                val force = forceNextFrame || forceResendTimer.seconds >= FORCE_RESEND_SEC
                val frame = serializer.serializeIfChanged(ImGui.getDrawData(), force)
                if (frame != null) {
                    forceNextFrame = false
                    forceResendTimer.reset()
                    uiTransport.sendDrawDataFrame(frame.buffer, frame.totalSize, frame.payloadSize)
                }
            }

            if (uiTransport.hasActiveClient) {
                syncPrevizTextureBindings()
                inputInjector.syncCursorIfChanged()
            }

            val elapsedNs = System.nanoTime() - frameStartNs
            val remainingNs = frameDurationNs - elapsedNs
            if (remainingNs > 500_000L) {
                framePacer.waitForNextFrameOrInput(elapsedNs, remainingNs) {
                    running.get() && !remoteWindow.shouldClose
                }
            }
        }
    }

    private fun syncPrevizTextureBindings() {
        val manager = visionGraph.previzManager
        if (!manager.previzRunning) {
            if (boundPrevizTextures.isNotEmpty()) {
                boundPrevizTextures.clear()
            }
            return
        }

        val stream = manager.stream
        val sessionName = stream.sessionName
        if (!stream.isStarted || sessionName.isEmpty()) return

        for (display in visionGraph.streamDisplays.inmutable) {
            val streamId = display.id
            val tex = stream.textureQueue[streamId] ?: continue
            val key = "$sessionName:$streamId"
            if (boundPrevizTextures[key] != tex.textureId) {
                boundPrevizTextures[key] = tex.textureId
                uiTransport.sendControl(
                    RemoteUiMessage.BindPrevizTexture(
                        sessionName = sessionName,
                        streamId = streamId,
                        textureId = tex.textureId
                    )
                )
            }
        }
    }
}
