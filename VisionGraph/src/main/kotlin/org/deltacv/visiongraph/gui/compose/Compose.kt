package org.deltacv.visiongraph.gui.compose

import imgui.ImVec2
import org.deltacv.visiongraph.gui.compose.item.ContainerItem
import org.deltacv.visiongraph.gui.compose.item.Item

class Compose(val availableSize: ImVec2) : ContainerItem {
    private val _children = mutableListOf<Item>()
    private var layoutWidth: Float? = null

    fun add(item: Item) {
        _children.add(item)
    }

    fun renderAll() {
        val maxChildWidth = spatialChildren.maxOfOrNull { it.measure()?.x ?: 0f } ?: 0f
        layoutWidth = if (maxChildWidth > 0f) maxChildWidth.coerceAtMost(availableSize.x) else availableSize.x
        try {
            render()
            postRender()
        } finally {
            layoutWidth = null
        }
    }

    override fun measure() = ImVec2(layoutWidth ?: availableSize.x, availableSize.y)

    override val parent = this
    override val children get() = _children as List<Item>
}



