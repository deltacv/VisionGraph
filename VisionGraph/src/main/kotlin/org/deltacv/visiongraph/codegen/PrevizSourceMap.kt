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

package org.deltacv.visiongraph.codegen

data class PrevizBuildResult(
    val source: String,
    val lineToNodeId: Map<Int, Int>
)

/**
 * Strips `@vg:node:begin:<id>` / `@vg:node:end:<id>` marker lines from resolved
 * previz source code and builds a 1-based `lineNumber -> nodeId` map.
 */
object PrevizSourceMap {

    private val BEGIN_REGEX = Regex("""^//\s*@vg:node:begin:(-?\d+)$""")
    private val END_REGEX = Regex("""^//\s*@vg:node:end:(-?\d+)$""")

    fun extract(rawSource: String): PrevizBuildResult {
        val clean = StringBuilder(rawSource.length)
        val lineToNodeId = HashMap<Int, Int>()
        val nodeStack = ArrayDeque<Int>()

        var outLine = 1
        var firstEmitted = true

        for (line in rawSource.lineSequence()) {
            val trimmed = line.trim()
            val beginMatch = BEGIN_REGEX.matchEntire(trimmed)
            if (beginMatch != null) {
                val id = beginMatch.groupValues[1].toIntOrNull()
                if (id != null) nodeStack.addLast(id)
                continue
            }

            val endMatch = END_REGEX.matchEntire(trimmed)
            if (endMatch != null) {
                val id = endMatch.groupValues[1].toIntOrNull()
                if (id != null && nodeStack.isNotEmpty()) {
                    if (nodeStack.last() == id) {
                        nodeStack.removeLast()
                    } else {
                        val idx = nodeStack.lastIndexOf(id)
                        if (idx >= 0) nodeStack.removeAt(idx)
                    }
                }
                continue
            }

            if (!firstEmitted) {
                clean.append('\n')
            }
            firstEmitted = false
            clean.append(line)

            if (nodeStack.isNotEmpty()) {
                lineToNodeId[outLine] = nodeStack.last()
            }
            outLine++
        }

        return PrevizBuildResult(
            source = clean.toString().trim(),
            lineToNodeId = lineToNodeId
        )
    }
}
