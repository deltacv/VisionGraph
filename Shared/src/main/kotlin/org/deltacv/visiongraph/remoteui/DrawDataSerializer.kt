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

package org.deltacv.visiongraph.remoteui

import imgui.ImDrawData
import imgui.ImVec4
import java.nio.ByteOrder
import java.util.Arrays

/**
 * Serializes [ImDrawData] into reusable byte arrays with zero per-frame allocations
 * and skips identical frames using [Arrays.mismatch].
 *
 * Reserves [prefixBytes] at the start of the buffer so callers (such as `ByteMessages`
 * framing) can prepend a transport header in-place without copying.
 */
class DrawDataSerializer(
    initialCapacity: Int = 256 * 1024,
    val prefixBytes: Int = 0
) {

    class SerializedFrame(
        var buffer: ByteArray = ByteArray(0),
        var totalSize: Int = 0,
        var payloadSize: Int = 0
    )

    private var currentBuffer = ByteArray(initialCapacity)
    private var previousBuffer = ByteArray(initialCapacity)
    private var previousSize = -1

    private val reusableClipRect = ImVec4()
    private val reusableFrame = SerializedFrame()
    private val isNativeLittleEndian: Byte =
        if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) 1 else 0

    fun serializeIfChanged(drawData: ImDrawData, force: Boolean): SerializedFrame? {
        if (!drawData.valid) return null

        val listsCount = drawData.cmdListsCount
        val idxSize = ImDrawData.sizeOfImDrawIdx()

        var neededBytes = prefixBytes + 31
        for (i in 0 until listsCount) {
            val vtxBytes = drawData.getCmdListVtxBufferData(i).remaining()
            val idxBytes = drawData.getCmdListIdxBufferData(i).remaining()
            val cmdCount = drawData.getCmdListCmdBufferSize(i)
            neededBytes += 12 + vtxBytes + idxBytes + (cmdCount * 36)
        }

        ensureCapacity(neededBytes)

        val buf = currentBuffer
        var pos = prefixBytes

        buf[pos++] = BinaryFrameHeader.TYPE_DRAW_DATA
        BinaryFrameHeader.putLongBE(buf, pos, 0L); pos += 8 // frameId filled by transport
        BinaryFrameHeader.putFloatBE(buf, pos, drawData.displayPosX); pos += 4
        BinaryFrameHeader.putFloatBE(buf, pos, drawData.displayPosY); pos += 4
        BinaryFrameHeader.putFloatBE(buf, pos, drawData.displaySizeX); pos += 4
        BinaryFrameHeader.putFloatBE(buf, pos, drawData.displaySizeY); pos += 4
        buf[pos++] = idxSize.toByte()
        buf[pos++] = isNativeLittleEndian
        BinaryFrameHeader.putIntBE(buf, pos, listsCount); pos += 4

        for (i in 0 until listsCount) {
            val vtxBuf = drawData.getCmdListVtxBufferData(i)
            val vtxBytes = vtxBuf.remaining()
            val cmdCount = drawData.getCmdListCmdBufferSize(i)

            val headerPos = pos
            BinaryFrameHeader.putIntBE(buf, pos, vtxBytes); pos += 4
            pos += 4 // idxBytes filled after getCmdListIdxBufferData
            BinaryFrameHeader.putIntBE(buf, pos, cmdCount); pos += 4

            // Read vtxBuf before calling getCmdListIdxBufferData because imgui-java reuses the same ByteBuffer wrapper
            vtxBuf.get(buf, pos, vtxBytes)
            pos += vtxBytes

            val idxBuf = drawData.getCmdListIdxBufferData(i)
            val idxBytes = idxBuf.remaining()
            BinaryFrameHeader.putIntBE(buf, headerPos + 4, idxBytes)

            idxBuf.get(buf, pos, idxBytes)
            pos += idxBytes

            for (j in 0 until cmdCount) {
                drawData.getCmdListCmdBufferClipRect(reusableClipRect, i, j)
                BinaryFrameHeader.putFloatBE(buf, pos, reusableClipRect.x); pos += 4
                BinaryFrameHeader.putFloatBE(buf, pos, reusableClipRect.y); pos += 4
                BinaryFrameHeader.putFloatBE(buf, pos, reusableClipRect.z); pos += 4
                BinaryFrameHeader.putFloatBE(buf, pos, reusableClipRect.w); pos += 4
                BinaryFrameHeader.putLongBE(buf, pos, drawData.getCmdListCmdBufferTextureId(i, j)); pos += 8
                BinaryFrameHeader.putIntBE(buf, pos, drawData.getCmdListCmdBufferVtxOffset(i, j)); pos += 4
                BinaryFrameHeader.putIntBE(buf, pos, drawData.getCmdListCmdBufferIdxOffset(i, j)); pos += 4
                BinaryFrameHeader.putIntBE(buf, pos, drawData.getCmdListCmdBufferElemCount(i, j)); pos += 4
            }
        }

        val totalSize = pos
        val payloadSize = totalSize - prefixBytes

        // Compare skipping bytes [prefixBytes + 1 .. prefixBytes + 8] (frameId placeholder)
        val compareStart = prefixBytes + 9
        val changed = force || previousSize != totalSize ||
            Arrays.mismatch(previousBuffer, compareStart, previousSize, buf, compareStart, totalSize) >= 0

        if (!changed) return null

        val sent = buf
        currentBuffer = previousBuffer
        previousBuffer = sent
        previousSize = totalSize

        reusableFrame.buffer = sent
        reusableFrame.totalSize = totalSize
        reusableFrame.payloadSize = payloadSize
        return reusableFrame
    }

    private fun ensureCapacity(needed: Int) {
        if (currentBuffer.size < needed) {
            var cap = currentBuffer.size.coerceAtLeast(1024)
            while (cap < needed) cap = cap shl 1
            currentBuffer = ByteArray(cap)
        }
        if (previousBuffer.size < needed) {
            var cap = previousBuffer.size.coerceAtLeast(1024)
            while (cap < needed) cap = cap shl 1
            previousBuffer = ByteArray(cap)
        }
    }
}
