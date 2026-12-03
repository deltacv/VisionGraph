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

package org.deltacv.visiongraph.platform.browser.gl

import org.lwjgl.opengl.GL11.*
import org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE
import org.lwjgl.opengl.GL15.*
import org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER
import org.lwjgl.opengl.GL30.*
import java.util.Arrays

/**
 * Offscreen OpenGL framebuffer target using GPU Y-flip ([glBlitFramebuffer]), 4-byte aligned
 * [GL_RGBA] readback, and asynchronous double-PBO transfers (zero per-frame allocations).
 */
class FboRenderTarget(
    initialWidth: Int = 1280,
    initialHeight: Int = 720
) {
    var width: Int = initialWidth.coerceAtLeast(1)
        private set
    var height: Int = initialHeight.coerceAtLeast(1)
        private set

    val rgbByteCount: Int
        get() = width * height * 3

    private var fboId: Int = 0
    private var colorTexId: Int = 0

    private var flippedFboId: Int = 0
    private var flippedTexId: Int = 0

    private val pboIds = IntArray(2)
    private var writePboIdx = 0
    private var readPboIdx = 1
    private var pboPrimed = false

    private var previousRgbBuffer: ByteArray = ByteArray(0)
    private var hasPreviousFrame = false

    fun init() {
        fboId = glGenFramebuffers()
        colorTexId = glGenTextures()
        flippedFboId = glGenFramebuffers()
        flippedTexId = glGenTextures()
        glGenBuffers(pboIds)
        allocateBuffers(width, height)
    }

    fun resize(newWidth: Int, newHeight: Int) {
        val w = newWidth.coerceAtLeast(1)
        val h = newHeight.coerceAtLeast(1)
        if (w == width && h == height && previousRgbBuffer.size == w * h * 3) return

        width = w
        height = h
        allocateBuffers(w, h)
    }

    private fun allocateBuffers(w: Int, h: Int) {
        val byteCount = w * h * 3
        previousRgbBuffer = ByteArray(byteCount)
        hasPreviousFrame = false
        pboPrimed = false
        writePboIdx = 0
        readPboIdx = 1

        configureColorTarget(fboId, colorTexId, w, h)
        configureColorTarget(flippedFboId, flippedTexId, w, h)

        for (pbo in pboIds) {
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo)
            glBufferData(GL_PIXEL_PACK_BUFFER, byteCount.toLong(), GL_STREAM_READ)
        }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
    }

    private fun configureColorTarget(targetFbo: Int, targetTex: Int, w: Int, h: Int) {
        glBindTexture(GL_TEXTURE_2D, targetTex)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L)
        glBindTexture(GL_TEXTURE_2D, 0)

        glBindFramebuffer(GL_FRAMEBUFFER, targetFbo)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, targetTex, 0)
        val status = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)

        if (status != GL_FRAMEBUFFER_COMPLETE) {
            error("Offscreen FBO incomplete: 0x${status.toString(16)}")
        }
    }

    fun bindAndClear(r: Float = 0.08f, g: Float = 0.08f, b: Float = 0.09f, a: Float = 1f) {
        glBindFramebuffer(GL_FRAMEBUFFER, fboId)
        glViewport(0, 0, width, height)
        glClearColor(r, g, b, a)
        glClear(GL_COLOR_BUFFER_BIT)
    }

    fun unbind() {
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
    }

    /**
     * Performs a GPU Y-flip blit from [fboId] to [flippedFboId], queues an asynchronous
     * [glReadPixels] into `pboIds[writePboIdx]`, and reads back the previous frame from
     * `pboIds[readPboIdx]` into [outRgbaBuffer].
     *
     * Returns `true` if [outRgbaBuffer] contains a new/changed frame (or [force] is true).
     */
    fun captureRgbInto(outRgbBuffer: ByteArray, force: Boolean): Boolean {
        val byteCount = rgbByteCount
        if (outRgbBuffer.size < byteCount) return false

        // 1. GPU Y-flip blit (eliminates CPU row-by-row copy)
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fboId)
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, flippedFboId)
        glBlitFramebuffer(0, 0, width, height, 0, height, width, 0, GL_COLOR_BUFFER_BIT, GL_NEAREST)

        // 2. Async glReadPixels into current write PBO
        glBindFramebuffer(GL_READ_FRAMEBUFFER, flippedFboId)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pboIds[writePboIdx])
        glPixelStorei(GL_PACK_ALIGNMENT, 1)
        glReadPixels(0, 0, width, height, GL_RGB, GL_UNSIGNED_BYTE, 0L)

        var hasOutput = false
        if (pboPrimed) {
            // 3. Map previous frame's PBO (already completed on GPU)
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pboIds[readPboIdx])
            val mapped = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0L, byteCount.toLong(), GL_MAP_READ_BIT)
            if (mapped != null) {
                mapped.get(outRgbBuffer, 0, byteCount)
                glUnmapBuffer(GL_PIXEL_PACK_BUFFER)

                val changed = force || !hasPreviousFrame ||
                    Arrays.mismatch(previousRgbBuffer, 0, byteCount, outRgbBuffer, 0, byteCount) >= 0

                if (changed) {
                    System.arraycopy(outRgbBuffer, 0, previousRgbBuffer, 0, byteCount)
                    hasPreviousFrame = true
                    hasOutput = true
                }
            }
        }

        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
        glBindFramebuffer(GL_READ_FRAMEBUFFER, 0)
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)

        val tmp = writePboIdx
        writePboIdx = readPboIdx
        readPboIdx = tmp
        pboPrimed = true

        return hasOutput
    }

    fun destroy() {
        previousRgbBuffer = ByteArray(0)
        hasPreviousFrame = false
        pboPrimed = false

        glDeleteBuffers(pboIds)
        pboIds[0] = 0
        pboIds[1] = 0

        if (fboId != 0) {
            glDeleteFramebuffers(fboId)
            fboId = 0
        }
        if (colorTexId != 0) {
            glDeleteTextures(colorTexId)
            colorTexId = 0
        }
        if (flippedFboId != 0) {
            glDeleteFramebuffers(flippedFboId)
            flippedFboId = 0
        }
        if (flippedTexId != 0) {
            glDeleteTextures(flippedTexId)
            flippedTexId = 0
        }
    }
}
