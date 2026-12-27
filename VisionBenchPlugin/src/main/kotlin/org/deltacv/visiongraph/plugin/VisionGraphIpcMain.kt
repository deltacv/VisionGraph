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

@file:Suppress("DEPRECATION")

package org.deltacv.visiongraph.plugin

import imgui.app.Application
import org.deltacv.visiongraph.engine.client.response.JsonElementResponse
import org.deltacv.visiongraph.engine.client.response.OkResponse
import org.deltacv.visiongraph.engine.client.response.PaperVisionEngineMessageResponse
import org.deltacv.visiongraph.gui.font.FontAwesomeIcons
import org.deltacv.visiongraph.VisionGraph
import org.deltacv.visiongraph.editor.Option
import org.deltacv.visiongraph.gui.TooltipPopup
import org.deltacv.visiongraph.platform.lwjgl.LWJGLVisionGraphApp
import org.deltacv.visiongraph.plugin.remoteui.HeadlessRemoteUiApp
import org.deltacv.visiongraph.plugin.gui.imgui.CloseConfirmWindow
import org.deltacv.visiongraph.plugin.gui.imgui.InputSourceWindow
import org.deltacv.visiongraph.plugin.engine.EOCVSimIpcEngineBridge
import org.deltacv.visiongraph.plugin.engine.message.DiscardCurrentRecoveryMessage
import org.deltacv.visiongraph.plugin.engine.message.EditorChangeMessage
import org.deltacv.visiongraph.plugin.engine.message.GetCurrentProjectMessage
import org.deltacv.visiongraph.plugin.engine.message.SaveCurrentProjectMessage
import org.deltacv.visiongraph.serialization.v1.PaperVisionSerializer.deserializeAndApply
import org.deltacv.visiongraph.serialization.v2.PaperVisionProject
import org.deltacv.visiongraph.serialization.v2.json.JsonCodec
import org.deltacv.visiongraph.util.loggerForThis
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import picocli.CommandLine
import java.util.concurrent.Callable
import kotlin.system.exitProcess

class VisionGraphIpcMain : Callable<Int?> {
    @CommandLine.Option(names = ["-i", "--ipcport"], description = ["Engine IPC server port"])
    var ipcPort: Int = 0

    @CommandLine.Option(names = ["-q", "--queryproject"], description = ["Asks the engine for the current project on startup"])
    var queryProject: Boolean = false

    @CommandLine.Option(names = ["--remoteui"], description = ["Run headless RemoteUI DrawData mode instead of GLFW"])
    var remoteUi: Boolean = false

    private lateinit var visionGraph: VisionGraph

    private var userCloseRequestsCount = 0

    @Volatile
    private var suppressChangeEvents = false

    @Volatile
    private var loadGeneration = 0

    @Volatile
    private var baselineJson: JsonElement? = null

    private val logger by loggerForThis()

    override fun call(): Int {
        logger.info("IPC port {}", ipcPort)

        val bridge = EOCVSimIpcEngineBridge(ipcPort)

        if (remoteUi) {
            val headlessApp = HeadlessRemoteUiApp(bridge, false)
            visionGraph = headlessApp.visionGraph
            configureVisionGraph(visionGraph, bridge)
            headlessApp.run()
        } else {
            val app = LWJGLVisionGraphApp(bridge, false)
            visionGraph = app.visionGraph
            configureVisionGraph(visionGraph, bridge)
            Application.launch(app)
        }

        return 0
    }

    private fun scheduleSettleAfterApply(visionGraph: VisionGraph, gen: Int, remainingFrames: Int) {
        visionGraph.onUpdate.once {
            if (gen != loadGeneration) return@once
            if (remainingFrames > 0) {
                scheduleSettleAfterApply(visionGraph, gen, remainingFrames - 1)
            } else {
                baselineJson = runCatching {
                    JsonCodec().encodeToJsonElement(PaperVisionProject.from(visionGraph))
                }.getOrNull()
                suppressChangeEvents = false
            }
        }
    }

    private fun applyProjectJson(visionGraph: VisionGraph, json: JsonElement) {
        visionGraph.onUpdate.once {
            val gen = ++loadGeneration
            suppressChangeEvents = true
            baselineJson = null
            try {
                try {
                    JsonCodec().decode(json, PaperVisionProject()).apply(visionGraph)
                } catch (e: Exception) {
                    logger.warn(
                        "Failed to deserialize project with v2 format, falling back to v1 (will be automatically migrated to v2 on next save)",
                        e
                    )
                    deserializeAndApply(Json.encodeToString(json), visionGraph)
                }
            } finally {
                scheduleSettleAfterApply(visionGraph, gen, remainingFrames = 3)
            }
        }
    }

    private fun configureVisionGraph(visionGraph: VisionGraph, bridge: EOCVSimIpcEngineBridge) {
        bridge.onSwitchProject = { json ->
            applyProjectJson(visionGraph, json)
        }

        visionGraph.onUpdate.once {
            if (queryProject) {
                visionGraph.engineClient.sendMessage(GetCurrentProjectMessage().onResponseWith<JsonElementResponse> { response ->
                    applyProjectJson(visionGraph, response.value)
                })
            }

            visionGraph.nodeEditor.onEditorChange {
                if (suppressChangeEvents) return@onEditorChange
                visionGraph.onUpdate.once {
                    if (suppressChangeEvents) return@once
                    val encoded = JsonCodec().encodeToJsonElement(PaperVisionProject.from(visionGraph))
                    if (encoded == baselineJson) return@once
                    visionGraph.engineClient.sendMessage(
                        EditorChangeMessage(encoded)
                    )
                }
            }
        }

        visionGraph.onInit.once {
            val inputSourceWindow = InputSourceWindow(
                visionGraph.engineClient
            )

            visionGraph.nodeEditor.streamWindowGroup.add(inputSourceWindow)

            visionGraph.nodeEditor.options[FontAwesomeIcons.Save] = Option("mis_saveproject") {
                val encoded = JsonCodec().encodeToJsonElement(PaperVisionProject.from(visionGraph))
                visionGraph.engineClient.sendMessage(
                    SaveCurrentProjectMessage(encoded).onResponseWith<OkResponse> {
                        baselineJson = encoded
                        visionGraph.onUpdate.once {
                            TooltipPopup("mis_projectsaved", 4.0).enable()
                        }

                        logger.info("Project saved")
                    }
                )
            }

            visionGraph.window.setCloseListener(::paperVisionUserCloseListener)
        }
    }

    private fun paperVisionUserCloseListener(): Boolean {
        userCloseRequestsCount++

        visionGraph.onUpdate.once {
            openCloseConfirmDialog()
        }

        return userCloseRequestsCount >= 3
    }

    private fun openCloseConfirmDialog() {
        CloseConfirmWindow { action: CloseConfirmWindow.Action ->
            userCloseRequestsCount = 0

            when (action) {
                CloseConfirmWindow.Action.YES -> visionGraph.engineClient.sendMessage(
                    SaveCurrentProjectMessage(
                        JsonCodec().encodeToJsonElement(PaperVisionProject.from(visionGraph))
                    ).onResponse { response: PaperVisionEngineMessageResponse? ->
                        if (response is OkResponse) {
                            exitProcess(0)
                        }
                    }.onTimeout(2000) {
                        logger.warn("Timeout saving project, exiting anyway")
                        exitProcess(-1)
                    }
                )

                CloseConfirmWindow.Action.NO -> visionGraph.engineClient.sendMessage(
                    DiscardCurrentRecoveryMessage().onResponse { response ->
                        if (response is OkResponse) {
                            exitProcess(0)
                        }
                    }.onTimeout(2000) {
                        logger.warn("Timeout discarding recovery, exiting anyway")
                        exitProcess(-1)
                    }
                )

                else -> {}
            }
        }.enable()
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val exitCode = CommandLine(VisionGraphIpcMain()).execute(*args)
            exitProcess(exitCode)
        }
    }
}



