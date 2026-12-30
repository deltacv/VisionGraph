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

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Lightweight synchronous tiered [ByteArray] pool (modeled after `MemoryPool`)
 * safe for use on the AWT EDT and WebSocket/worker threads without `runBlocking`.
 */
internal class SyncByteArrayPool(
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
