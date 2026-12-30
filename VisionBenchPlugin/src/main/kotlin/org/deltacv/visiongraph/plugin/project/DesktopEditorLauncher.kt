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

package org.deltacv.visiongraph.plugin.project

import org.deltacv.eocvsim.plugin.api.EOCVSimApi
import org.deltacv.visiongraph.plugin.VisionGraphProcessRunner
import org.deltacv.visiongraph.plugin.remoteui.browser.BrowserUiFrontend
import org.deltacv.visiongraph.plugin.remoteui.skiko.SkikoDrawDataPanel
import org.deltacv.visiongraph.remoteui.RemoteUiEventResponse
import org.deltacv.visiongraph.remoteui.RemoteUiMessage
import java.awt.Color
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/**
 * Launches the desktop VisionGraph editor in Skiko, Browser, or LWJGL mode.
 */
internal class DesktopEditorLauncher(
    private val eocvSim: EOCVSimApi,
    private val classpath: String,
    private val isProjectOpen: AtomicBoolean
) {

    fun openWithSkiko(project: VisionGraphProjectTree.TreeNode.Project) {
        val engine = VisionGraphProcessRunner.paperVisionEngine

        SwingUtilities.invokeLater {
            val eocvFrame = eocvSim.visualizerApi.frame
            eocvFrame?.isVisible = false

            lateinit var editorFrame: JFrame
            val skikoPanel = SkikoDrawDataPanel(
                onTitleChanged = { title -> editorFrame.title = title },
                onCloseRequested = { editorFrame.dispose() }
            )

            val windowIcon = runCatching {
                DesktopEditorLauncher::class.java.getResourceAsStream("/ico/ico_ezv.png")?.use {
                    ImageIO.read(it)
                }
            }.getOrNull()

            editorFrame = JFrame("VisionGraph - ${project.name}").apply {
                defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
                if (windowIcon != null) iconImage = windowIcon
                background = Color(0x14, 0x14, 0x17)
                rootPane.border = null
                setSize(1280, 720)
                setLocationRelativeTo(eocvFrame)
                contentPane = skikoPanel
                addWindowListener(object : WindowAdapter() {
                    override fun windowClosing(e: WindowEvent?) {
                        engine.sendResponse(RemoteUiEventResponse(RemoteUiMessage.CloseRequest))
                    }
                })
                isVisible = true
            }

            VisionGraphProcessRunner.remoteUiHost.attachFrontend(skikoPanel)

            VisionGraphProcessRunner.onPaperVisionExit.once {
                isProjectOpen.set(false)
                VisionGraphProcessRunner.remoteUiHost.attachFrontend(null)
                SwingUtilities.invokeLater {
                    skikoPanel.dispose()
                    editorFrame.dispose()
                    eocvFrame?.isVisible = true
                }
            }

            VisionGraphProcessRunner.execPaperVision(classpath, remoteUi = true)
        }
    }

    fun openWithBrowser() {
        val browserFrontend = BrowserUiFrontend().apply { start() }
        VisionGraphProcessRunner.remoteUiHost.attachFrontend(browserFrontend)

        SwingUtilities.invokeLater {
            eocvSim.visualizerApi.frame?.isVisible = false
        }

        VisionGraphProcessRunner.onPaperVisionExit.once {
            isProjectOpen.set(false)
            VisionGraphProcessRunner.remoteUiHost.attachFrontend(null)
            browserFrontend.stop()
            SwingUtilities.invokeLater {
                eocvSim.visualizerApi.frame?.isVisible = true
            }
        }

        VisionGraphProcessRunner.execPaperVision(classpath, remoteUi = true)
    }

    fun openWithLwjgl() {
        SwingUtilities.invokeLater {
            eocvSim.visualizerApi.frame?.isVisible = false
        }

        VisionGraphProcessRunner.onPaperVisionExit.once {
            isProjectOpen.set(false)
            SwingUtilities.invokeLater {
                eocvSim.visualizerApi.frame?.isVisible = true
            }
        }

        VisionGraphProcessRunner.execPaperVision(classpath, remoteUi = false)
    }
}
