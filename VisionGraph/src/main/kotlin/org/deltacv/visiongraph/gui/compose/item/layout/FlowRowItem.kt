package org.deltacv.visiongraph.gui.compose.item.layout

import imgui.ImGui
import imgui.ImVec2
import org.deltacv.visiongraph.gui.compose.item.ContainerItem
import org.deltacv.visiongraph.gui.compose.item.Item

/**
 * Horizontal layout container that wraps children onto new lines when they exceed
 * the parent's available width, aligning each line according to [alignment].
 */
data class FlowRowItem(
    override val parent: ContainerItem,
    override val children: List<Item>,
    val alignment: Double = 0.5,
    val spacing: Double = 8.0,
    val lineSpacing: Double = 6.0
) : ContainerItem {

    private data class Line(
        val items: List<Item>,
        val width: Float,
        val height: Float
    )

    private fun computeLines(): List<Line> {
        val maxWidth = (parent.measure()?.x ?: Float.MAX_VALUE).coerceAtLeast(1f)
        val lines = mutableListOf<Line>()
        var currentItems = mutableListOf<Item>()
        var currentWidth = 0f
        var currentHeight = 0f

        for (child in spatialChildren) {
            val childSize = child.measure() ?: continue
            val addedWidth = if (currentItems.isEmpty()) childSize.x else spacing.toFloat() + childSize.x

            if (currentItems.isNotEmpty() && currentWidth + addedWidth > maxWidth) {
                lines.add(Line(currentItems, currentWidth, currentHeight))
                currentItems = mutableListOf(child)
                currentWidth = childSize.x
                currentHeight = childSize.y
            } else {
                currentItems.add(child)
                currentWidth += addedWidth
                currentHeight = maxOf(currentHeight, childSize.y)
            }
        }

        if (currentItems.isNotEmpty()) {
            lines.add(Line(currentItems, currentWidth, currentHeight))
        }

        return lines
    }

    override fun measure(): ImVec2 {
        val lines = computeLines()
        if (lines.isEmpty()) return ImVec2(0f, 0f)

        var maxW = 0f
        var totalH = 0f
        for ((i, line) in lines.withIndex()) {
            maxW = maxOf(maxW, line.width)
            totalH += line.height
            if (i < lines.lastIndex) {
                totalH += lineSpacing.toFloat()
            }
        }
        return ImVec2(maxW, totalH)
    }

    override fun render() {
        for (child in actionChildren) {
            child.render()
        }

        val lines = computeLines()
        if (lines.isEmpty()) return

        val parentWidth = parent.measure()?.x ?: 0f
        val startScreen = ImGui.getCursorScreenPos()
        var yOffset = 0f

        for ((lineIdx, line) in lines.withIndex()) {
            val offsetX = ((parentWidth - line.width) * alignment).coerceAtLeast(0.0).toFloat()
            ImGui.setCursorScreenPos(startScreen.x + offsetX, startScreen.y + yOffset)

            for ((i, child) in line.items.withIndex()) {
                child.render()
                if (i < line.items.lastIndex) {
                    ImGui.sameLine(0f, spacing.toFloat())
                }
            }

            yOffset += line.height
            if (lineIdx < lines.lastIndex) {
                yOffset += lineSpacing.toFloat()
            }
        }

        ImGui.setCursorScreenPos(startScreen.x, startScreen.y + yOffset)
    }
}
