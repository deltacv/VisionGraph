package org.deltacv.visiongraph.gui.compose.property.type

import org.deltacv.visiongraph.gui.font.Font

data class Text(
    val string: String,
    val font: Font? = null,
    val fontSize: Float? = null
) : PropertyType {
    internal fun pushFont() {
        font?.push(fontSize ?: font.size)
    }

    internal fun popFont() {
        font?.pop()
    }
}



