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

import org.deltacv.visiongraph.remoteui.RemoteFileFilterDto
import org.deltacv.visiongraph.remoteui.RemoteUiFrontend
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.jetbrains.skia.Canvas
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.event.MouseWheelEvent
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFileChooser
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * Embedded Swing [JPanel] backed by Skiko's [SkiaLayer] that renders `ImDrawData`
 * directly using hardware-accelerated Skia (`canvas.drawVertices`) and supports
 * zero-JPEG in-memory previz texture updates.
 */
class SkikoDrawDataPanel(
    private val onTitleChanged: (String) -> Unit = {},
    private val onCloseRequested: () -> Unit = {}
) : JPanel(BorderLayout()), RemoteUiFrontend {

    override val prefersRawPrevizPixels: Boolean = true

    private val bytePool = SyncByteArrayPool(tierCapacity = 8)
    private val skiaLayer = SkiaLayer()
    private val textureStore = SkiaTextureStore(bytePool)
    private val renderer = SkiaDrawDataRenderer(textureStore, bytePool)

    @Volatile
    private var inputSink: ((RemoteUiMessage) -> Unit)? = null

    private val redrawScheduled = AtomicBoolean(false)

    private fun requestRedraw() {
        if (redrawScheduled.compareAndSet(false, true)) {
            SwingUtilities.invokeLater {
                redrawScheduled.set(false)
                skiaLayer.needRedraw()
            }
        }
    }

    init {
        val darkBg = java.awt.Color(0x14, 0x14, 0x17)
        background = darkBg
        border = null
        isOpaque = true
        isFocusable = true
        focusTraversalKeysEnabled = false

        skiaLayer.background = darkBg
        skiaLayer.isOpaque = true
        skiaLayer.isFocusable = true
        skiaLayer.focusTraversalKeysEnabled = false
        skiaLayer.renderDelegate = object : SkikoRenderDelegate {
            override fun onRender(canvas: Canvas, width: Int, height: Int, nanoTime: Long) {
                val renderedFrameId = renderer.render(canvas, width, height)
                if (renderedFrameId > 0L) {
                    inputSink?.invoke(RemoteUiMessage.FrameAck(renderedFrameId))
                }
            }
        }

        add(skiaLayer, BorderLayout.CENTER)
        installInputListeners()
    }

    override fun bindInputSink(sink: (RemoteUiMessage) -> Unit) {
        inputSink = sink
        sendHello()
    }

    override fun onClientConnected() {
        sendHello()
    }

    override fun onDrawData(packet: ByteBuffer) {
        val len = packet.remaining()
        if (len <= 0) return
        val copy = bytePool.borrow(len)
        packet.slice().get(copy, 0, len)
        renderer.submitFrame(copy, len)
        requestRedraw()
    }

    override fun onTexturePacket(packet: ByteBuffer) {
        val len = packet.remaining()
        if (len <= 0) return
        val copy = bytePool.borrow(len)
        packet.slice().get(copy, 0, len)
        textureStore.enqueuePacket(copy, len)
        requestRedraw()
    }

    override fun updatePrevizRaw(textureId: Long, width: Int, height: Int, rgbBytes: ByteArray) {
        textureStore.enqueueDirectRgb(textureId, width, height, rgbBytes)
        requestRedraw()
    }

    override fun onControlMessage(message: RemoteUiMessage) {
        when (message) {
            is RemoteUiMessage.Cursor -> {
                val awtCursor = mapCursor(message.shape)
                SwingUtilities.invokeLater { skiaLayer.cursor = awtCursor }
            }
            is RemoteUiMessage.WindowTitle -> {
                SwingUtilities.invokeLater { onTitleChanged(message.title) }
            }
            is RemoteUiMessage.ClipboardSet -> {
                SwingUtilities.invokeLater {
                    runCatching {
                        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(message.text), null)
                    }
                }
            }
            is RemoteUiMessage.SaveFile -> handleSaveFile(message)
            is RemoteUiMessage.OpenFileRequest -> handleOpenFileRequest(message)
            is RemoteUiMessage.CloseRequest -> {
                SwingUtilities.invokeLater { onCloseRequested() }
            }
            else -> {}
        }
    }

    fun sendHello() {
        val w = skiaLayer.width.coerceAtLeast(1)
        val h = skiaLayer.height.coerceAtLeast(1)
        val dpr = skiaLayer.contentScale.coerceAtLeast(1f)
        inputSink?.invoke(
            RemoteUiMessage.Hello(
                protocolVersion = 1,
                width = w,
                height = h,
                dpr = dpr,
                preferredRenderMode = "skiko"
            )
        )
    }

    fun dispose() {
        textureStore.disposeAll()
        skiaLayer.dispose()
    }

    private fun handleSaveFile(msg: RemoteUiMessage.SaveFile) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser()
            chooser.selectedFile = File(msg.defaultName)
            applyFilters(chooser, msg.filters)
            val result = chooser.showSaveDialog(this)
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
            val result = chooser.showOpenDialog(this)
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
        for (filter in filters) {
            if (filter.extensions.isNotEmpty()) {
                chooser.addChoosableFileFilter(
                    FileNameExtensionFilter(filter.name, *filter.extensions.toTypedArray())
                )
            }
        }
    }

    private fun installInputListeners() {
        skiaLayer.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                inputSink?.invoke(
                    RemoteUiMessage.Resize(
                        width = skiaLayer.width.coerceAtLeast(1),
                        height = skiaLayer.height.coerceAtLeast(1),
                        dpr = skiaLayer.contentScale.coerceAtLeast(1f)
                    )
                )
            }
        })

        skiaLayer.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                skiaLayer.requestFocusInWindow()
                val btn = mapMouseButton(e.button)
                if (btn >= 0) inputSink?.invoke(RemoteUiMessage.MouseButton(btn, down = true))
            }

            override fun mouseReleased(e: MouseEvent) {
                val btn = mapMouseButton(e.button)
                if (btn >= 0) inputSink?.invoke(RemoteUiMessage.MouseButton(btn, down = false))
            }
        })

        skiaLayer.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                inputSink?.invoke(RemoteUiMessage.MouseMove(e.x.toFloat(), e.y.toFloat()))
            }

            override fun mouseDragged(e: MouseEvent) {
                inputSink?.invoke(RemoteUiMessage.MouseMove(e.x.toFloat(), e.y.toFloat()))
            }
        })

        skiaLayer.addMouseWheelListener { e: MouseWheelEvent ->
            val dy = (-e.preciseWheelRotation).toFloat()
            inputSink?.invoke(RemoteUiMessage.MouseWheel(0f, dy))
        }

        skiaLayer.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) {
                inputSink?.invoke(RemoteUiMessage.Focus(true))
            }

            override fun focusLost(e: FocusEvent) {
                inputSink?.invoke(RemoteUiMessage.Focus(false))
            }
        })

        skiaLayer.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val isPaste = (e.isControlDown || e.isMetaDown) && e.keyCode == KeyEvent.VK_V
                if (isPaste) {
                    runCatching {
                        val clip = Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
                        if (clip != null) {
                            inputSink?.invoke(RemoteUiMessage.ClipboardPaste(clip))
                        }
                    }
                }
                val code = awtKeyToDomCode(e) ?: return
                inputSink?.invoke(
                    RemoteUiMessage.Key(
                        code = code,
                        down = true,
                        repeat = false,
                        ctrl = e.isControlDown,
                        shift = e.isShiftDown,
                        alt = e.isAltDown,
                        meta = e.isMetaDown
                    )
                )
            }

            override fun keyReleased(e: KeyEvent) {
                val code = awtKeyToDomCode(e) ?: return
                inputSink?.invoke(
                    RemoteUiMessage.Key(
                        code = code,
                        down = false,
                        repeat = false,
                        ctrl = e.isControlDown,
                        shift = e.isShiftDown,
                        alt = e.isAltDown,
                        meta = e.isMetaDown
                    )
                )
            }

            override fun keyTyped(e: KeyEvent) {
                val ch = e.keyChar
                if (ch != KeyEvent.CHAR_UNDEFINED && !Character.isISOControl(ch) && !e.isControlDown && !e.isMetaDown) {
                    inputSink?.invoke(RemoteUiMessage.CharInput(ch.code))
                }
            }
        })
    }

    private fun mapMouseButton(awtButton: Int): Int = when (awtButton) {
        MouseEvent.BUTTON1 -> 0
        MouseEvent.BUTTON3 -> 1
        MouseEvent.BUTTON2 -> 2
        else -> -1
    }

    private fun mapCursor(shape: String): Cursor = when (shape) {
        "text" -> Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
        "move" -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
        "ns-resize" -> Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
        "ew-resize" -> Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)
        "nesw-resize" -> Cursor.getPredefinedCursor(Cursor.NE_RESIZE_CURSOR)
        "nwse-resize" -> Cursor.getPredefinedCursor(Cursor.NW_RESIZE_CURSOR)
        "pointer" -> Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        else -> Cursor.getDefaultCursor()
    }
}
