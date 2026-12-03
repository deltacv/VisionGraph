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

package org.deltacv.visiongraph.platform.browser.stream

import kotlinx.coroutines.runBlocking
import org.deltacv.mackjpeg.PixelFormat
import org.deltacv.visiongraph.platform.browser.net.BrowserWebSocketServer
import org.deltacv.visiongraph.util.MemoryPool
import org.deltacv.visiongraph.util.PooledJpegEncoder
import org.deltacv.visiongraph.util.loggerForThis
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Dedicated background encoder/streamer using triple-buffered reference swapping
 * so the OpenGL render thread never blocks on JPEG compression or WebSocket I/O.
 */
class FrameStreamWorker(
    private val memoryPool: MemoryPool,
    private val jpegEncoder: PooledJpegEncoder,
    private val wsServer: BrowserWebSocketServer,
    initialWidth: Int = 1280,
    initialHeight: Int = 720
) {
    private val logger by loggerForThis()

    private val lock = ReentrantLock()
    private val hasFrameCondition = lock.newCondition()

    private var glCaptureBuffer = ByteArray(initialWidth * initialHeight * 3)
    private var pendingBuffer = ByteArray(initialWidth * initialHeight * 3)
    private var activeEncodeBuffer = ByteArray(initialWidth * initialHeight * 3)

    private var hasPending = false
    private var pendingWidth = initialWidth
    private var pendingHeight = initialHeight
    private var pendingQuality = 60

    @Volatile
    private var running = false
    private var workerThread: Thread? = null

    fun start() {
        if (running) return
        running = true
        workerThread = Thread({
            runWorker()
        }, "BrowserFrameEncoder").apply {
            isDaemon = true
            start()
        }
    }

    fun resize(width: Int, height: Int) {
        val needed = width.coerceAtLeast(1) * height.coerceAtLeast(1) * 3
        if (glCaptureBuffer.size != needed) {
            glCaptureBuffer = ByteArray(needed)
        }
        lock.withLock {
            if (pendingBuffer.size != needed) {
                pendingBuffer = ByteArray(needed)
            }
            hasPending = false
        }
    }

    /**
     * Provides the current GL-owned capture buffer. Never allocates per frame.
     */
    fun acquireGlCaptureBuffer(requiredBytes: Int): ByteArray {
        if (glCaptureBuffer.size < requiredBytes) {
            glCaptureBuffer = ByteArray(requiredBytes)
        }
        return glCaptureBuffer
    }

    /**
     * Publishes [glCaptureBuffer] to the encoder thread via an O(1) reference swap.
     */
    fun submitCapturedFrame(width: Int, height: Int, quality: Int) {
        val needed = width * height * 3
        lock.withLock {
            if (pendingBuffer.size < needed) {
                pendingBuffer = ByteArray(needed)
            }
            val tmp = glCaptureBuffer
            glCaptureBuffer = pendingBuffer
            pendingBuffer = tmp

            pendingWidth = width
            pendingHeight = height
            pendingQuality = quality
            hasPending = true
            hasFrameCondition.signal()
        }
    }

    private fun runWorker() {
        while (running) {
            var width = 0
            var height = 0
            var quality = 60

            lock.withLock {
                while (running && !hasPending) {
                    hasFrameCondition.await()
                }
                if (!running) return

                val tmp = activeEncodeBuffer
                activeEncodeBuffer = pendingBuffer
                pendingBuffer = tmp

                width = pendingWidth
                height = pendingHeight
                quality = pendingQuality
                hasPending = false
            }

            if (!wsServer.canSendFrame()) continue

            try {
                val encoded = runBlocking {
                    jpegEncoder.encode(
                        pixelBytes = activeEncodeBuffer,
                        width = width,
                        height = height,
                        pixelFormat = PixelFormat.RGB,
                        quality = quality,
                        streamKey = "browser-viewport",
                        fallbackEncoder = StbJpegFallback::encodeRgb
                    )
                } ?: continue

                try {
                    wsServer.sendBinaryFrame(
                        buffer = encoded.buffer,
                        totalSize = encoded.totalSize,
                        width = width,
                        height = height,
                        jpegSize = encoded.jpegSize
                    )
                } finally {
                    runBlocking { memoryPool.returnBuffer(encoded.buffer) }
                }
            } catch (e: Exception) {
                logger.warn("Error encoding/streaming browser frame", e)
            }
        }
    }

    fun stop() {
        running = false
        lock.withLock {
            hasFrameCondition.signalAll()
        }
        workerThread?.join(1000)
        workerThread = null
    }
}
