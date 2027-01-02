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

import imgui.ImColor
import imgui.ImGui
import imgui.ImVec2
import imgui.flag.ImGuiCol
import imgui.flag.ImGuiInputTextFlags
import imgui.flag.ImGuiWindowFlags
import imgui.type.ImString
import org.deltacv.visiongraph.node.Node
import org.deltacv.visiongraph.util.flags
import kotlin.math.max
import kotlin.math.min

/**
 * Persistent previz runtime error display:
 * - When [targetNode] is present, renders as an anchored red bubble pointing to that node.
 * - When [targetNode] is null, renders as a persistent bottom-center red error toast.
 * Supports expanding to inspect/copy the full stack trace and manual dismissal.
 */
class PrevizErrorWindow(
    val errorTitle: String,
    val summary: String,
    val stackTrace: String,
    val targetNode: Node<*>? = null
) : Window() {

    override var title = "previz_error"
    override val isCloseable = false

    override val windowFlags = flags(
        ImGuiWindowFlags.NoTitleBar,
        ImGuiWindowFlags.NoResize,
        ImGuiWindowFlags.NoMove,
        ImGuiWindowFlags.NoCollapse,
        ImGuiWindowFlags.AlwaysAutoResize
    )

    override fun onEnable() {
        super.onEnable()
        for (window in idContainer.inmutable) {
            if (window is PrevizErrorWindow && window != this) {
                window.delete()
            }
        }
    }

    override fun draw() {
        ImGui.pushStyleColor(ImGuiCol.WindowBg, 58, 18, 22, 242)
        ImGui.pushStyleColor(ImGuiCol.Border, 239, 68, 68, 255)
        ImGui.pushStyleVar(imgui.flag.ImGuiStyleVar.WindowBorderSize, 1.5f)
        ImGui.pushStyleVar(imgui.flag.ImGuiStyleVar.WindowRounding, 8f)
        try {
            super.draw()
        } finally {
            ImGui.popStyleVar(2)
            ImGui.popStyleColor(2)
        }
    }

    override fun drawContents() {
        val viewport = ImGui.getMainViewport()
        val node = targetNode?.takeIf { it.isEnabled }
        var isOffScreen = false

        if (node != null) {
            val nodePos = node.screenPosition
            val winSize = size
            val hasMeasuredSize = winSize.x > 10f && winSize.y > 10f
            val bubbleW = if (hasMeasuredSize) winSize.x else 280f
            val bubbleH = if (hasMeasuredSize) winSize.y else 72f

            val nodeCenterX = nodePos.x + node.size.x * 0.5f
            val nodeCenterY = nodePos.y + node.size.y * 0.5f

            val isOffLeft = nodePos.x + node.size.x < 12f
            val isOffRight = nodePos.x > viewport.sizeX - 12f
            val isOffTop = nodePos.y + node.size.y < 12f
            val isOffBottom = nodePos.y > viewport.sizeY - 12f
            isOffScreen = isOffLeft || isOffRight || isOffTop || isOffBottom

            val maxBubbleX = max(16f, viewport.sizeX - bubbleW - 16f)
            val maxBubbleY = max(16f, viewport.sizeY - bubbleH - 16f)

            val clampedX: Float
            val clampedY: Float
            val arrowDir: Int // 0 = down, 1 = up, 2 = left, 3 = right

            when {
                isOffLeft -> {
                    clampedX = 16f
                    clampedY = (nodeCenterY - bubbleH * 0.5f).coerceIn(16f, maxBubbleY)
                    arrowDir = 2
                }
                isOffRight -> {
                    clampedX = maxBubbleX
                    clampedY = (nodeCenterY - bubbleH * 0.5f).coerceIn(16f, maxBubbleY)
                    arrowDir = 3
                }
                isOffTop -> {
                    clampedX = (nodeCenterX - bubbleW * 0.5f).coerceIn(16f, maxBubbleX)
                    clampedY = 16f
                    arrowDir = 1
                }
                isOffBottom -> {
                    clampedX = (nodeCenterX - bubbleW * 0.5f).coerceIn(16f, maxBubbleX)
                    clampedY = maxBubbleY
                    arrowDir = 0
                }
                else -> {
                    val rawX = nodeCenterX - bubbleW * 0.5f
                    val rawY = nodePos.y - bubbleH - 14f
                    clampedX = rawX.coerceIn(16f, maxBubbleX)
                    if (rawY < 16f) {
                        clampedY = (nodePos.y + node.size.y + 14f).coerceIn(16f, maxBubbleY)
                        arrowDir = 1
                    } else {
                        clampedY = rawY
                        arrowDir = 0
                    }
                }
            }

            position = ImVec2(clampedX, clampedY)

            if (hasMeasuredSize && bubbleW >= 32f && bubbleH >= 32f) {
                val drawList = ImGui.getWindowDrawList()
                drawList.pushClipRectFullScreen()
                val redCol = ImColor.rgba(239, 68, 68, 245)

                when (arrowDir) {
                    0 -> { // pointing down
                        val minX = clampedX + 16f
                        val maxX = max(minX, clampedX + bubbleW - 16f)
                        val targetX = nodeCenterX.coerceIn(minX, maxX)
                        val baseY = clampedY + bubbleH
                        drawList.addTriangleFilled(
                            targetX - 7f, baseY,
                            targetX + 7f, baseY,
                            targetX, baseY + 10f,
                            redCol
                        )
                    }
                    1 -> { // pointing up
                        val minX = clampedX + 16f
                        val maxX = max(minX, clampedX + bubbleW - 16f)
                        val targetX = nodeCenterX.coerceIn(minX, maxX)
                        drawList.addTriangleFilled(
                            targetX - 7f, clampedY,
                            targetX + 7f, clampedY,
                            targetX, clampedY - 10f,
                            redCol
                        )
                    }
                    2 -> { // pointing left
                        val minY = clampedY + 16f
                        val maxY = max(minY, clampedY + bubbleH - 16f)
                        val targetY = nodeCenterY.coerceIn(minY, maxY)
                        drawList.addTriangleFilled(
                            clampedX, targetY - 7f,
                            clampedX, targetY + 7f,
                            clampedX - 10f, targetY,
                            redCol
                        )
                    }
                    else -> { // pointing right
                        val minY = clampedY + 16f
                        val maxY = max(minY, clampedY + bubbleH - 16f)
                        val targetY = nodeCenterY.coerceIn(minY, maxY)
                        val rightX = clampedX + bubbleW
                        drawList.addTriangleFilled(
                            rightX, targetY - 7f,
                            rightX, targetY + 7f,
                            rightX + 10f, targetY,
                            redCol
                        )
                    }
                }
                drawList.popClipRect()
            }
        } else {
            val winSize = size
            val w = max(winSize.x, 280f)
            val h = max(winSize.y, 56f)
            position = ImVec2(
                viewport.centerX - w * 0.5f,
                viewport.sizeY - h - 24f
            )
        }

        // Header row: title + Details (modal) + Close
        ImGui.pushStyleColor(ImGuiCol.Text, 252, 165, 165, 255)
        ImGui.text("[!] $errorTitle")
        ImGui.popStyleColor()

        ImGui.sameLine()
        if (stackTrace.isNotBlank()) {
            if (ImGui.smallButton("Details")) {
                PrevizErrorDetailsModal(
                    errorTitle = errorTitle,
                    summary = summary,
                    stackTrace = stackTrace
                ).enable()
            }
            ImGui.sameLine()
        }
        if (ImGui.smallButton("Close")) {
            delete()
            return
        }

        // Condense to header pill when node is completely off-screen; show summary when visible
        if (!isOffScreen) {
            ImGui.pushTextWrapPos(ImGui.getCursorPosX() + 360f)
            ImGui.pushStyleColor(ImGuiCol.Text, 244, 244, 245, 255)
            ImGui.textUnformatted(summary)
            ImGui.popStyleColor()
            ImGui.popTextWrapPos()
        }
    }
}

private class PrevizErrorDetailsModal(
    val errorTitle: String,
    val summary: String,
    val stackTrace: String
) : Window() {

    override var title = errorTitle
    override val modal: ModalMode = ModalMode.Modal()
    override val isCloseable = true

    override val windowFlags = flags(
        ImGuiWindowFlags.NoResize,
        ImGuiWindowFlags.NoCollapse,
        ImGuiWindowFlags.NoMove
    )

    private val traceBuffer = ImString(stackTrace, max(4096, stackTrace.length + 128))
    private var copied = false

    override fun draw() {
        val viewport = ImGui.getMainViewport()
        val modalW = min(680f, max(320f, viewport.sizeX - 48f))
        val modalH = min(440f, max(240f, viewport.sizeY - 48f))
        size = ImVec2(modalW, modalH)
        position = ImVec2(
            viewport.centerX - modalW * 0.5f,
            viewport.centerY - modalH * 0.5f
        )
        super.draw()
    }

    override fun drawContents() {
        val availW = ImGui.getContentRegionAvailX().coerceAtLeast(200f)

        ImGui.pushStyleColor(ImGuiCol.Text, 252, 165, 165, 255)
        ImGui.pushTextWrapPos(ImGui.getCursorPosX() + availW)
        ImGui.textUnformatted(summary)
        ImGui.popTextWrapPos()
        ImGui.popStyleColor()

        ImGui.spacing()

        val footerH = ImGui.getFrameHeightWithSpacing() + 8f
        val traceH = (ImGui.getContentRegionAvailY() - footerH).coerceAtLeast(100f)

        ImGui.inputTextMultiline(
            "##previz_modal_trace_$id",
            traceBuffer,
            availW,
            traceH,
            ImGuiInputTextFlags.ReadOnly
        )

        ImGui.spacing()
        if (ImGui.button(if (copied) "Copied!" else "Copy Stack Trace")) {
            ImGui.setClipboardText(stackTrace)
            copied = true
        }
        ImGui.sameLine()
        if (ImGui.button("Close")) {
            delete()
        }
    }
}
