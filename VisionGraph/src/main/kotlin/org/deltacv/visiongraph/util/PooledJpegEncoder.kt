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

package org.deltacv.visiongraph.util

import org.deltacv.mackjpeg.JPEGCompressor
import org.deltacv.mackjpeg.MackJPEG
import org.deltacv.mackjpeg.PixelFormat
import org.deltacv.mackjpeg.exception.JPEGException
import org.libjpegturbo.turbojpeg.TJ
import java.util.Collections

/**
 * Reusable JPEG encoder backed by [MackJPEG] and [MemoryPool].
 *
 * Reuses one native [Compressor] per worker thread (avoiding per-frame native handle
 * allocation/destruction) and writes compressed payloads into pooled buffers with an
 * optional [headerOffset] reserved at the start of the array.
 */
class PooledJpegEncoder(
    private val bufferPool: MemoryPool,
    private val headerOffset: Int = 0
) : AutoCloseable {

    data class EncodedFrame(
        val buffer: ByteArray,
        val jpegSize: Int,
        val totalSize: Int
    )

    companion object {
        private val logger by loggerFor<PooledJpegEncoder>()
    }

    private val createdCompressors = Collections.synchronizedList(mutableListOf<JPEGCompressor>())
    private val threadLocalCompressor = ThreadLocal<JPEGCompressor?>()
    private val reportedJpegExceptions = mutableMapOf<String, Boolean>()

    @Volatile
    private var closed = false

    private fun getOrCreateCompressor(): JPEGCompressor? {
        if (closed) return null
        val existing = threadLocalCompressor.get()
        if (existing != null) return existing

        val backend = MackJPEG.getSupportedBackend() ?: return null
        val created = backend.makeCompressor() ?: return null
        threadLocalCompressor.set(created)
        createdCompressors.add(created)
        return created
    }

    suspend fun encodeRgb(
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        quality: Int,
        streamKey: String = "default",
        fallbackEncoder: ((rgbBytes: ByteArray, width: Int, height: Int, quality: Int, outBuffer: ByteArray, headerOffset: Int) -> Int)? = null
    ): EncodedFrame? = encode(
        pixelBytes = rgbBytes,
        width = width,
        height = height,
        pixelFormat = PixelFormat.RGB,
        quality = quality,
        streamKey = streamKey,
        fallbackEncoder = fallbackEncoder
    )

    suspend fun encode(
        pixelBytes: ByteArray,
        width: Int,
        height: Int,
        pixelFormat: PixelFormat = PixelFormat.RGB,
        quality: Int,
        streamKey: String = "default",
        fallbackEncoder: ((pixelBytes: ByteArray, width: Int, height: Int, quality: Int, outBuffer: ByteArray, headerOffset: Int) -> Int)? = null
    ): EncodedFrame? {
        if (closed || width <= 0 || height <= 0) return null

        val maxJpegSize = TJ.bufSize(width, height, TJ.SAMP_420)
        val outBuffer = bufferPool.getOrCreate(
            maxJpegSize + headerOffset,
            MemoryPool.MemoryBehavior.ALLOCATE_WHEN_EXHAUSTED
        ) ?: return null

        val clampedQuality = quality.coerceIn(1, 100)
        val compressor = getOrCreateCompressor()

        var jpegSize = 0
        var usedFallback = false

        try {
            if (compressor != null) {
                try {
                    compressor.setImage(pixelBytes, width, height, pixelFormat)
                    compressor.setQuality(clampedQuality)
                    compressor.compress(outBuffer)

                    synchronized(reportedJpegExceptions) {
                        val resolved = reportedJpegExceptions.entries.filter { it.value }
                        for (entry in resolved) {
                            logger.info("MackJPEG compression error resolved for stream=$streamKey (was: ${entry.key})")
                            entry.setValue(false)
                        }
                    }

                    jpegSize = compressor.compressedSize
                } catch (e: JPEGException) {
                    val msg = e.message ?: "unknown"
                    synchronized(reportedJpegExceptions) {
                        if (!reportedJpegExceptions.getOrDefault(msg, false)) {
                            reportedJpegExceptions[msg] = true
                            logger.error("MackJPEG compression error, using fallback for stream=$streamKey: $msg", e)
                        }
                    }
                    if (fallbackEncoder != null) {
                        usedFallback = true
                        jpegSize = fallbackEncoder(pixelBytes, width, height, clampedQuality, outBuffer, headerOffset)
                    } else {
                        bufferPool.returnBuffer(outBuffer)
                        return null
                    }
                }
            } else if (fallbackEncoder != null) {
                usedFallback = true
                jpegSize = fallbackEncoder(pixelBytes, width, height, clampedQuality, outBuffer, headerOffset)
            } else {
                bufferPool.returnBuffer(outBuffer)
                return null
            }

            if (jpegSize <= 0) {
                bufferPool.returnBuffer(outBuffer)
                return null
            }

            if (!usedFallback && headerOffset > 0) {
                System.arraycopy(outBuffer, 0, outBuffer, headerOffset, jpegSize)
            }

            return EncodedFrame(
                buffer = outBuffer,
                jpegSize = jpegSize,
                totalSize = headerOffset + jpegSize
            )
        } catch (t: Throwable) {
            bufferPool.returnBuffer(outBuffer)
            throw t
        }
    }

    override fun close() {
        closed = true
        synchronized(createdCompressors) {
            for (compressor in createdCompressors) {
                try {
                    compressor.close()
                } catch (e: Exception) {
                    logger.warn("Error closing MackJPEG compressor", e)
                }
            }
            createdCompressors.clear()
        }
        threadLocalCompressor.remove()
    }
}
