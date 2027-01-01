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

package org.deltacv.visiongraph.plugin.remoteui.skiko

import org.deltacv.eocvsim.plugin.api.SkikoCanvasHandle
import org.deltacv.eocvsim.plugin.api.SkikoCanvasRenderer
import org.deltacv.eocvsim.plugin.api.SkikoCursor
import org.deltacv.visiongraph.remoteui.RemoteFileFilterDto
import org.deltacv.visiongraph.remoteui.RemoteUiFrontend
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.jetbrains.skia.Canvas
import org.slf4j.LoggerFactory
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * [SkikoCanvasRenderer] + [RemoteUiFrontend] adapter that renders VisionGraph's
 * `ImDrawData` directly onto a host-provided Skiko [Canvas] inside a Swing tab.
 */
class VisionGraphSkikoCanvasRenderer(
    private val onDetachCallback: () -> Unit = {}
) : SkikoCanvasRenderer, RemoteUiFrontend {

    override val prefersRawPrevizPixels: Boolean = true

    private val logger = LoggerFactory.getLogger(VisionGraphSkikoCanvasRenderer::class.java)
    private val bytePool = SyncByteArrayPool(tierCapacity = 8)
    private val textureStore = SkiaTextureStore(bytePool)
    private val renderer = SkiaDrawDataRenderer(textureStore, bytePool)

    @Volatile
    private var handle: SkikoCanvasHandle? = null

    @Volatile
    private var inputSink: ((RemoteUiMessage) -> Unit)? = null

    @Volatile
    private var lastWidth: Int = 0

    @Volatile
    private var lastHeight: Int = 0

    @Volatile
    private var lastDpi: Float = 1f

    @Volatile
    private var helloSent: Boolean = false

    @Volatile
    private var lastResizeSyncMs: Long = 0L

    override fun onAttach(handle: SkikoCanvasHandle) {
        this.handle = handle
        sendHelloIfReady()
    }

    override fun onRender(canvas: Canvas, width: Int, height: Int, dpi: Float) {
        val renderedFrameId = renderer.render(canvas, width.coerceAtLeast(1), height.coerceAtLeast(1))
        if (renderedFrameId > 0L) {
            inputSink?.invoke(RemoteUiMessage.FrameAck(renderedFrameId))

            val dispW = kotlin.math.round(renderer.lastDisplaySizeX).toInt()
            val dispH = kotlin.math.round(renderer.lastDisplaySizeY).toInt()
            if (lastWidth > 0 && lastHeight > 0 && dispW > 0 && dispH > 0 && (dispW != lastWidth || dispH != lastHeight)) {
                val now = System.currentTimeMillis()
                if (now - lastResizeSyncMs >= 200L) {
                    lastResizeSyncMs = now
                    logger.debug("[SkikoRenderer] Display size mismatch (frame=${dispW}x${dispH}, panel=${lastWidth}x${lastHeight}, dpi=${lastDpi}), resending Resize")
                    inputSink?.invoke(RemoteUiMessage.Resize(lastWidth, lastHeight, lastDpi))
                }
            }
        }
    }

    override fun onResize(width: Int, height: Int, dpi: Float) {
        lastWidth = width.coerceAtLeast(1)
        lastHeight = height.coerceAtLeast(1)
        lastDpi = dpi.coerceAtLeast(1f)
        logger.debug("[SkikoRenderer] onResize(${lastWidth}x${lastHeight}, dpi=${lastDpi}, helloSent=$helloSent, hasSink=${inputSink != null})")
        if (!helloSent) {
            sendHelloIfReady()
        } else {
            inputSink?.invoke(RemoteUiMessage.Resize(lastWidth, lastHeight, lastDpi))
        }
    }

    override fun onPointerMove(x: Float, y: Float) {
        inputSink?.invoke(RemoteUiMessage.MouseMove(x, y))
    }

    override fun onPointerButton(button: Int, pressed: Boolean, x: Float, y: Float) {
        inputSink?.invoke(RemoteUiMessage.MouseMove(x, y))
        inputSink?.invoke(RemoteUiMessage.MouseButton(button, down = pressed))
    }

    override fun onWheel(deltaX: Float, deltaY: Float, x: Float, y: Float) {
        inputSink?.invoke(RemoteUiMessage.MouseWheel(deltaX, deltaY))
    }

    override fun onKey(keyCode: Int, pressed: Boolean, modifiers: Int) {
        val ctrl = (modifiers and InputEvent.CTRL_DOWN_MASK) != 0
        val shift = (modifiers and InputEvent.SHIFT_DOWN_MASK) != 0
        val alt = (modifiers and InputEvent.ALT_DOWN_MASK) != 0
        val meta = (modifiers and InputEvent.META_DOWN_MASK) != 0

        if (pressed && (ctrl || meta) && keyCode == KeyEvent.VK_V) {
            runCatching {
                val clip = Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
                if (clip != null) {
                    inputSink?.invoke(RemoteUiMessage.ClipboardPaste(clip))
                }
            }
        }

        val fakeEvent = KeyEvent(
            javax.swing.JLabel(),
            if (pressed) KeyEvent.KEY_PRESSED else KeyEvent.KEY_RELEASED,
            System.currentTimeMillis(),
            modifiers,
            keyCode,
            KeyEvent.CHAR_UNDEFINED
        )
        val code = awtKeyToDomCode(fakeEvent) ?: return
        inputSink?.invoke(
            RemoteUiMessage.Key(
                code = code,
                down = pressed,
                repeat = false,
                ctrl = ctrl,
                shift = shift,
                alt = alt,
                meta = meta
            )
        )
    }

    override fun onTextInput(text: String) {
        for (ch in text) {
            if (!Character.isISOControl(ch)) {
                inputSink?.invoke(RemoteUiMessage.CharInput(ch.code))
            }
        }
    }

    override fun onFocusChanged(focused: Boolean) {
        inputSink?.invoke(RemoteUiMessage.Focus(focused))
    }

    override fun onDetach() {
        handle = null
        textureStore.disposeAll()
        onDetachCallback()
    }

    override fun bindInputSink(sink: (RemoteUiMessage) -> Unit) {
        inputSink = sink
        sendHelloIfReady()
    }

    override fun onClientConnected() {
        helloSent = false
        sendHelloIfReady()
    }

    override fun onDrawData(packet: ByteBuffer) {
        val len = packet.remaining()
        if (len <= 0) return
        val copy = bytePool.borrow(len)
        packet.slice().get(copy, 0, len)
        renderer.submitFrame(copy, len)
        handle?.requestRepaint()
    }

    override fun onTexturePacket(packet: ByteBuffer) {
        val len = packet.remaining()
        if (len <= 0) return
        val copy = bytePool.borrow(len)
        packet.slice().get(copy, 0, len)
        textureStore.enqueuePacket(copy, len)
        handle?.requestRepaint()
    }

    override fun updatePrevizRaw(textureId: Long, width: Int, height: Int, rgbBytes: ByteArray) {
        textureStore.enqueueDirectRgb(textureId, width, height, rgbBytes)
        handle?.requestRepaint()
    }

    override fun onControlMessage(message: RemoteUiMessage) {
        when (message) {
            is RemoteUiMessage.Cursor -> handle?.setCursor(mapCursor(message.shape))
            is RemoteUiMessage.ClipboardSet -> {
                SwingUtilities.invokeLater {
                    runCatching {
                        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(message.text), null)
                    }
                }
            }
            is RemoteUiMessage.SaveFile -> handleSaveFile(message)
            is RemoteUiMessage.OpenFileRequest -> handleOpenFileRequest(message)
            is RemoteUiMessage.CloseRequest -> handle?.close()
            else -> {}
        }
    }

    private fun sendHelloIfReady() {
        val sink = inputSink ?: return
        if (lastWidth <= 0 || lastHeight <= 0) return
        helloSent = true
        logger.debug("[SkikoRenderer] Sending Hello(${lastWidth}x${lastHeight}, dpi=${lastDpi})")
        sink.invoke(
            RemoteUiMessage.Hello(
                protocolVersion = 1,
                width = lastWidth,
                height = lastHeight,
                dpr = lastDpi,
                preferredRenderMode = "skiko"
            )
        )
    }

    private fun mapCursor(shape: String): SkikoCursor = when (shape) {
        "text" -> SkikoCursor.TEXT
        "ns-resize" -> SkikoCursor.RESIZE_NS
        "ew-resize" -> SkikoCursor.RESIZE_EW
        "nesw-resize" -> SkikoCursor.RESIZE_NESW
        "nwse-resize" -> SkikoCursor.RESIZE_NWSE
        "pointer" -> SkikoCursor.HAND
        else -> SkikoCursor.DEFAULT
    }

    private fun handleSaveFile(msg: RemoteUiMessage.SaveFile) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser()
            chooser.selectedFile = File(msg.defaultName)
            applyFilters(chooser, msg.filters)
            val result = chooser.showSaveDialog(null)
            if (result == JFileChooser.APPROVE_OPTION && msg.dataBase64 != null) {
                val bytes = Base64.getDecoder().decode(msg.dataBase64)
                chooser.selectedFile.writeBytes(bytes)
                inputSink?.invoke(RemoteUiMessage.SaveFileResult(msg.requestId, "OK"))
            } else {
                inputSink?.invoke(RemoteUiMessage.SaveFileResult(msg.requestId, "CANCELLED"))
            }
        }
    }

    private fun handleOpenFileRequest(msg: RemoteUiMessage.OpenFileRequest) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser()
            applyFilters(chooser, msg.filters)
            val result = chooser.showOpenDialog(null)
            if (result == JFileChooser.APPROVE_OPTION) {
                val file = chooser.selectedFile
                val b64 = Base64.getEncoder().encodeToString(file.readBytes())
                inputSink?.invoke(
                    RemoteUiMessage.OpenFileResponse(
                        requestId = msg.requestId,
                        status = "OK",
                        fileName = file.name,
                        dataBase64 = b64
                    )
                )
            } else {
                inputSink?.invoke(
                    RemoteUiMessage.OpenFileResponse(
                        requestId = msg.requestId,
                        status = "CANCELLED"
                    )
                )
            }
        }
    }

    private fun applyFilters(chooser: JFileChooser, filters: List<RemoteFileFilterDto>) {
        if (filters.isEmpty()) return
        for (f in filters) {
            val exts = f.extensions.map { it.trimStart('.') }.filter { it.isNotEmpty() }.toTypedArray()
            if (exts.isNotEmpty()) {
                chooser.addChoosableFileFilter(FileNameExtensionFilter(f.name, *exts))
            }
        }
    }
}
