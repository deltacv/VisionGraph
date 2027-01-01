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
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.VertexMode
import java.util.concurrent.atomic.AtomicReference

internal class SkiaDrawDataRenderer(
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

    @Volatile
    var lastDisplaySizeX: Float = 0f
        private set

    @Volatile
    var lastDisplaySizeY: Float = 0f
        private set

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

        lastDisplaySizeX = displaySizeX
        lastDisplaySizeY = displaySizeY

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
