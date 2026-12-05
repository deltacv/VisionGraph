package org.deltacv.visiongraph.editor.modal

import imgui.ImGui
import imgui.flag.ImGuiStyleVar
import imgui.flag.ImGuiWindowFlags
import org.deltacv.mai18n.tr
import org.deltacv.visiongraph.BuildInfo
import org.deltacv.visiongraph.gui.Window
import org.deltacv.visiongraph.gui.compose.dsl.immediateCompose
import org.deltacv.visiongraph.gui.compose.property.type.Text
import org.deltacv.visiongraph.gui.font.Font
import org.deltacv.visiongraph.gui.util.ARCH
import org.deltacv.visiongraph.gui.util.OS
import org.deltacv.visiongraph.gui.util.getMemoryUsageMB
import org.deltacv.visiongraph.id.container.IdContext
import org.deltacv.visiongraph.util.flags

class AboutModalWindow : Window() {
    override var title = "win_about"

    private val monoFont by Font.findLazy("jetbrains-mono", 28f)
    private val titleFont by Font.findLazy("calcutta", 28f)

    override val windowFlags = flags(
        ImGuiWindowFlags.NoResize,
        ImGuiWindowFlags.AlwaysAutoResize,
        ImGuiWindowFlags.NoMove,
        ImGuiWindowFlags.NoCollapse
    )

    override val modal = ModalMode.Modal()

    override fun preDrawContents() {
        val padX = (ImGui.getMainViewport().sizeX * 0.02f).coerceIn(14f, 28f)
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, padX, 18f)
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

    override fun drawContents() {
        immediateCompose(constrainedComposeSize()) {
            val bodyFontSize = (availableWidth * 0.022f).coerceIn(14f, 17f)
            val buttonFontSize = (availableWidth * 0.021f).coerceIn(14f, 16.5f)

            spacer(height = 8f)
            visionGraphBanner(monoFont, titleFont)
            spacer(height = 14f)

            wrappedText(
                Text(tr("win_about_version", BuildInfo.VERSION_STRING, BuildInfo.BUILD_DATE), monoFont, bodyFontSize),
                alignment = 0.5
            )
            wrappedText(
                Text(if (BuildInfo.IS_DEV) "win_about_devbuild" else "win_about_stablebuild", monoFont, bodyFontSize),
                alignment = 0.5
            )

            spacer(height = 10f)

            val osVersion = System.getProperty("os.version")
            val elementCount = IdContext.local.all().sumOf { it.inmutable.size }

            wrappedText(
                Text(
                    tr("win_about_systemdetails", OS, osVersion, ARCH, System.getProperty("java.version"), System.getProperty("java.vendor")),
                    monoFont,
                    bodyFontSize
                ),
                alignment = 0.5
            )
            wrappedText(
                Text(tr("win_about_memusage", getMemoryUsageMB(), elementCount), monoFont, bodyFontSize),
                alignment = 0.5
            )

            spacer(height = 14f)

            flowRow(alignment = 0.5, spacing = 10.0, lineSpacing = 8.0) {
                button(Text("mis_gotit", monoFont, buttonFontSize)) {
                    delete()
                }
            }

            spacer(height = 6f)
        }
    }
}



