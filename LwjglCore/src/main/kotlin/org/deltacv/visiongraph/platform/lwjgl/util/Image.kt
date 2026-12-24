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

package org.deltacv.visiongraph.platform.lwjgl.util

import org.lwjgl.stb.STBImage.*
import org.lwjgl.system.MemoryStack
import java.nio.ByteBuffer

fun loadImageFromResource(resourcePath: String): ImageData {
    val imgBuffer = try {
        IoUtil.ioResourceToByteBuffer(resourcePath, 8 * 1024)
    } catch(e: Exception) {
        throw RuntimeException("Exception while loading image $resourcePath", e)
    }

    var image: ImageData? = null

    MemoryStack.stackPush().use {
        val comp = it.mallocInt(1)
        val w = it.mallocInt(1)
        val h = it.mallocInt(1)

        val img = stbi_load_from_memory(imgBuffer, w, h, comp, 4)
            ?: throw RuntimeException("Failed to load image $resourcePath due to ${stbi_failure_reason()}")

        image = ImageData(img, w.get(), h.get())
    }

    return image!!
}

data class ImageData(val buffer: ByteBuffer, val width: Int, val height: Int)



