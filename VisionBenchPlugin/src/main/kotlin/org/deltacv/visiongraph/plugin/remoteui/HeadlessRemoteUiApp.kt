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
import imgui.ImVec2
import imgui.flag.ImGuiConfigFlags
import imgui.flag.ImGuiKey
import imgui.flag.ImGuiMouseCursor
import imgui.type.ImInt
import org.deltacv.visiongraph.VisionGraph
import org.deltacv.visiongraph.io.KeyAction
import org.deltacv.visiongraph.platform.ColorSpace
import org.deltacv.visiongraph.platform.PlatformFileChooserResult
import org.deltacv.visiongraph.platform.PlatformFileFilter
import org.deltacv.visiongraph.platform.PlatformKeys
import org.deltacv.visiongraph.platform.PlatformTexture
import org.deltacv.visiongraph.platform.PlatformTextureFactory
import org.deltacv.visiongraph.platform.PlatformWindow
import org.deltacv.visiongraph.platform.lwjgl.util.loadImageFromResource
import org.deltacv.visiongraph.platform.platformSetup
import org.deltacv.visiongraph.plugin.engine.EOCVSimIpcEngineBridge
import org.deltacv.visiongraph.remoteui.DrawDataSerializer
import org.deltacv.visiongraph.remoteui.RemoteFileFilterDto
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.deltacv.visiongraph.remoteui.TexturePacketStore
import org.deltacv.visiongraph.util.ElapsedTime
import org.deltacv.visiongraph.util.loggerForThis
import org.lwjgl.stb.STBImage.stbi_failure_reason
import org.lwjgl.stb.STBImage.stbi_image_free
import org.lwjgl.stb.STBImage.stbi_info_from_memory
import org.lwjgl.system.MemoryStack
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

/**
 * Headless CPU-only [VisionGraph] host for [VisionGraphIpcMain] that streams
 * `ImDrawData` and textures over [EOCVSimIpcEngineBridge] (`RemoteUiTransport`).
 */
class HeadlessRemoteUiApp(
    private val bridge: EOCVSimIpcEngineBridge,
    showWelcomeWindow: Boolean = false,
    private val targetFps: Int = 60,
    private val maxDpr: Float = 2.0f
) {
    companion object {
        private const val MIN_FRAME_INTERVAL_NS = 1_500_000L
        private const val FORCE_RESEND_SEC = 5.0
    }

    private val logger by loggerForThis()
    private val running = AtomicBoolean(false)

    private val wakeupLock = ReentrantLock()
    private val wakeupCondition = wakeupLock.newCondition()

    @Volatile
    private var wakeupSignaled = false

    @Volatile
    private var forceNextFrame = true

    val remoteWindow = RemoteUiWindow(bridge)

    private val textureStore = TexturePacketStore(
        prefixBytes = bridge.remoteUiPrefixBytes,
        writePrefix = bridge::writeRemoteUiPrefix,
        sendPacket = bridge::sendBinaryPacket
    )
    private val textureFactory = RemoteTextureFactory(textureStore)
    private val serializer = DrawDataSerializer(prefixBytes = bridge.remoteUiPrefixBytes)

    val visionGraph: VisionGraph = VisionGraph(
        platformSetup("RemoteUI-DrawData") {
            window = remoteWindow
            textureFactory = this@HeadlessRemoteUiApp.textureFactory
            keys = RemoteUiKeys
            this.showWelcomeWindow = showWelcomeWindow
            engineBridge = bridge
        }
    )

    private val activePlatformKeys = mutableSetOf<Int>()
    private val activeImGuiKeys = mutableSetOf<Int>()
    private val activeMouseButtons = mutableSetOf<Int>()
    private var lastCursorShape = ""
    private val boundPrevizTextures = HashMap<String, Long>()

    fun signalWakeup() {
        wakeupLock.withLock {
            wakeupSignaled = true
            wakeupCondition.signalAll()
        }
    }

    fun run() {
        if (!running.compareAndSet(false, true)) return

        bridge.onUiInputWakeup = ::signalWakeup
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

            val w = ImInt()
            val h = ImInt()
            val fonts = ImGui.getIO().fonts
            val pixels = fonts.getTexDataAsRGBA32(w, h)
            fonts.setTexID(TexturePacketStore.FONT_ATLAS_TEXTURE_ID)
            textureStore.registerFontAtlas(w.get(), h.get(), pixels)
            fonts.clearTexData()

            visionGraph.firstProcess()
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

            drainAndApplyInputs()
            ImGui.getIO().setDeltaTime(dtSec.coerceIn(1f / 240f, 0.1f))

            ImGui.newFrame()
            visionGraph.process()
            ImGui.render()

            if (bridge.hasActiveClient && bridge.canSendFrame()) {
                val force = forceNextFrame || forceResendTimer.seconds >= FORCE_RESEND_SEC
                val frame = serializer.serializeIfChanged(ImGui.getDrawData(), force)
                if (frame != null) {
                    forceNextFrame = false
                    forceResendTimer.reset()
                    bridge.sendDrawDataFrame(frame.buffer, frame.totalSize, frame.payloadSize)
                }
            }

            if (bridge.hasActiveClient) {
                syncPrevizTextureBindings()
                syncCursorIfChanged()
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
            if (!wakeupSignaled && running.get() && !remoteWindow.shouldClose) {
                wakeupCondition.await(waitNs, TimeUnit.NANOSECONDS)
            }
            wakeupSignaled = false
        }
    }

    private fun drainAndApplyInputs() {
        val io = ImGui.getIO()
        var pendingMove: RemoteUiMessage.MouseMove? = null

        fun flushMove() {
            pendingMove?.let {
                io.addMousePosEvent(it.x, it.y)
                pendingMove = null
            }
        }

        while (true) {
            val msg = bridge.pollControl() ?: break
            if (msg is RemoteUiMessage.MouseMove) {
                pendingMove = msg
                continue
            }
            flushMove()

            when (msg) {
                is RemoteUiMessage.Hello -> {
                    applyResize(msg.width, msg.height, msg.dpr)
                    lastCursorShape = ""
                    boundPrevizTextures.clear()
                    bridge.sendControl(RemoteUiMessage.WindowTitle(remoteWindow.title))
                    textureStore.replayAllTextures()
                    forceNextFrame = true
                }
                is RemoteUiMessage.Resize -> {
                    applyResize(msg.width, msg.height, msg.dpr)
                    forceNextFrame = true
                }
                is RemoteUiMessage.MouseButton -> {
                    if (msg.down) activeMouseButtons.add(msg.button) else activeMouseButtons.remove(msg.button)
                    io.addMouseButtonEvent(msg.button, msg.down)
                }
                is RemoteUiMessage.MouseWheel -> io.addMouseWheelEvent(msg.dx, msg.dy)
                is RemoteUiMessage.Key -> applyKey(msg)
                is RemoteUiMessage.CharInput -> if (msg.codePoint > 0) io.addInputCharacter(msg.codePoint)
                is RemoteUiMessage.Focus -> {
                    remoteWindow.focus = msg.focused
                    if (!msg.focused) releaseAllInputs()
                }
                is RemoteUiMessage.ClipboardPaste -> {
                    remoteWindow.updateCachedClipboard(msg.text)
                    ImGui.setClipboardText(msg.text)
                }
                is RemoteUiMessage.OpenFileResponse -> {
                    val bytes = if (msg.status == "OK" && msg.dataBase64 != null) {
                        Base64.getDecoder().decode(msg.dataBase64)
                    } else null
                    remoteWindow.completeOpenFile(msg.requestId, msg.fileName, bytes)
                }
                is RemoteUiMessage.CloseRequest -> {
                    remoteWindow.close()
                }
                else -> {}
            }
        }
        flushMove()
    }

    private fun applyResize(rawWidth: Int, rawHeight: Int, rawDpr: Float) {
        val cssW = rawWidth.coerceAtLeast(1)
        val cssH = rawHeight.coerceAtLeast(1)
        val dpr = rawDpr.coerceIn(1.0f, maxDpr)
        remoteWindow.updateSize(cssW, cssH)

        val io = ImGui.getIO()
        io.setDisplaySize(cssW.toFloat(), cssH.toFloat())
        io.setDisplayFramebufferScale(dpr, dpr)
    }

    private fun syncCursorIfChanged() {
        val shape = when (ImGui.getMouseCursor()) {
            ImGuiMouseCursor.TextInput -> "text"
            ImGuiMouseCursor.ResizeAll -> "move"
            ImGuiMouseCursor.ResizeNS -> "ns-resize"
            ImGuiMouseCursor.ResizeEW -> "ew-resize"
            ImGuiMouseCursor.ResizeNESW -> "nesw-resize"
            ImGuiMouseCursor.ResizeNWSE -> "nwse-resize"
            ImGuiMouseCursor.Hand -> "pointer"
            ImGuiMouseCursor.NotAllowed -> "not-allowed"
            else -> "default"
        }
        if (shape != lastCursorShape) {
            lastCursorShape = shape
            bridge.sendControl(RemoteUiMessage.Cursor(shape))
        }
    }

    private fun applyKey(msg: RemoteUiMessage.Key) {
        val io = ImGui.getIO()
        io.setKeyCtrl(msg.ctrl)
        io.setKeyShift(msg.shift)
        io.setKeyAlt(msg.alt)
        io.setKeySuper(msg.meta)

        val imGuiKey = RemoteUiKeys.domCodeToImGuiKey(msg.code)
        if (imGuiKey != ImGuiKey.None) {
            if (msg.down) activeImGuiKeys.add(imGuiKey) else activeImGuiKeys.remove(imGuiKey)
            io.addKeyEvent(imGuiKey, msg.down)
        }

        val platformKey = RemoteUiKeys.domCodeToPlatformKey(msg.code)
        if (platformKey != null) {
            val action = when {
                !msg.down -> KeyAction.RELEASE
                msg.repeat -> KeyAction.PRESSING
                else -> KeyAction.PRESS
            }
            if (msg.down) activePlatformKeys.add(platformKey) else activePlatformKeys.remove(platformKey)
            visionGraph.keyManager.updateKey(platformKey, action)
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
                bridge.sendControl(
                    RemoteUiMessage.BindPrevizTexture(
                        sessionName = sessionName,
                        streamId = streamId,
                        textureId = tex.textureId
                    )
                )
            }
        }
    }

    private fun releaseAllInputs() {
        val io = ImGui.getIO()
        for (btn in activeMouseButtons.toList()) io.addMouseButtonEvent(btn, false)
        activeMouseButtons.clear()
        for (k in activeImGuiKeys.toList()) io.addKeyEvent(k, false)
        activeImGuiKeys.clear()
        io.setKeyCtrl(false)
        io.setKeyShift(false)
        io.setKeyAlt(false)
        io.setKeySuper(false)
        for (pk in activePlatformKeys.toList()) visionGraph.keyManager.updateKey(pk, KeyAction.RELEASE)
        activePlatformKeys.clear()
    }
}

class RemoteUiWindow(
    private val bridge: EOCVSimIpcEngineBridge,
    initialWidth: Int = 1280,
    initialHeight: Int = 720
) : PlatformWindow {

    private var _title = "VisionGraph"
    override var title: String
        get() = _title
        set(value) {
            if (_title != value) {
                _title = value
                bridge.sendControl(RemoteUiMessage.WindowTitle(value))
            }
        }

    override var icon: String = ""

    private val _size = ImVec2(initialWidth.toFloat(), initialHeight.toFloat())
    override val size: ImVec2 get() = _size

    override var visible: Boolean = true
    override var maximized: Boolean = false
    override var focus: Boolean = true

    @Volatile
    private var cachedClipboardText: String? = null
    private var closeListener: (() -> Boolean)? = null
    private val pendingOpenFileCallbacks = ConcurrentHashMap<String, (String?, ByteArray?) -> Unit>()

    var shouldClose: Boolean = false
        private set

    fun updateSize(width: Int, height: Int) {
        _size.set(width.toFloat(), height.toFloat())
    }

    fun updateCachedClipboard(text: String) {
        cachedClipboardText = text
    }

    fun completeOpenFile(requestId: String, fileName: String?, content: ByteArray?) {
        pendingOpenFileCallbacks.remove(requestId)?.invoke(fileName, content)
    }

    override fun requestFocus() {
        focus = true
    }

    override fun close() {
        val allow = closeListener?.invoke() ?: true
        if (allow) {
            shouldClose = true
            bridge.sendControl(RemoteUiMessage.CloseRequest)
        }
    }

    override fun setCloseListener(listener: (() -> Boolean)?) {
        closeListener = listener
    }

    override fun saveFileDialog(
        content: ByteArray,
        defaultName: String,
        vararg platformFileFilter: PlatformFileFilter
    ): PlatformFileChooserResult {
        val requestId = UUID.randomUUID().toString()
        bridge.sendControl(
            RemoteUiMessage.SaveFile(
                requestId = requestId,
                defaultName = defaultName,
                filters = platformFileFilter.map { RemoteFileFilterDto(it.name, it.extensions) },
                dataBase64 = Base64.getEncoder().encodeToString(content)
            )
        )
        return PlatformFileChooserResult.OK
    }

    override fun openFileDialog(
        vararg platformFileFilter: PlatformFileFilter,
        onResult: (fileName: String?, content: ByteArray?) -> Unit
    ) {
        val requestId = UUID.randomUUID().toString()
        pendingOpenFileCallbacks[requestId] = onResult
        bridge.sendControl(
            RemoteUiMessage.OpenFileRequest(
                requestId = requestId,
                filters = platformFileFilter.map { RemoteFileFilterDto(it.name, it.extensions) },
                multiple = false
            )
        )
    }

    override fun setClipboardText(text: String) {
        cachedClipboardText = text
        bridge.sendControl(RemoteUiMessage.ClipboardSet(text))
    }

    override fun getClipboardText(): String? = cachedClipboardText
}

private class RemoteTextureFactory(
    private val store: TexturePacketStore
) : PlatformTextureFactory {

    override fun create(width: Int, height: Int, bytes: ByteArray, colorSpace: ColorSpace): PlatformTexture {
        val id = store.allocateTextureId()
        return RemoteTexture(id, width, height).apply { set(bytes, colorSpace) }
    }

    override fun create(width: Int, height: Int, bytes: ByteBuffer, colorSpace: ColorSpace): PlatformTexture {
        val id = store.allocateTextureId()
        return RemoteTexture(id, width, height).apply { set(bytes, colorSpace) }
    }

    override fun create(resource: String): PlatformTexture {
        val image = loadImageFromResource(resource)
        return try {
            create(image.width, image.height, image.buffer, ColorSpace.RGBA)
        } finally {
            stbi_image_free(image.buffer)
        }
    }

    override fun createFromJpegBytes(bytes: ByteBuffer): PlatformTexture {
        val len = bytes.remaining()
        val (w, h) = MemoryStack.stackPush().use { stack ->
            val buf = if (bytes.isDirect) bytes.slice() else stack.malloc(len).put(bytes.slice()).flip()
            val comp = stack.mallocInt(1)
            val wPtr = stack.mallocInt(1)
            val hPtr = stack.mallocInt(1)
            if (!stbi_info_from_memory(buf, wPtr, hPtr, comp)) {
                throw RuntimeException("Failed to inspect JPEG header: ${stbi_failure_reason()}")
            }
            wPtr.get(0) to hPtr.get(0)
        }
        val id = store.allocateTextureId()
        return RemoteTexture(id, w, h).apply { setJpeg(bytes) }
    }

    private inner class RemoteTexture(
        override val textureId: Long,
        override val width: Int,
        override val height: Int
    ) : PlatformTexture() {
        private val snapshot = store.createSnapshot(width * height * 4)
        private var deleted = false

        override fun set(bytes: ByteArray, colorSpace: ColorSpace) {
            if (deleted) return
            val channels = colorSpace.channels
            val expected = width * height * channels
            require(bytes.size >= expected) { "Buffer too small (expected >= $expected, got ${bytes.size})" }
            val swapRB = colorSpace == ColorSpace.BGR || colorSpace == ColorSpace.BGRA
            store.updateRaw(snapshot, textureId, width, height, channels, false, bytes, expected, swapRB)
        }

        override fun set(bytes: ByteBuffer, colorSpace: ColorSpace) {
            if (deleted) return
            val channels = colorSpace.channels
            val expected = width * height * channels
            require(bytes.remaining() == expected) { "Buffer size mismatch (expected $expected, got ${bytes.remaining()})" }
            val swapRB = colorSpace == ColorSpace.BGR || colorSpace == ColorSpace.BGRA
            store.updateRaw(snapshot, textureId, width, height, channels, false, bytes, expected, swapRB)
        }

        override fun setJpeg(bytes: ByteArray) = setJpeg(bytes, bytes.size)

        override fun setJpeg(bytes: ByteArray, size: Int) {
            if (deleted) return
            store.updateJpeg(snapshot, textureId, width, height, false, bytes, size.coerceIn(0, bytes.size))
        }

        override fun setJpeg(bytes: ByteBuffer) {
            if (deleted) return
            store.updateJpeg(snapshot, textureId, width, height, false, bytes)
        }

        override fun delete() {
            if (deleted) return
            deleted = true
            store.delete(textureId)
        }
    }
}

object RemoteUiKeys : PlatformKeys {
    override val ArrowUp = 1001
    override val ArrowDown = 1002
    override val ArrowLeft = 1003
    override val ArrowRight = 1004

    override val Escape = 1005
    override val Spacebar = 1006
    override val Delete = 1007

    override val LeftShift = 1008
    override val RightShift = 1009

    override val LeftControl = 1010
    override val RightControl = 1011

    override val LeftSuper = 1012
    override val RightSuper = 1013

    override val NativeLeftSuper = LeftControl
    override val NativeRightSuper = RightControl

    override val Y = 1014
    override val Z = 1015
    override val X = 1016
    override val C = 1017
    override val V = 1018

    fun domCodeToPlatformKey(code: String): Int? = when (code) {
        "ArrowUp" -> ArrowUp
        "ArrowDown" -> ArrowDown
        "ArrowLeft" -> ArrowLeft
        "ArrowRight" -> ArrowRight
        "Escape" -> Escape
        "Space" -> Spacebar
        "Delete", "Backspace" -> Delete
        "ShiftLeft" -> LeftShift
        "ShiftRight" -> RightShift
        "ControlLeft" -> LeftControl
        "ControlRight" -> RightControl
        "MetaLeft", "OSLeft" -> LeftSuper
        "MetaRight", "OSRight" -> RightSuper
        "KeyY" -> Y
        "KeyZ" -> Z
        "KeyX" -> X
        "KeyC" -> C
        "KeyV" -> V
        else -> null
    }

    fun domCodeToImGuiKey(code: String): Int = when (code) {
        "Tab" -> ImGuiKey.Tab
        "ArrowLeft" -> ImGuiKey.LeftArrow
        "ArrowRight" -> ImGuiKey.RightArrow
        "ArrowUp" -> ImGuiKey.UpArrow
        "ArrowDown" -> ImGuiKey.DownArrow
        "PageUp" -> ImGuiKey.PageUp
        "PageDown" -> ImGuiKey.PageDown
        "Home" -> ImGuiKey.Home
        "End" -> ImGuiKey.End
        "Insert" -> ImGuiKey.Insert
        "Delete" -> ImGuiKey.Delete
        "Backspace" -> ImGuiKey.Backspace
        "Space" -> ImGuiKey.Space
        "Enter", "NumpadEnter" -> ImGuiKey.Enter
        "Escape" -> ImGuiKey.Escape
        "ControlLeft" -> ImGuiKey.LeftCtrl
        "ControlRight" -> ImGuiKey.RightCtrl
        "ShiftLeft" -> ImGuiKey.LeftShift
        "ShiftRight" -> ImGuiKey.RightShift
        "AltLeft" -> ImGuiKey.LeftAlt
        "AltRight" -> ImGuiKey.RightAlt
        "MetaLeft", "OSLeft" -> ImGuiKey.LeftSuper
        "MetaRight", "OSRight" -> ImGuiKey.RightSuper
        "KeyA" -> ImGuiKey.A
        "KeyB" -> ImGuiKey.B
        "KeyC" -> ImGuiKey.C
        "KeyD" -> ImGuiKey.D
        "KeyE" -> ImGuiKey.E
        "KeyF" -> ImGuiKey.F
        "KeyG" -> ImGuiKey.G
        "KeyH" -> ImGuiKey.H
        "KeyI" -> ImGuiKey.I
        "KeyJ" -> ImGuiKey.J
        "KeyK" -> ImGuiKey.K
        "KeyL" -> ImGuiKey.L
        "KeyM" -> ImGuiKey.M
        "KeyN" -> ImGuiKey.N
        "KeyO" -> ImGuiKey.O
        "KeyP" -> ImGuiKey.P
        "KeyQ" -> ImGuiKey.Q
        "KeyR" -> ImGuiKey.R
        "KeyS" -> ImGuiKey.S
        "KeyT" -> ImGuiKey.T
        "KeyU" -> ImGuiKey.U
        "KeyV" -> ImGuiKey.V
        "KeyW" -> ImGuiKey.W
        "KeyX" -> ImGuiKey.X
        "KeyY" -> ImGuiKey.Y
        "KeyZ" -> ImGuiKey.Z
        "Digit0" -> ImGuiKey._0
        "Digit1" -> ImGuiKey._1
        "Digit2" -> ImGuiKey._2
        "Digit3" -> ImGuiKey._3
        "Digit4" -> ImGuiKey._4
        "Digit5" -> ImGuiKey._5
        "Digit6" -> ImGuiKey._6
        "Digit7" -> ImGuiKey._7
        "Digit8" -> ImGuiKey._8
        "Digit9" -> ImGuiKey._9
        else -> ImGuiKey.None
    }
}
