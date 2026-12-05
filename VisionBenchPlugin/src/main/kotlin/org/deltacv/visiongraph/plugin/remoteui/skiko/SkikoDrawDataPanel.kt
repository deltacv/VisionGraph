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

import org.deltacv.visiongraph.remoteui.BinaryFrameHeader
import org.deltacv.visiongraph.remoteui.RemoteUiFrontend
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Shader
import org.jetbrains.skia.VertexMode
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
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

    private fun applyFilters(chooser: JFileChooser, filters: List<org.deltacv.visiongraph.remoteui.RemoteFileFilterDto>) {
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

    private fun awtKeyToDomCode(e: KeyEvent): String? = when (e.keyCode) {
        KeyEvent.VK_TAB -> "Tab"
        KeyEvent.VK_LEFT -> "ArrowLeft"
        KeyEvent.VK_RIGHT -> "ArrowRight"
        KeyEvent.VK_UP -> "ArrowUp"
        KeyEvent.VK_DOWN -> "ArrowDown"
        KeyEvent.VK_PAGE_UP -> "PageUp"
        KeyEvent.VK_PAGE_DOWN -> "PageDown"
        KeyEvent.VK_HOME -> "Home"
        KeyEvent.VK_END -> "End"
        KeyEvent.VK_INSERT -> "Insert"
        KeyEvent.VK_DELETE -> "Delete"
        KeyEvent.VK_BACK_SPACE -> "Backspace"
        KeyEvent.VK_SPACE -> "Space"
        KeyEvent.VK_ENTER -> "Enter"
        KeyEvent.VK_ESCAPE -> "Escape"
        KeyEvent.VK_CONTROL -> if (e.keyLocation == KeyEvent.KEY_LOCATION_RIGHT) "ControlRight" else "ControlLeft"
        KeyEvent.VK_SHIFT -> if (e.keyLocation == KeyEvent.KEY_LOCATION_RIGHT) "ShiftRight" else "ShiftLeft"
        KeyEvent.VK_ALT -> if (e.keyLocation == KeyEvent.KEY_LOCATION_RIGHT) "AltRight" else "AltLeft"
        KeyEvent.VK_META -> if (e.keyLocation == KeyEvent.KEY_LOCATION_RIGHT) "MetaRight" else "MetaLeft"
        in KeyEvent.VK_A..KeyEvent.VK_Z -> "Key${('A'.code + (e.keyCode - KeyEvent.VK_A)).toChar()}"
        in KeyEvent.VK_0..KeyEvent.VK_9 -> "Digit${e.keyCode - KeyEvent.VK_0}"
        else -> null
    }
}

/**
 * Lightweight synchronous tiered [ByteArray] pool (modeled after `MemoryPool`)
 * safe for use on the AWT EDT and WebSocket/worker threads without `runBlocking`.
 */
private class SyncByteArrayPool(
    private val tierCapacity: Int = 8
) {
    private class Tier(val size: Int) {
        val deque = ArrayDeque<ByteArray>()
        val lock = ReentrantLock()
    }

    private val tiers = mutableListOf<Tier>()
    private val tiersLock = ReentrantLock()

    private fun tierFor(size: Int): Tier = tiersLock.withLock {
        tiers.firstOrNull { it.size == size } ?: Tier(size).also {
            tiers.add(it)
            tiers.sortBy { t -> t.size }
        }
    }

    fun borrow(minSize: Int): ByteArray {
        if (minSize <= 0) return ByteArray(0)
        var tierSize = 1
        while (tierSize < minSize) tierSize = tierSize shl 1
        val tier = tierFor(tierSize)
        val pooled = tier.lock.withLock { tier.deque.removeLastOrNull() }
        return pooled ?: ByteArray(tierSize)
    }

    fun recycle(buffer: ByteArray?) {
        if (buffer == null || buffer.isEmpty()) return
        val size = buffer.size
        // Only pool power-of-two buffers to match tiers
        if ((size and (size - 1)) != 0) return
        val tier = tierFor(size)
        tier.lock.withLock {
            if (tier.deque.size < tierCapacity) {
                tier.deque.addLast(buffer)
            }
        }
    }
}

private class SkiaTextureStore(
    private val bytePool: SyncByteArrayPool
) {
    class Entry(
        val image: Image,
        val shader: Shader,
        val width: Int,
        val height: Int
    ) {
        fun close() {
            shader.close()
            image.close()
        }
    }

    private class PooledPacket(
        val data: ByteArray,
        val length: Int
    )

    private class DirectRgbFrame(
        val textureId: Long,
        val width: Int,
        val height: Int,
        val rgbBytes: ByteArray,
        val length: Int
    )

    private val textures = ConcurrentHashMap<Long, Entry>()
    private val pendingPackets = ConcurrentHashMap<Long, PooledPacket>()
    private val pendingDeletes = ConcurrentLinkedQueue<Long>()
    private val pendingDirectRgb = ConcurrentHashMap<Long, DirectRgbFrame>()
    private val rgbaBuffers = HashMap<Int, ByteArray>()

    fun enqueuePacket(packet: ByteArray, length: Int) {
        if (length < 9) {
            bytePool.recycle(packet)
            return
        }
        val type = packet[0]
        if (type == BinaryFrameHeader.TYPE_TEXTURE_DELETE) {
            val id = BinaryFrameHeader.readLongBE(packet, 1)
            bytePool.recycle(packet)
            pendingPackets.remove(id)?.let { bytePool.recycle(it.data) }
            pendingDirectRgb.remove(id)?.let { bytePool.recycle(it.rgbBytes) }
            pendingDeletes.add(id)
            return
        }
        if (type == BinaryFrameHeader.TYPE_TEXTURE_RAW || type == BinaryFrameHeader.TYPE_TEXTURE_JPEG) {
            val id = BinaryFrameHeader.readLongBE(packet, 1)
            val prev = pendingPackets.put(id, PooledPacket(packet, length))
            if (prev != null) {
                bytePool.recycle(prev.data)
            }
            return
        }
        bytePool.recycle(packet)
    }

    fun enqueueDirectRgb(textureId: Long, width: Int, height: Int, rgbBytes: ByteArray) {
        val len = width * height * 3
        if (len <= 0 || rgbBytes.size < len) return
        val copy = bytePool.borrow(len)
        System.arraycopy(rgbBytes, 0, copy, 0, len)
        val prev = pendingDirectRgb.put(textureId, DirectRgbFrame(textureId, width, height, copy, len))
        if (prev != null) {
            bytePool.recycle(prev.rgbBytes)
        }
    }

    operator fun get(textureId: Long): Entry? = textures[textureId]

    fun processPendingPackets() {
        while (true) {
            val deleteId = pendingDeletes.poll() ?: break
            textures.remove(deleteId)?.close()
        }
        if (pendingPackets.isNotEmpty()) {
            val keys = pendingPackets.keys.toList()
            for (id in keys) {
                val pkt = pendingPackets.remove(id) ?: continue
                try {
                    applyPacket(pkt.data, pkt.length)
                } finally {
                    bytePool.recycle(pkt.data)
                }
            }
        }
        if (pendingDirectRgb.isNotEmpty()) {
            val keys = pendingDirectRgb.keys.toList()
            for (id in keys) {
                val frame = pendingDirectRgb.remove(id) ?: continue
                try {
                    uploadRaw(frame.textureId, frame.width, frame.height, 3, false, frame.rgbBytes, 0, frame.length)
                } finally {
                    bytePool.recycle(frame.rgbBytes)
                }
            }
        }
    }

    private fun applyPacket(packet: ByteArray, length: Int) {
        if (length <= 0) return
        when (packet[0]) {
            BinaryFrameHeader.TYPE_TEXTURE_RAW -> {
                if (length < BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE) return
                val id = BinaryFrameHeader.readLongBE(packet, 1)
                val w = BinaryFrameHeader.readIntBE(packet, 9)
                val h = BinaryFrameHeader.readIntBE(packet, 13)
                val channels = packet[17].toInt() and 0xFF
                val linear = packet[18].toInt() != 0
                val payloadLen = BinaryFrameHeader.readIntBE(packet, 19)
                if (BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + payloadLen > length) return
                uploadRaw(id, w, h, channels, linear, packet, BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, payloadLen)
            }
            BinaryFrameHeader.TYPE_TEXTURE_JPEG -> {
                if (length < BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE) return
                val id = BinaryFrameHeader.readLongBE(packet, 1)
                val linear = packet[17].toInt() != 0
                val payloadLen = BinaryFrameHeader.readIntBE(packet, 18)
                if (BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE + payloadLen > length) return
                val jpeg = packet.copyOfRange(
                    BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE,
                    BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE + payloadLen
                )
                val image = Image.makeFromEncoded(jpeg)
                val sampling = if (linear) SamplingMode.LINEAR else SamplingMode.DEFAULT
                val shader = image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, sampling)
                textures.put(id, Entry(image, shader, image.width, image.height))?.close()
            }
            BinaryFrameHeader.TYPE_TEXTURE_DELETE -> {
                if (length < 9) return
                val id = BinaryFrameHeader.readLongBE(packet, 1)
                textures.remove(id)?.close()
            }
        }
    }

    private fun uploadRaw(
        id: Long,
        w: Int,
        h: Int,
        channels: Int,
        linear: Boolean,
        src: ByteArray,
        offset: Int,
        payloadLen: Int
    ) {
        val rgbaSize = w * h * 4
        if (rgbaSize <= 0) return
        val rgbaScratch = rgbaBuffers.getOrPut(rgbaSize) { ByteArray(rgbaSize) }
        if (channels == 4) {
            System.arraycopy(src, offset, rgbaScratch, 0, minOf(payloadLen, rgbaSize))
        } else if (channels == 3) {
            var s = offset
            var d = 0
            val end = offset + minOf(payloadLen, w * h * 3)
            while (s + 2 < end) {
                rgbaScratch[d] = src[s]
                rgbaScratch[d + 1] = src[s + 1]
                rgbaScratch[d + 2] = src[s + 2]
                rgbaScratch[d + 3] = 0xFF.toByte()
                s += 3
                d += 4
            }
        } else {
            return
        }

        val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
        val image = Image.makeRaster(info, rgbaScratch, w * 4)
        val sampling = if (linear) SamplingMode.LINEAR else SamplingMode.DEFAULT
        val shader = image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, sampling)
        textures.put(id, Entry(image, shader, w, h))?.close()
    }

    fun disposeAll() {
        for (entry in textures.values) entry.close()
        textures.clear()
        for (pkt in pendingPackets.values) bytePool.recycle(pkt.data)
        pendingPackets.clear()
        pendingDeletes.clear()
        for (frame in pendingDirectRgb.values) bytePool.recycle(frame.rgbBytes)
        pendingDirectRgb.clear()
        rgbaBuffers.clear()
    }
}

private class SkiaDrawDataRenderer(
    private val textureStore: SkiaTextureStore,
    private val bytePool: SyncByteArrayPool
) {
    private class FramePacket(val data: ByteArray, val length: Int)

    private class CmdBuffers(val elemCount: Int) {
        val positions = FloatArray(elemCount * 2)
        val texCoords = FloatArray(elemCount * 2)
        val colors = IntArray(elemCount)
        val indices = ShortArray(elemCount)
    }

    private val pendingFrame = AtomicReference<FramePacket?>(null)
    private var currentFrame: FramePacket? = null
    private val paint = Paint().apply { isAntiAlias = false }

    private var vtxX = FloatArray(4096)
    private var vtxY = FloatArray(4096)
    private var vtxU = FloatArray(4096)
    private var vtxV = FloatArray(4096)
    private var vtxColor = IntArray(4096)
    private var rawIndices = IntArray(8192)

    private val cmdBufferCache = ArrayList<CmdBuffers>(64)

    fun submitFrame(packet: ByteArray, length: Int) {
        val prev = pendingFrame.getAndSet(FramePacket(packet, length))
        if (prev != null) {
            bytePool.recycle(prev.data)
        }
    }

    fun render(canvas: Canvas, canvasWidth: Int, canvasHeight: Int): Long {
        textureStore.processPendingPackets()

        val newer = pendingFrame.getAndSet(null)
        if (newer != null) {
            currentFrame?.let { bytePool.recycle(it.data) }
            currentFrame = newer
        }

        canvas.clear(0xFF141417.toInt())
        val frame = currentFrame ?: return -1L
        val packet = frame.data
        val packetLen = frame.length
        if (packetLen < 31 || packet[0] != BinaryFrameHeader.TYPE_DRAW_DATA) return -1L

        var pos = 1
        val frameId = BinaryFrameHeader.readLongBE(packet, pos); pos += 8
        val displayPosX = BinaryFrameHeader.readFloatBE(packet, pos); pos += 4
        val displayPosY = BinaryFrameHeader.readFloatBE(packet, pos); pos += 4
        val displaySizeX = BinaryFrameHeader.readFloatBE(packet, pos); pos += 4
        val displaySizeY = BinaryFrameHeader.readFloatBE(packet, pos); pos += 4
        val idxSize = packet[pos++].toInt() and 0xFF
        val isLittleEndian = packet[pos++].toInt() != 0
        val listsCount = BinaryFrameHeader.readIntBE(packet, pos); pos += 4

        if (displaySizeX <= 0f || displaySizeY <= 0f) return frameId

        canvas.save()
        canvas.scale(canvasWidth / displaySizeX, canvasHeight / displaySizeY)
        canvas.translate(-displayPosX, -displayPosY)

        var cmdSlot = 0
        for (listIdx in 0 until listsCount) {
            if (pos + 12 > packetLen) break
            val vtxBytes = BinaryFrameHeader.readIntBE(packet, pos); pos += 4
            val idxBytes = BinaryFrameHeader.readIntBE(packet, pos); pos += 4
            val cmdCount = BinaryFrameHeader.readIntBE(packet, pos); pos += 4

            val vertCount = vtxBytes / 20
            ensureVertexCapacity(vertCount)
            parseVertices(packet, pos, vertCount, isLittleEndian)
            pos += vtxBytes

            val indexCount = idxBytes / idxSize
            ensureIndexCapacity(indexCount)
            parseIndices(packet, pos, indexCount, idxSize, isLittleEndian)
            pos += idxBytes

            for (cmdIdx in 0 until cmdCount) {
                if (pos + 36 > packetLen) break
                val clipX = BinaryFrameHeader.readFloatBE(packet, pos); pos += 4
                val clipY = BinaryFrameHeader.readFloatBE(packet, pos); pos += 4
                val clipZ = BinaryFrameHeader.readFloatBE(packet, pos); pos += 4
                val clipW = BinaryFrameHeader.readFloatBE(packet, pos); pos += 4
                val textureId = BinaryFrameHeader.readLongBE(packet, pos); pos += 8
                val vtxOffset = BinaryFrameHeader.readIntBE(packet, pos); pos += 4
                val idxOffset = BinaryFrameHeader.readIntBE(packet, pos); pos += 4
                val elemCount = BinaryFrameHeader.readIntBE(packet, pos); pos += 4

                if (elemCount <= 0) continue
                val tex = textureStore[textureId] ?: continue

                drawCommand(canvas, tex, cmdSlot++, clipX, clipY, clipZ, clipW, vtxOffset, idxOffset, elemCount)
            }
        }

        canvas.restore()
        return frameId
    }

    private fun acquireCmdBuffers(slot: Int, elemCount: Int): CmdBuffers {
        while (cmdBufferCache.size <= slot) {
            cmdBufferCache.add(CmdBuffers(elemCount))
        }
        var buf = cmdBufferCache[slot]
        if (buf.elemCount != elemCount) {
            buf = CmdBuffers(elemCount)
            cmdBufferCache[slot] = buf
        }
        return buf
    }

    private fun drawCommand(
        canvas: Canvas,
        tex: SkiaTextureStore.Entry,
        slot: Int,
        clipX: Float,
        clipY: Float,
        clipZ: Float,
        clipW: Float,
        vtxOffset: Int,
        idxOffset: Int,
        elemCount: Int
    ) {
        if (clipZ <= clipX || clipW <= clipY) return

        val buf = acquireCmdBuffers(slot, elemCount)
        val positions = buf.positions
        val texCoords = buf.texCoords
        val colors = buf.colors
        val indices = buf.indices
        val texW = tex.width.toFloat()
        val texH = tex.height.toFloat()

        // De-index into exact-length per-command arrays so Skia indices stay within Short range and texCoords are pixel-scaled
        var outV = 0
        for (k in 0 until elemCount) {
            val v = vtxOffset + rawIndices[idxOffset + k]
            val pIdx = outV * 2
            positions[pIdx] = vtxX[v]
            positions[pIdx + 1] = vtxY[v]
            texCoords[pIdx] = vtxU[v] * texW
            texCoords[pIdx + 1] = vtxV[v] * texH
            colors[outV] = vtxColor[v]
            indices[outV] = outV.toShort()
            outV++
        }

        canvas.save()
        canvas.clipRect(Rect.makeLTRB(clipX, clipY, clipZ, clipW))
        paint.shader = tex.shader
        canvas.drawVertices(VertexMode.TRIANGLES, positions, colors, texCoords, indices, BlendMode.MODULATE, paint)
        canvas.restore()
    }

    private fun parseVertices(src: ByteArray, start: Int, count: Int, le: Boolean) {
        var p = start
        for (i in 0 until count) {
            vtxX[i] = readFloat(src, p, le); p += 4
            vtxY[i] = readFloat(src, p, le); p += 4
            vtxU[i] = readFloat(src, p, le); p += 4
            vtxV[i] = readFloat(src, p, le); p += 4
            val abgr = readInt(src, p, le); p += 4
            // ImGui ABGR (0xAABBGGRR) -> Skia ARGB (0xAARRGGBB)
            vtxColor[i] = (abgr and 0xFF00FF00.toInt()) or
                ((abgr and 0x000000FF) shl 16) or
                ((abgr and 0x00FF0000) ushr 16)
        }
    }

    private fun parseIndices(src: ByteArray, start: Int, count: Int, idxSize: Int, le: Boolean) {
        var p = start
        if (idxSize == 2) {
            for (i in 0 until count) {
                rawIndices[i] = readUShort(src, p, le)
                p += 2
            }
        } else {
            for (i in 0 until count) {
                rawIndices[i] = readInt(src, p, le)
                p += 4
            }
        }
    }

    private fun readInt(src: ByteArray, offset: Int, le: Boolean): Int {
        return if (le) {
            (src[offset].toInt() and 0xFF) or
                ((src[offset + 1].toInt() and 0xFF) shl 8) or
                ((src[offset + 2].toInt() and 0xFF) shl 16) or
                ((src[offset + 3].toInt() and 0xFF) shl 24)
        } else {
            BinaryFrameHeader.readIntBE(src, offset)
        }
    }

    private fun readUShort(src: ByteArray, offset: Int, le: Boolean): Int {
        return if (le) {
            (src[offset].toInt() and 0xFF) or ((src[offset + 1].toInt() and 0xFF) shl 8)
        } else {
            ((src[offset].toInt() and 0xFF) shl 8) or (src[offset + 1].toInt() and 0xFF)
        }
    }

    private fun readFloat(src: ByteArray, offset: Int, le: Boolean): Float =
        java.lang.Float.intBitsToFloat(readInt(src, offset, le))

    private fun ensureVertexCapacity(count: Int) {
        if (vtxX.size < count) {
            val cap = count.coerceAtLeast(vtxX.size * 2)
            vtxX = FloatArray(cap)
            vtxY = FloatArray(cap)
            vtxU = FloatArray(cap)
            vtxV = FloatArray(cap)
            vtxColor = IntArray(cap)
        }
    }

    private fun ensureIndexCapacity(count: Int) {
        if (rawIndices.size < count) {
            rawIndices = IntArray(count.coerceAtLeast(rawIndices.size * 2))
        }
    }
}
