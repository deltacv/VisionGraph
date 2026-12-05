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

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Transport-agnostic store of pre-framed binary texture packets (`[optional prefix | header | payload]`).
 *
 * Keeps live texture snapshots for client reconnects ([replayAllTextures]) while avoiding
 * per-frame allocations on steady-state texture uploads.
 */
class TexturePacketStore(
    val prefixBytes: Int = 0,
    private val writePrefix: (dst: ByteArray, payloadSize: Int) -> Unit = { _, _ -> },
    private val sendPacket: (ByteBuffer) -> Unit
) {

    companion object {
        const val FONT_ATLAS_TEXTURE_ID = 1L
    }

    class TextureSnapshot(
        var packet: ByteArray,
        var packetSize: Int
    )

    private val nextId = AtomicLong(2L)
    private val liveTextures = ConcurrentHashMap<Long, TextureSnapshot>()
    private val deleteScratch = ByteArray(prefixBytes + 9)

    fun allocateTextureId(): Long = nextId.getAndIncrement()

    fun createSnapshot(initialPayloadBytes: Int): TextureSnapshot {
        val headerSize = maxOf(BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE)
        return TextureSnapshot(
            packet = ByteArray(prefixBytes + headerSize + initialPayloadBytes),
            packetSize = 0
        )
    }

    fun registerFontAtlas(width: Int, height: Int, rgbaPixels: ByteBuffer) {
        val payloadLength = rgbaPixels.remaining()
        val bodySize = BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + payloadLength
        val totalSize = prefixBytes + bodySize
        val packet = ByteArray(totalSize)

        BinaryFrameHeader.writeTextureRawHeader(
            dst = packet,
            offset = prefixBytes,
            textureId = FONT_ATLAS_TEXTURE_ID,
            width = width,
            height = height,
            channels = 4,
            linearFilter = true,
            payloadLength = payloadLength
        )
        rgbaPixels.slice().get(packet, prefixBytes + BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE, payloadLength)
        if (prefixBytes > 0) {
            writePrefix(packet, bodySize)
        }

        val snap = TextureSnapshot(packet, totalSize)
        liveTextures[FONT_ATLAS_TEXTURE_ID] = snap
        sendSnapshot(snap)
    }

    fun replayAllTextures() {
        liveTextures[FONT_ATLAS_TEXTURE_ID]?.let { sendSnapshot(it) }
        for ((id, snap) in liveTextures) {
            if (id != FONT_ATLAS_TEXTURE_ID) {
                sendSnapshot(snap)
            }
        }
    }

    private fun sendSnapshot(snap: TextureSnapshot) {
        synchronized(snap) {
            if (snap.packetSize > 0) {
                sendPacket(ByteBuffer.wrap(snap.packet, 0, snap.packetSize))
            }
        }
    }

    fun updateRaw(
        snapshot: TextureSnapshot,
        textureId: Long,
        width: Int,
        height: Int,
        channels: Int,
        linearFilter: Boolean,
        bytes: ByteArray,
        payloadLength: Int,
        swapRedBlue: Boolean = false
    ) {
        val bodySize = BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + payloadLength
        val totalSize = prefixBytes + bodySize
        synchronized(snapshot) {
            if (snapshot.packet.size < totalSize) {
                snapshot.packet = ByteArray(totalSize)
            }
            val packet = snapshot.packet
            BinaryFrameHeader.writeTextureRawHeader(
                dst = packet,
                offset = prefixBytes,
                textureId = textureId,
                width = width,
                height = height,
                channels = channels,
                linearFilter = linearFilter,
                payloadLength = payloadLength
            )
            val dataOffset = prefixBytes + BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE
            System.arraycopy(bytes, 0, packet, dataOffset, payloadLength)
            if (swapRedBlue) {
                swizzleRedBlueInPlace(packet, dataOffset, payloadLength, channels)
            }
            if (prefixBytes > 0) {
                writePrefix(packet, bodySize)
            }
            snapshot.packetSize = totalSize
            liveTextures[textureId] = snapshot
            sendPacket(ByteBuffer.wrap(packet, 0, totalSize))
        }
    }

    fun updateRaw(
        snapshot: TextureSnapshot,
        textureId: Long,
        width: Int,
        height: Int,
        channels: Int,
        linearFilter: Boolean,
        bytes: ByteBuffer,
        payloadLength: Int,
        swapRedBlue: Boolean = false
    ) {
        val bodySize = BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE + payloadLength
        val totalSize = prefixBytes + bodySize
        synchronized(snapshot) {
            if (snapshot.packet.size < totalSize) {
                snapshot.packet = ByteArray(totalSize)
            }
            val packet = snapshot.packet
            BinaryFrameHeader.writeTextureRawHeader(
                dst = packet,
                offset = prefixBytes,
                textureId = textureId,
                width = width,
                height = height,
                channels = channels,
                linearFilter = linearFilter,
                payloadLength = payloadLength
            )
            val dataOffset = prefixBytes + BinaryFrameHeader.TEXTURE_RAW_HEADER_SIZE
            bytes.slice().get(packet, dataOffset, payloadLength)
            if (swapRedBlue) {
                swizzleRedBlueInPlace(packet, dataOffset, payloadLength, channels)
            }
            if (prefixBytes > 0) {
                writePrefix(packet, bodySize)
            }
            snapshot.packetSize = totalSize
            liveTextures[textureId] = snapshot
            sendPacket(ByteBuffer.wrap(packet, 0, totalSize))
        }
    }

    fun updateJpeg(
        snapshot: TextureSnapshot,
        textureId: Long,
        width: Int,
        height: Int,
        linearFilter: Boolean,
        bytes: ByteArray,
        payloadLength: Int
    ) {
        val bodySize = BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE + payloadLength
        val totalSize = prefixBytes + bodySize
        synchronized(snapshot) {
            if (snapshot.packet.size < totalSize) {
                snapshot.packet = ByteArray(totalSize)
            }
            val packet = snapshot.packet
            BinaryFrameHeader.writeTextureJpegHeader(
                dst = packet,
                offset = prefixBytes,
                textureId = textureId,
                width = width,
                height = height,
                linearFilter = linearFilter,
                payloadLength = payloadLength
            )
            System.arraycopy(bytes, 0, packet, prefixBytes + BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE, payloadLength)
            if (prefixBytes > 0) {
                writePrefix(packet, bodySize)
            }
            snapshot.packetSize = totalSize
            liveTextures[textureId] = snapshot
            sendPacket(ByteBuffer.wrap(packet, 0, totalSize))
        }
    }

    fun updateJpeg(
        snapshot: TextureSnapshot,
        textureId: Long,
        width: Int,
        height: Int,
        linearFilter: Boolean,
        bytes: ByteBuffer
    ) {
        val payloadLength = bytes.remaining()
        val bodySize = BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE + payloadLength
        val totalSize = prefixBytes + bodySize
        synchronized(snapshot) {
            if (snapshot.packet.size < totalSize) {
                snapshot.packet = ByteArray(totalSize)
            }
            val packet = snapshot.packet
            BinaryFrameHeader.writeTextureJpegHeader(
                dst = packet,
                offset = prefixBytes,
                textureId = textureId,
                width = width,
                height = height,
                linearFilter = linearFilter,
                payloadLength = payloadLength
            )
            bytes.slice().get(packet, prefixBytes + BinaryFrameHeader.TEXTURE_JPEG_HEADER_SIZE, payloadLength)
            if (prefixBytes > 0) {
                writePrefix(packet, bodySize)
            }
            snapshot.packetSize = totalSize
            liveTextures[textureId] = snapshot
            sendPacket(ByteBuffer.wrap(packet, 0, totalSize))
        }
    }

    fun delete(textureId: Long) {
        liveTextures.remove(textureId)
        synchronized(deleteScratch) {
            BinaryFrameHeader.writeTextureDeleteHeader(deleteScratch, prefixBytes, textureId)
            if (prefixBytes > 0) {
                writePrefix(deleteScratch, 9)
            }
            sendPacket(ByteBuffer.wrap(deleteScratch, 0, deleteScratch.size))
        }
    }

    private fun swizzleRedBlueInPlace(buf: ByteArray, offset: Int, length: Int, channels: Int) {
        var i = offset
        val end = offset + length
        while (i < end) {
            val b = buf[i]
            buf[i] = buf[i + 2]
            buf[i + 2] = b
            i += channels
        }
    }
}
