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

package org.deltacv.visiongraph.engine

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.nio.ByteBuffer

class ByteMessagesTest : FunSpec({

    test("toBytes round-trips tag, id, offset, length, and payload") {
        val tag = ByteMessageTag.fromString("remote-ui")
        val payload = byteArrayOf(1, 2, 3, 4, 5)

        val encoded = ByteMessages.toBytes(tag, 42, payload)

        ByteMessageTag(ByteMessages.tagFromBytes(encoded)) shouldBe tag
        ByteMessages.idFromBytes(encoded) shouldBe 42
        ByteMessages.messageOffsetFromBytes(encoded) shouldBe ByteMessages.headerSize(tag)
        ByteMessages.messageLengthFromBytes(encoded) shouldBe payload.size
        ByteMessages.messageFromBytes(encoded) shouldBe payload
    }

    test("writeHeader writes header into existing buffer for zero-copy framing") {
        val tag = ByteMessageTag.fromString("frame")
        val payload = byteArrayOf(10, 20, 30)
        val headerSize = ByteMessages.headerSize(tag)
        val packet = ByteArray(headerSize + payload.size)

        ByteMessages.writeHeader(tag, 99, payload.size, ByteBuffer.wrap(packet))
        System.arraycopy(payload, 0, packet, headerSize, payload.size)

        ByteMessageTag(ByteMessages.tagFromBytes(packet)) shouldBe tag
        ByteMessages.idFromBytes(packet) shouldBe 99
        ByteMessages.messageLengthFromBytes(packet) shouldBe payload.size

        val out = ByteArray(payload.size)
        ByteMessages.messageFromBytes(packet, out)
        out shouldBe payload
    }

    test("messageFromBytes into undersized target throws IllegalArgumentException") {
        val packet = ByteMessages.toBytes(ByteMessageTag.fromString("t"), 1, byteArrayOf(1, 2, 3, 4))
        shouldThrow<IllegalArgumentException> {
            ByteMessages.messageFromBytes(packet, ByteArray(2))
        }
    }

    test("ByteMessageTag equality and hashCode depend on content") {
        val a = ByteMessageTag.fromString("previz")
        val b = ByteMessageTag.fromString("previz")
        val c = ByteMessageTag.fromString("other")

        a shouldBe b
        a.hashCode() shouldBe b.hashCode()
        a shouldNotBe c
    }
})
