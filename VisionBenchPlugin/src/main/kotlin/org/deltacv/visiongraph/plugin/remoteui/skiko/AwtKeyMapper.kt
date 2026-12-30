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

import java.awt.event.KeyEvent

internal fun awtKeyToDomCode(e: KeyEvent): String? = when (e.keyCode) {
    KeyEvent.VK_TAB -> "Tab"
    KeyEvent.VK_LEFT -> "ArrowLeft"
    KeyEvent.VK_RIGHT -> "ArrowRight"
    KeyEvent.VK_UP -> "ArrowUp"
    KeyEvent.VK_DOWN -> "ArrowDown"
    KeyEvent.VK_PAGE_UP -> "PageUp"
    KeyEvent.VK_PAGE_DOWN -> "PageDown"
    KeyEvent.VK_HOME -> "Home"
    KeyEvent.VK_END -> "End"
    KeyEvent.VK_INSERT -> "Insert"
    KeyEvent.VK_DELETE -> "Delete"
    KeyEvent.VK_BACK_SPACE -> "Backspace"
    KeyEvent.VK_SPACE -> "Space"
    KeyEvent.VK_ENTER -> if (e.keyLocation == KeyEvent.KEY_LOCATION_NUMPAD) "NumpadEnter" else "Enter"
    KeyEvent.VK_ESCAPE -> "Escape"
    KeyEvent.VK_CONTROL -> if (e.keyLocation == KeyEvent.KEY_LOCATION_RIGHT) "ControlRight" else "ControlLeft"
    KeyEvent.VK_SHIFT -> if (e.keyLocation == KeyEvent.KEY_LOCATION_RIGHT) "ShiftRight" else "ShiftLeft"
    KeyEvent.VK_ALT -> if (e.keyLocation == KeyEvent.KEY_LOCATION_RIGHT) "AltRight" else "AltLeft"
    KeyEvent.VK_META -> if (e.keyLocation == KeyEvent.KEY_LOCATION_RIGHT) "MetaRight" else "MetaLeft"
    in KeyEvent.VK_A..KeyEvent.VK_Z -> "Key${('A'.code + (e.keyCode - KeyEvent.VK_A)).toChar()}"
    in KeyEvent.VK_0..KeyEvent.VK_9 -> "Digit${e.keyCode - KeyEvent.VK_0}"
    in KeyEvent.VK_F1..KeyEvent.VK_F12 -> "F${(e.keyCode - KeyEvent.VK_F1) + 1}"
    else -> null
}
