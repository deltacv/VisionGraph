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

package org.deltacv.visiongraph.editor.modal

import imgui.ImGui
import imgui.flag.ImGuiStyleVar
import imgui.flag.ImGuiWindowFlags
import org.deltacv.visiongraph.editor.NodeEditor
import org.deltacv.visiongraph.editor.menu.GuidedTourWindow
import org.deltacv.visiongraph.gui.Window
import org.deltacv.visiongraph.gui.compose.dsl.immediateCompose
import org.deltacv.visiongraph.gui.compose.property.type.Text
import org.deltacv.visiongraph.gui.font.Font
import org.deltacv.visiongraph.util.event.PaperEventHandler
import org.deltacv.visiongraph.util.flags

class IntroModalWindow(
    val nodeEditor: NodeEditor,
    chooseLanguage: Boolean = nodeEditor.visionGraph.setup.config.data.shouldAskForLang
) : Window() {
    override var title = "win_welcome"

    override val windowFlags = flags(
        ImGuiWindowFlags.NoResize,
        ImGuiWindowFlags.AlwaysAutoResize,
        ImGuiWindowFlags.NoMove,
        ImGuiWindowFlags.NoCollapse
    )

    private val monoFont = Font.find("jetbrains-mono", 28f)
    private val titleFont = Font.find("calcutta", 28f)

    override val modal = ModalMode.Modal(closeOnOutsideClick = false)

    val onDontShowAgainProject = PaperEventHandler("IntroModalWindow-OnDontShowAgainProject")
    val onDontShowAgainAlways = PaperEventHandler("IntroModalWindow-OnDontShowAgainAlways")

    var choosingLanguage = chooseLanguage

    override fun preDrawContents() {
        val style = ImGui.getStyle()
        val padX = (ImGui.getMainViewport().sizeX * 0.02f).coerceIn(14f, 28f)
        val padY = if (choosingLanguage) style.windowPaddingY else 14f
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, padX, padY)
    }

    override fun postDrawContents() {
        ImGui.popStyleVar()
    }

    override fun nextWindowSizeConstraints() = responsiveSizeConstraints(
        preferredMaxWidth = 940f,
        minWidth = 300f,
        widthFraction = 0.90f,
        heightFraction = 0.88f
    )

    private fun saveLanguageSelection(lang: String) {
        nodeEditor.visionGraph.changeLanguage(lang)
        choosingLanguage = false
        nodeEditor.visionGraph.config.save(
            nodeEditor.visionGraph.config.data.copy(
                lang = nodeEditor.visionGraph.currentLanguage.lang,
                shouldAskForLang = false
            )
        )
    }

    override fun drawContents() {
        immediateCompose(constrainedComposeSize()) {
            val bodyFontSize = (availableWidth * 0.022f).coerceIn(14f, 17f)
            val buttonFontSize = (availableWidth * 0.021f).coerceIn(14f, 16.5f)

            if (choosingLanguage) {
                wrappedText(Text("mis_welcomelanguage", monoFont, bodyFontSize), alignment = 0.5)
                spacer(height = 10f)

                flowRow(alignment = 0.5, spacing = 12.0, lineSpacing = 8.0) {
                    button(Text("lan_en", monoFont, buttonFontSize)) {
                        saveLanguageSelection("en")
                    }
                    button(Text("lan_es", monoFont, buttonFontSize)) {
                        saveLanguageSelection("es")
                    }
                }
            } else {
                spacer(height = 8f)
                visionGraphBanner(monoFont, titleFont)
                spacer(height = 14f)

                wrappedText(Text("mis_welcome1", monoFont, bodyFontSize), alignment = 0.5)
                wrappedText(Text("mis_welcome2", monoFont, bodyFontSize), alignment = 0.5)
                wrappedText(Text("mis_welcome3", monoFont, bodyFontSize), alignment = 0.5)
                wrappedText(Text("mis_welcome4", monoFont, bodyFontSize), alignment = 0.5)

                spacer(height = 10f)

                wrappedText(Text("mis_welcome5", monoFont, bodyFontSize), alignment = 0.5)

                spacer(height = 14f)

                flowRow(alignment = 0.5, spacing = 10.0, lineSpacing = 8.0) {
                    button(Text("mis_gotit", monoFont, buttonFontSize)) {
                        delete()
                    }
                    button(Text("mis_dontshow_project", monoFont, buttonFontSize)) {
                        onDontShowAgainProject.run()
                        delete()
                    }
                    button(Text("mis_dontshow_always", monoFont, buttonFontSize)) {
                        onDontShowAgainAlways.run()
                        delete()
                    }
                    button(Text("mis_guidedtour", monoFont, buttonFontSize)) {
                        GuidedTourWindow(nodeEditor).enable()
                        delete()
                    }
                }

                spacer(height = 6f)
            }
        }
    }
}



