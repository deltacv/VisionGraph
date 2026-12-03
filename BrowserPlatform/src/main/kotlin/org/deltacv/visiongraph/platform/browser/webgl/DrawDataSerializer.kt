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

package org.deltacv.visiongraph.platform.browser.webgl

import imgui.ImDrawData
import imgui.ImVec4
import org.deltacv.visiongraph.platform.browser.net.BinaryFrameHeader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

/**
 * Serializes [ImDrawData] into reusable byte arrays with zero per-frame allocations
 * and skips identical frames using [Arrays.mismatch].
 */
class DrawDataSerializer(initialCapacity: Int = 256 * 1024) {

    data class SerializedFrame(
        val buffer: ByteArray,
        val totalSize: Int
    )

    private var currentBuffer = ByteArray(initialCapacity)
    private var previousBuffer = ByteArray(initialCapacity)
    private var previousSize = -1

    private val reusableClipRect = ImVec4()
    private val isNativeLittleEndian: Byte =
        if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) 1 else 0

    fun serializeIfChanged(drawData: ImDrawData, force: Boolean): SerializedFrame? {
        if (!drawData.valid) return null

        val listsCount = drawData.cmdListsCount
        val idxSize = ImDrawData.sizeOfImDrawIdx()

        var neededBytes = 31
        for (i in 0 until listsCount) {
            val vtxBytes = drawData.getCmdListVtxBufferData(i).remaining()
            val idxBytes = drawData.getCmdListIdxBufferData(i).remaining()
            val cmdCount = drawData.getCmdListCmdBufferSize(i)
            neededBytes += 12 + vtxBytes + idxBytes + (cmdCount * 36)
        }

        ensureCapacity(neededBytes)

        val bb = ByteBuffer.wrap(currentBuffer, 0, neededBytes).order(ByteOrder.BIG_ENDIAN)
        bb.put(BinaryFrameHeader.TYPE_DRAW_DATA)
        bb.putLong(0L) // frameId filled by BrowserWebSocketServer
        bb.putFloat(drawData.displayPosX)
        bb.putFloat(drawData.displayPosY)
        bb.putFloat(drawData.displaySizeX)
        bb.putFloat(drawData.displaySizeY)
        bb.put(idxSize.toByte())
        bb.put(isNativeLittleEndian)
        bb.putInt(listsCount)

        for (i in 0 until listsCount) {
            val vtxBuf = drawData.getCmdListVtxBufferData(i)
            val vtxBytes = vtxBuf.remaining()
            val cmdCount = drawData.getCmdListCmdBufferSize(i)

            val vtxHeaderPos = bb.position()
            bb.putInt(vtxBytes)
            bb.putInt(0) // idxBytes placeholder
            bb.putInt(cmdCount)

            val vtxDataPos = bb.position()
            vtxBuf.get(currentBuffer, vtxDataPos, vtxBytes)
            bb.position(vtxDataPos + vtxBytes)

            val idxBuf = drawData.getCmdListIdxBufferData(i)
            val idxBytes = idxBuf.remaining()
            ByteBuffer.wrap(currentBuffer, vtxHeaderPos + 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(idxBytes)

            val idxDataPos = bb.position()
            idxBuf.get(currentBuffer, idxDataPos, idxBytes)
            bb.position(idxDataPos + idxBytes)

            for (j in 0 until cmdCount) {
                drawData.getCmdListCmdBufferClipRect(reusableClipRect, i, j)
                bb.putFloat(reusableClipRect.x)
                bb.putFloat(reusableClipRect.y)
                bb.putFloat(reusableClipRect.z)
                bb.putFloat(reusableClipRect.w)
                bb.putLong(drawData.getCmdListCmdBufferTextureId(i, j))
                bb.putInt(drawData.getCmdListCmdBufferVtxOffset(i, j))
                bb.putInt(drawData.getCmdListCmdBufferIdxOffset(i, j))
                bb.putInt(drawData.getCmdListCmdBufferElemCount(i, j))
            }
        }

        val totalSize = bb.position()

        // Compare skipping bytes [1..8] (frameId placeholder)
        val changed = force || previousSize != totalSize ||
            Arrays.mismatch(previousBuffer, 9, previousSize, currentBuffer, 9, totalSize) >= 0

        if (!changed) return null

        val sent = currentBuffer
        currentBuffer = previousBuffer
        previousBuffer = sent
        previousSize = totalSize

        return SerializedFrame(sent, totalSize)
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
