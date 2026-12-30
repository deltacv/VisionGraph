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

package org.deltacv.visiongraph.platform.browser.input

import imgui.ImGui
import imgui.flag.ImGuiKey
import imgui.flag.ImGuiMouseCursor
import org.deltacv.visiongraph.io.KeyAction
import org.deltacv.visiongraph.io.KeyManager
import org.deltacv.visiongraph.platform.browser.BrowserKeys
import org.deltacv.visiongraph.platform.browser.BrowserWindow
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import java.util.Base64
import kotlin.math.roundToInt

class BrowserInputInjector(
    private val window: BrowserWindow,
    private val keyManager: KeyManager,
    private val pollMessage: () -> RemoteUiMessage?,
    private val sendControl: (RemoteUiMessage) -> Unit,
    private val maxDpr: Float = 2.0f,
    private val onClientHello: (RemoteUiMessage.Hello) -> Unit = {},
    private val onCloseRequest: () -> Unit = { window.close() },
    private val onResizeFramebuffer: (pixelWidth: Int, pixelHeight: Int, cssWidth: Int, cssHeight: Int, dpr: Float) -> Unit = { _, _, _, _, _ -> }
) {
    constructor(
        window: BrowserWindow,
        keyManager: KeyManager,
        wsServer: BrowserWebSocketServer,
        maxDpr: Float = 2.0f,
        onClientHello: (RemoteUiMessage.Hello) -> Unit = {},
        onResizeFramebuffer: (pixelWidth: Int, pixelHeight: Int, cssWidth: Int, cssHeight: Int, dpr: Float) -> Unit = { _, _, _, _, _ -> }
    ) : this(
        window = window,
        keyManager = keyManager,
        pollMessage = { wsServer.incomingMessages.poll() },
        sendControl = { wsServer.sendJson(it) },
        maxDpr = maxDpr,
        onClientHello = onClientHello,
        onResizeFramebuffer = onResizeFramebuffer
    )
    private val activePlatformKeys = mutableSetOf<Int>()
    private val activeImGuiKeys = mutableSetOf<Int>()
    private val activeMouseButtons = mutableSetOf<Int>()

    private var lastCursorShape: String = "default"
    var hadInteractionThisFrame: Boolean = false
        private set

    fun drainAndApply() {
        hadInteractionThisFrame = false
        val io = ImGui.getIO()
        var pendingMouseMove: RemoteUiMessage.MouseMove? = null

        fun flushPendingMove() {
            pendingMouseMove?.let { move ->
                io.addMousePosEvent(move.x, move.y)
                hadInteractionThisFrame = true
                pendingMouseMove = null
            }
        }

        while (true) {
            val msg = pollMessage() ?: break
            if (msg is RemoteUiMessage.MouseMove) {
                pendingMouseMove = msg
                continue
            }

            flushPendingMove()
            when (msg) {
                is RemoteUiMessage.Hello -> {
                    applyResize(msg.width, msg.height, msg.dpr)
                    lastCursorShape = ""
                    sendControl(RemoteUiMessage.WindowTitle(window.title))
                    onClientHello(msg)
                    hadInteractionThisFrame = true
                }
                is RemoteUiMessage.Resize -> {
                    applyResize(msg.width, msg.height, msg.dpr)
                    hadInteractionThisFrame = true
                }
                is RemoteUiMessage.MouseButton -> {
                    if (msg.down) activeMouseButtons.add(msg.button) else activeMouseButtons.remove(msg.button)
                    io.addMouseButtonEvent(msg.button, msg.down)
                    hadInteractionThisFrame = true
                }
                is RemoteUiMessage.MouseWheel -> {
                    io.addMouseWheelEvent(msg.dx, msg.dy)
                    hadInteractionThisFrame = true
                }
                is RemoteUiMessage.Key -> {
                    applyKey(msg)
                    hadInteractionThisFrame = true
                }
                is RemoteUiMessage.CharInput -> {
                    if (msg.codePoint > 0) {
                        io.addInputCharacter(msg.codePoint)
                        hadInteractionThisFrame = true
                    }
                }
                is RemoteUiMessage.Focus -> {
                    window.focus = msg.focused
                    if (!msg.focused) {
                        releaseAllInputs()
                    }
                    hadInteractionThisFrame = true
                }
                is RemoteUiMessage.ClipboardPaste -> {
                    window.updateCachedClipboard(msg.text)
                    ImGui.setClipboardText(msg.text)
                    hadInteractionThisFrame = true
                }
                is RemoteUiMessage.OpenFileResponse -> {
                    val bytes = if (msg.status == "OK" && msg.dataBase64 != null) {
                        Base64.getDecoder().decode(msg.dataBase64)
                    } else null
                    window.completeOpenFile(msg.requestId, msg.fileName, bytes)
                }
                is RemoteUiMessage.CloseRequest -> {
                    onCloseRequest()
                }
                else -> {}
            }
        }

        flushPendingMove()
    }

    fun syncCursorIfChanged() {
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
            sendControl(RemoteUiMessage.Cursor(shape))
        }
    }

    private fun applyResize(rawCssWidth: Int, rawCssHeight: Int, rawDpr: Float) {
        val cssW = rawCssWidth.coerceAtLeast(1)
        val cssH = rawCssHeight.coerceAtLeast(1)
        val dpr = rawDpr.coerceIn(1.0f, maxDpr)
        val pixelW = (cssW * dpr).roundToInt().coerceAtLeast(1)
        val pixelH = (cssH * dpr).roundToInt().coerceAtLeast(1)

        window.updateSize(cssW, cssH)
        val io = ImGui.getIO()
        io.setDisplaySize(cssW.toFloat(), cssH.toFloat())
        io.setDisplayFramebufferScale(dpr, dpr)

        onResizeFramebuffer(pixelW, pixelH, cssW, cssH, dpr)
    }

    private fun applyKey(msg: RemoteUiMessage.Key) {
        val io = ImGui.getIO()
        io.setKeyCtrl(msg.ctrl)
        io.setKeyShift(msg.shift)
        io.setKeyAlt(msg.alt)
        io.setKeySuper(msg.meta)

        BrowserKeys.toImGuiKey(msg.code)?.let { imKey ->
            if (msg.down) activeImGuiKeys.add(imKey) else activeImGuiKeys.remove(imKey)
            io.addKeyEvent(imKey, msg.down)
        }

        BrowserKeys.toPlatformKey(msg.code)?.let { platKey ->
            val action = when {
                !msg.down -> {
                    activePlatformKeys.remove(platKey)
                    KeyAction.RELEASE
                }
                msg.repeat -> {
                    activePlatformKeys.add(platKey)
                    KeyAction.PRESSING
                }
                else -> {
                    activePlatformKeys.add(platKey)
                    KeyAction.PRESS
                }
            }
            keyManager.updateKey(platKey, action)
        }
    }

    private fun releaseAllInputs() {
        val io = ImGui.getIO()
        io.setKeyCtrl(false)
        io.setKeyShift(false)
        io.setKeyAlt(false)
        io.setKeySuper(false)

        for (imKey in activeImGuiKeys.toList()) {
            io.addKeyEvent(imKey, false)
        }
        activeImGuiKeys.clear()

        for (platKey in activePlatformKeys.toList()) {
            keyManager.updateKey(platKey, KeyAction.RELEASE)
        }
        activePlatformKeys.clear()

        for (btn in activeMouseButtons.toList()) {
            io.addMouseButtonEvent(btn, false)
        }
        activeMouseButtons.clear()
    }
}
