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

package org.deltacv.visiongraph.gui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class TableTest : FunSpec({

    test("returns 0 when there are no cells") {
        Table.computeColumnCount(
            cellWidths = emptyList(),
            cellCount = 0,
            availableWidth = 1000f,
            cellPaddingX = 20f
        ) shouldBe 0
    }

    test("adapts column count to available width and widest cell with padding") {
        val widths = listOf(130f, 130f, 200f, 170f, 300f, 160f, 170f, 150f)
        // Required per column = 300 + 2 * 20 = 340
        Table.computeColumnCount(widths, widths.size, availableWidth = 865f, cellPaddingX = 20f) shouldBe 2
        Table.computeColumnCount(widths, widths.size, availableWidth = 1020f, cellPaddingX = 20f) shouldBe 3
        Table.computeColumnCount(widths, widths.size, availableWidth = 1880f, cellPaddingX = 20f) shouldBe 5
    }

    test("expands beyond 4 columns on wide screens and clamps to cellCount") {
        val widths = listOf(150f, 160f, 170f, 150f, 160f, 170f)
        // Required per column = 170 + 40 = 210 -> 1880 / 210 = 8, clamped to 6
        Table.computeColumnCount(widths, widths.size, availableWidth = 1880f, cellPaddingX = 20f) shouldBe 6
    }

    test("clamps to at least 1 column when available width is smaller than a single cell") {
        val widths = listOf(300f, 150f)
        Table.computeColumnCount(widths, widths.size, availableWidth = 250f, cellPaddingX = 20f) shouldBe 1
        Table.computeColumnCount(widths, widths.size, availableWidth = 0f, cellPaddingX = 20f) shouldBe 1
    }

    test("respects explicit maxColumns cap") {
        val widths = listOf(100f, 100f, 100f, 100f, 100f)
        Table.computeColumnCount(
            cellWidths = widths,
            cellCount = widths.size,
            availableWidth = 2000f,
            cellPaddingX = 20f,
            maxColumns = 3
        ) shouldBe 3
    }
})
