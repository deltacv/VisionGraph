package org.deltacv.visiongraph.gui.compose.item

import imgui.ImGui
import imgui.ImVec2
import org.deltacv.visiongraph.gui.compose.property.Property
import org.deltacv.visiongraph.gui.compose.property.type.Text
import org.deltacv.mai18n.tr

data class ButtonItem(
    override val parent: ContainerItem,
    val text: Property<Text>,
    val onClick: () -> Unit
) : Item {
    override fun measure(): ImVec2 {
        val t = text.get()

        t.pushFont()
        val textSize = ImGui.calcTextSize(tr(t.string))
        t.popFont()

        val pad = ImGui.getStyle().framePadding

        return ImVec2(
            textSize.x + pad.x * 2f,
            textSize.y + pad.y * 2f
        )
    }

    override fun render() {
        val t = text.get()

        t.pushFont()

        if(ImGui.button(tr(t.string))) {
            onClick()
        }

        t.popFont()
    }
}

data class TextItem(
    override val parent: ContainerItem,
    val text: Property<Text>
) : Item {
    override fun measure(): ImVec2 {
        val t = text.get()

        t.pushFont()
        val size = ImVec2(
            ImGui.calcTextSize(tr(t.string)).x,
            ImGui.calcTextSize(tr(t.string)).y
        )
        t.popFont()

        return size
    }

    override fun render() {
        val t = text.get()

        t.pushFont()
        ImGui.text(tr(t.string))
        t.popFont()
    }
}

class NewLineItem(override val parent: ContainerItem) : Item {
    override fun measure() = ImVec2(0f, ImGui.getStyle().itemSpacing.y)

    override fun render() {
        ImGui.newLine()
    }
}

data class SpacerItem(
    override val parent: ContainerItem,
    val width: Float = 0f,
    val height: Float = 0f
) : Item {
    override fun measure() = ImVec2(width, height)

    override fun render() {
        ImGui.dummy(width, height)
    }
}

/**
 * Multi-line text item that wraps words to fit the parent's available width
 * and aligns each wrapped line according to [alignment].
 */
data class WrappedTextItem(
    override val parent: ContainerItem,
    val text: Property<Text>,
    val alignment: Double = 0.0
) : Item {
    private data class MeasuredLine(val text: String, val size: ImVec2)

    private fun computeLines(t: Text): List<MeasuredLine> {
        val maxWidth = (parent.measure()?.x ?: Float.MAX_VALUE).coerceAtLeast(1f)
        val rawText = tr(t.string)
        val result = mutableListOf<MeasuredLine>()

        t.pushFont()
        try {
            for (paragraph in rawText.split("\n")) {
                if (paragraph.isEmpty()) {
                    val emptySize = ImGui.calcTextSize(" ")
                    result.add(MeasuredLine("", ImVec2(0f, emptySize.y)))
                    continue
                }

                val words = paragraph.split(" ")
                var currentLine = StringBuilder()

                for (word in words) {
                    val candidate = if (currentLine.isEmpty()) word else "$currentLine $word"
                    val candidateSize = ImGui.calcTextSize(candidate)

                    if (currentLine.isNotEmpty() && candidateSize.x > maxWidth) {
                        val lineStr = currentLine.toString()
                        result.add(MeasuredLine(lineStr, ImGui.calcTextSize(lineStr)))
                        currentLine = StringBuilder(word)
                    } else {
                        currentLine = StringBuilder(candidate)
                    }
                }

                if (currentLine.isNotEmpty()) {
                    val lineStr = currentLine.toString()
                    result.add(MeasuredLine(lineStr, ImGui.calcTextSize(lineStr)))
                }
            }
        } finally {
            t.popFont()
        }

        return result
    }

    override fun measure(): ImVec2 {
        val lines = computeLines(text.get())
        if (lines.isEmpty()) return ImVec2(0f, 0f)

        val lineSpacing = ImGui.getStyle().itemSpacing.y
        var maxW = 0f
        var totalH = 0f
        for ((i, line) in lines.withIndex()) {
            maxW = maxOf(maxW, line.size.x)
            totalH += line.size.y
            if (i < lines.lastIndex) {
                totalH += lineSpacing
            }
        }
        return ImVec2(maxW, totalH)
    }

    override fun render() {
        val t = text.get()
        val lines = computeLines(t)
        if (lines.isEmpty()) return

        val parentWidth = parent.measure()?.x ?: 0f
        val startX = ImGui.getCursorPosX()

        t.pushFont()
        try {
            for (line in lines) {
                val offsetX = ((parentWidth - line.size.x) * alignment).coerceAtLeast(0.0).toFloat()
                ImGui.setCursorPosX(startX + offsetX)
                ImGui.textUnformatted(line.text)
            }
        } finally {
            t.popFont()
        }
    }
}



