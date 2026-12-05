package org.deltacv.visiongraph.editor.modal

import imgui.ImGui
import imgui.ImVec2
import org.deltacv.visiongraph.gui.Window
import org.deltacv.visiongraph.gui.compose.dsl.ComposeCtx
import org.deltacv.visiongraph.gui.compose.property.type.Text
import org.deltacv.visiongraph.gui.font.Font
import org.deltacv.visiongraph.io.resourceToString

private val fullBannerText by lazy {
    resourceToString("/ico/ico_ezv.txt")
        .lines()
        .joinToString("\n") { it.trimEnd() }
}
internal val compactLogoText by lazy { resourceToString("/ico/ico_ezv_logo.txt") }

/**
 * Computes the available Compose area inside a [Window] constrained by [Window.nextWindowSizeConstraints].
 */
fun Window.constrainedComposeSize(minWidth: Float = 220f): ImVec2 {
    val maxWidth = nextWindowSizeConstraints()?.second?.x ?: ImGui.getMainViewport().sizeX
    val style = ImGui.getStyle()
    val composeWidth = (maxWidth - style.windowPaddingX * 2f - style.scrollbarSize).coerceAtLeast(minWidth)
    return ImVec2(composeWidth, ImGui.getContentRegionAvail().y)
}

/**
 * Renders the VisionGraph ASCII banner scaled to fit [ComposeCtx.availableWidth],
 * falling back to the compact ASCII logo or title text on narrow viewports.
 */
fun ComposeCtx.visionGraphBanner(
    asciiFont: Font,
    fallbackTitleFont: Font,
    fallbackTitle: String = "VisionGraph"
) {
    val safeWidth = availableWidth.coerceAtLeast(1f)
    val fullBannerBaseWidth = asciiFont.use(asciiFont.size) { ImGui.calcTextSize(fullBannerText).x }
    var fitBannerSize = ((safeWidth / fullBannerBaseWidth) * asciiFont.size).coerceAtMost(11.5f)

    if (fitBannerSize >= 10.0f) {
        val actualWidth = asciiFont.use(fitBannerSize) { ImGui.calcTextSize(fullBannerText).x }
        if (actualWidth > safeWidth) {
            fitBannerSize *= (safeWidth / actualWidth)
        }
        if (fitBannerSize >= 10.0f) {
            alignedText(Text(fullBannerText, asciiFont, fitBannerSize), 0.5)
            return
        }
    }

    val logoBaseWidth = asciiFont.use(asciiFont.size) { ImGui.calcTextSize(compactLogoText).x }
    var fitLogoSize = ((availableWidth * 0.45f / logoBaseWidth) * asciiFont.size).coerceIn(11f, 16f)
    val logoRenderedWidth = asciiFont.use(fitLogoSize) { ImGui.calcTextSize(compactLogoText).x }
    if (logoRenderedWidth > safeWidth) {
        fitLogoSize *= (safeWidth / logoRenderedWidth)
    }

    if (fitLogoSize >= 8f) {
        alignedText(Text(compactLogoText, asciiFont, fitLogoSize), 0.5)
    } else {
        wrappedText(
            Text(fallbackTitle, fallbackTitleFont, (availableWidth * 0.08f).coerceIn(20f, 32f)),
            alignment = 0.5
        )
    }
}
