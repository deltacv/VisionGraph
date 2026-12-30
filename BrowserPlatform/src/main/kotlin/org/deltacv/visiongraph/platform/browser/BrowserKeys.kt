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

package org.deltacv.visiongraph.platform.browser

import imgui.flag.ImGuiKey
import org.deltacv.visiongraph.platform.PlatformKeys

object BrowserKeys : PlatformKeys {

    override val ArrowUp = 1001
    override val ArrowDown = 1002
    override val ArrowLeft = 1003
    override val ArrowRight = 1004

    override val Escape = 1005
    override val Spacebar = 1006
    override val Delete = 1007

    override val LeftShift = 1008
    override val RightShift = 1009

    override val LeftControl = 1010
    override val RightControl = 1011

    override val LeftSuper = 1012
    override val RightSuper = 1013

    override val NativeLeftSuper = LeftControl
    override val NativeRightSuper = RightControl

    override val Z = 1014
    override val Y = 1015
    override val X = 1016
    override val C = 1017
    override val V = 1018

    private val domCodeToPlatformKey = mapOf(
        "ArrowUp" to ArrowUp,
        "ArrowDown" to ArrowDown,
        "ArrowLeft" to ArrowLeft,
        "ArrowRight" to ArrowRight,
        "Escape" to Escape,
        "Space" to Spacebar,
        "Delete" to Delete,
        "Backspace" to Delete,
        "ShiftLeft" to LeftShift,
        "ShiftRight" to RightShift,
        "ControlLeft" to LeftControl,
        "ControlRight" to RightControl,
        "MetaLeft" to LeftSuper,
        "MetaRight" to RightSuper,
        "KeyZ" to Z,
        "KeyY" to Y,
        "KeyX" to X,
        "KeyC" to C,
        "KeyV" to V
    )

    private val domCodeToImGuiKey = mapOf(
        "Tab" to ImGuiKey.Tab,
        "ArrowLeft" to ImGuiKey.LeftArrow,
        "ArrowRight" to ImGuiKey.RightArrow,
        "ArrowUp" to ImGuiKey.UpArrow,
        "ArrowDown" to ImGuiKey.DownArrow,
        "PageUp" to ImGuiKey.PageUp,
        "PageDown" to ImGuiKey.PageDown,
        "Home" to ImGuiKey.Home,
        "End" to ImGuiKey.End,
        "Insert" to ImGuiKey.Insert,
        "Delete" to ImGuiKey.Delete,
        "Backspace" to ImGuiKey.Backspace,
        "Space" to ImGuiKey.Space,
        "Enter" to ImGuiKey.Enter,
        "NumpadEnter" to ImGuiKey.KeypadEnter,
        "Escape" to ImGuiKey.Escape,
        "ControlLeft" to ImGuiKey.LeftCtrl,
        "ShiftLeft" to ImGuiKey.LeftShift,
        "AltLeft" to ImGuiKey.LeftAlt,
        "MetaLeft" to ImGuiKey.LeftSuper,
        "ControlRight" to ImGuiKey.RightCtrl,
        "ShiftRight" to ImGuiKey.RightShift,
        "AltRight" to ImGuiKey.RightAlt,
        "MetaRight" to ImGuiKey.RightSuper,
        "KeyA" to ImGuiKey.A,
        "KeyB" to ImGuiKey.B,
        "KeyC" to ImGuiKey.C,
        "KeyD" to ImGuiKey.D,
        "KeyE" to ImGuiKey.E,
        "KeyF" to ImGuiKey.F,
        "KeyG" to ImGuiKey.G,
        "KeyH" to ImGuiKey.H,
        "KeyI" to ImGuiKey.I,
        "KeyJ" to ImGuiKey.J,
        "KeyK" to ImGuiKey.K,
        "KeyL" to ImGuiKey.L,
        "KeyM" to ImGuiKey.M,
        "KeyN" to ImGuiKey.N,
        "KeyO" to ImGuiKey.O,
        "KeyP" to ImGuiKey.P,
        "KeyQ" to ImGuiKey.Q,
        "KeyR" to ImGuiKey.R,
        "KeyS" to ImGuiKey.S,
        "KeyT" to ImGuiKey.T,
        "KeyU" to ImGuiKey.U,
        "KeyV" to ImGuiKey.V,
        "KeyW" to ImGuiKey.W,
        "KeyX" to ImGuiKey.X,
        "KeyY" to ImGuiKey.Y,
        "KeyZ" to ImGuiKey.Z,
        "Digit0" to ImGuiKey._0,
        "Digit1" to ImGuiKey._1,
        "Digit2" to ImGuiKey._2,
        "Digit3" to ImGuiKey._3,
        "Digit4" to ImGuiKey._4,
        "Digit5" to ImGuiKey._5,
        "Digit6" to ImGuiKey._6,
        "Digit7" to ImGuiKey._7,
        "Digit8" to ImGuiKey._8,
        "Digit9" to ImGuiKey._9,
        "F1" to ImGuiKey.F1,
        "F2" to ImGuiKey.F2,
        "F3" to ImGuiKey.F3,
        "F4" to ImGuiKey.F4,
        "F5" to ImGuiKey.F5,
        "F6" to ImGuiKey.F6,
        "F7" to ImGuiKey.F7,
        "F8" to ImGuiKey.F8,
        "F9" to ImGuiKey.F9,
        "F10" to ImGuiKey.F10,
        "F11" to ImGuiKey.F11,
        "F12" to ImGuiKey.F12
    )

    fun toPlatformKey(domCode: String): Int? = domCodeToPlatformKey[domCode]

    fun toImGuiKey(domCode: String): Int? = domCodeToImGuiKey[domCode]
}
