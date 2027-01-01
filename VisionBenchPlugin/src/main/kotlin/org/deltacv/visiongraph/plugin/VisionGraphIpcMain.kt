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

import imgui.ImGui
import imgui.ImVec2
import imgui.app.Application
import imgui.type.ImInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.deltacv.visiongraph.VisionGraph
import org.deltacv.visiongraph.codegen.language.jvm.JavaLanguage
import org.deltacv.visiongraph.editor.Option
import org.deltacv.visiongraph.engine.bridge.NoOpPaperVisionEngineBridge
import org.deltacv.visiongraph.engine.client.response.JsonElementResponse
import org.deltacv.visiongraph.engine.client.response.OkResponse
import org.deltacv.visiongraph.engine.client.response.PaperVisionEngineMessageResponse
import org.deltacv.visiongraph.gui.TooltipPopup
import org.deltacv.visiongraph.gui.font.FontAwesomeIcons
import org.deltacv.visiongraph.platform.ColorSpace
import org.deltacv.visiongraph.platform.PlatformFileChooserResult
import org.deltacv.visiongraph.platform.PlatformFileFilter
import org.deltacv.visiongraph.platform.PlatformTexture
import org.deltacv.visiongraph.platform.PlatformTextureFactory
import org.deltacv.visiongraph.platform.PlatformWindow
import org.deltacv.visiongraph.platform.lwjgl.LWJGLVisionGraphApp
import org.deltacv.visiongraph.platform.platformSetup
import org.deltacv.visiongraph.plugin.engine.EOCVSimIpcEngineBridge
import org.deltacv.visiongraph.plugin.engine.message.DiscardCurrentRecoveryMessage
import org.deltacv.visiongraph.plugin.engine.message.EditorChangeMessage
import org.deltacv.visiongraph.plugin.engine.message.GetCurrentProjectMessage
import org.deltacv.visiongraph.plugin.engine.message.SaveCurrentProjectMessage
import org.deltacv.visiongraph.plugin.engine.message.response.StopPrevizResponse
import org.deltacv.visiongraph.plugin.engine.message.response.SwitchProjectResponse
import org.deltacv.visiongraph.plugin.gui.imgui.CloseConfirmWindow
import org.deltacv.visiongraph.plugin.gui.imgui.InputSourceWindow
import org.deltacv.visiongraph.platform.browser.BrowserKeys
import org.deltacv.visiongraph.plugin.remoteui.HeadlessRemoteUiApp
import org.deltacv.visiongraph.serialization.v1.PaperVisionSerializer.deserializeAndApply
import org.deltacv.visiongraph.serialization.v2.PaperVisionProject
import org.deltacv.visiongraph.serialization.v2.json.JsonCodec
import org.deltacv.visiongraph.util.loggerForThis
import picocli.CommandLine
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import kotlin.system.exitProcess

class VisionGraphIpcMain : Callable<Int?> {
    @CommandLine.Option(names = ["-i", "--ipcport"], description = ["Engine IPC server port"])
    var ipcPort: Int = 0

    @CommandLine.Option(names = ["-q", "--queryproject"], description = ["Asks the engine for the current project on startup"])
    var queryProject: Boolean = false

    @CommandLine.Option(names = ["--remoteui"], description = ["Run headless RemoteUI DrawData mode instead of GLFW"])
    var remoteUi: Boolean = false

    @CommandLine.Option(names = ["--hosted"], description = ["Hide redundant in-canvas stream/source windows when hosted in VisionBench webapp"])
    var hosted: Boolean = false

    @CommandLine.Option(names = ["--codegen"], description = ["Run headless batch codegen from manifest JSON and exit"])
    var codegenManifestPath: String? = null

    private lateinit var visionGraph: VisionGraph

    private var userCloseRequestsCount = 0

    @Volatile
    private var suppressChangeEvents = false

    @Volatile
    private var loadGeneration = 0

    @Volatile
    private var baselineJson: JsonElement? = null

    private var onProjectSwitchedWakeup: (() -> Unit)? = null

    private val logger by loggerForThis()

    override fun call(): Int {
        codegenManifestPath?.let { manifest ->
            return runHeadlessCodeGen(manifest)
        }

        logger.info("IPC port {}", ipcPort)

        val bridge = EOCVSimIpcEngineBridge(ipcPort)

        if (remoteUi) {
            val headlessApp = HeadlessRemoteUiApp(bridge, false)
            visionGraph = headlessApp.visionGraph
            onProjectSwitchedWakeup = { headlessApp.requestFrameNow() }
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
                onProjectSwitchedWakeup?.invoke()
            }
        }
        onProjectSwitchedWakeup?.invoke()
    }

    private fun configureVisionGraph(visionGraph: VisionGraph, bridge: EOCVSimIpcEngineBridge) {
        visionGraph.onInit.once {
            visionGraph.engineClient.setResponseHandlerOf<SwitchProjectResponse> { response ->
                applyProjectJson(visionGraph, response.json)
                onProjectSwitchedWakeup?.invoke()
            }
            visionGraph.engineClient.setResponseHandlerOf<StopPrevizResponse> { response ->
                visionGraph.onUpdate.once {
                    if (visionGraph.previzManager.previzRunning && visionGraph.previzManager.previzName == response.sessionName) {
                        visionGraph.previzManager.stopPreviz()
                    }
                }
            }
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

            visionGraph.onSaveProjectRequested {
                visionGraph.onUpdate.once {
                    val encoded = JsonCodec().encodeToJsonElement(PaperVisionProject.from(visionGraph))
                    baselineJson = encoded
                    visionGraph.engineClient.sendMessage(
                        SaveCurrentProjectMessage(encoded)
                    )
                }
            }
        }

        visionGraph.onInit.once {
            if (hosted) {
                visionGraph.nodeEditor.showPrevizStreamWindow = false
            } else {
                val inputSourceWindow = InputSourceWindow(
                    visionGraph.engineClient
                )

                visionGraph.nodeEditor.streamWindowGroup.add(inputSourceWindow)
            }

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

    @Serializable
    data class CodeGenTask(
        val className: String,
        val inputJsonPath: String,
        val outputJavaPath: String
    )

    private fun runHeadlessCodeGen(manifestPath: String): Int {
        val manifestFile = File(manifestPath)
        if (!manifestFile.exists()) {
            logger.error("CodeGen manifest not found: {}", manifestPath)
            return 1
        }
        val tasks = Json.decodeFromString<List<CodeGenTask>>(manifestFile.readText())
        if (tasks.isEmpty()) return 0

        var imGuiCreated = false
        var vgInitialized = false
        lateinit var vg: VisionGraph

        try {
            ImGui.createContext()
            imGuiCreated = true

            val io = ImGui.getIO()
            io.setDisplaySize(1280f, 720f)
            io.setDisplayFramebufferScale(1f, 1f)

            vg = VisionGraph(
                platformSetup("Headless-CodeGen") {
                    window = HeadlessCodeGenWindow()
                    textureFactory = HeadlessCodeGenTextureFactory()
                    keys = BrowserKeys
                    showWelcomeWindow = false
                    engineBridge = NoOpPaperVisionEngineBridge
                }
            )
            vg.init()
            vgInitialized = true

            val w = ImInt()
            val h = ImInt()
            io.fonts.getTexDataAsRGBA32(w, h)
            io.fonts.clearTexData()

            vg.firstProcess()

            for (task in tasks) {
                try {
                    val jsonText = File(task.inputJsonPath).readText()
                    val json = Json.parseToJsonElement(jsonText)
                    vg.onUpdate.once {
                        try {
                            JsonCodec().decode(json, PaperVisionProject()).apply(vg)
                        } catch (v2Ex: Exception) {
                            logger.debug("v2 decode failed for ${task.className}, falling back to v1", v2Ex)
                            deserializeAndApply(jsonText, vg)
                        }
                    }

                    repeat(3) {
                        ImGui.newFrame()
                        io.setDeltaTime(1f / 60f)
                        vg.process()
                        ImGui.render()
                    }

                    var code: String? = null
                    vg.onUpdate.once {
                        code = vg.codeGenManager.build(task.className, JavaLanguage, isForPreviz = false)
                    }
                    ImGui.newFrame()
                    io.setDeltaTime(1f / 60f)
                    vg.process()
                    ImGui.render()

                    val builtCode = code
                    if (builtCode != null) {
                        val outFile = File(task.outputJavaPath)
                        outFile.parentFile?.mkdirs()
                        outFile.writeText(builtCode)
                    }
                } catch (e: Exception) {
                    logger.warn("Headless codegen failed for ${task.className}", e)
                }
            }
            return 0
        } finally {
            if (vgInitialized) runCatching { vg.destroy() }
            if (imGuiCreated) runCatching { ImGui.destroyContext() }
        }
    }

    private class HeadlessCodeGenWindow : PlatformWindow {
        override var title: String = "HeadlessCodeGen"
        override var icon: String = ""
        override val size: ImVec2 = ImVec2(1280f, 720f)
        override var visible: Boolean = false
        override var maximized: Boolean = false
        override var focus: Boolean = false
        override fun requestFocus() {}
        override fun close() {}
        override fun setCloseListener(listener: (() -> Boolean)?) {}
        override fun saveFileDialog(
            content: ByteArray,
            defaultName: String,
            vararg platformFileFilter: PlatformFileFilter
        ) = PlatformFileChooserResult.CANCELLED
        override fun setClipboardText(text: String) {}
    }

    private class HeadlessCodeGenTextureFactory : PlatformTextureFactory {
        private var nextId = 1L
        override fun create(width: Int, height: Int, bytes: ByteArray, colorSpace: ColorSpace) = NoOpTexture(nextId++, width, height)
        override fun create(width: Int, height: Int, bytes: ByteBuffer, colorSpace: ColorSpace) = NoOpTexture(nextId++, width, height)
        override fun create(resource: String) = NoOpTexture(nextId++, 1, 1)
        override fun createFromJpegBytes(bytes: ByteBuffer) = NoOpTexture(nextId++, 1, 1)

        private class NoOpTexture(
            override val textureId: Long,
            override val width: Int,
            override val height: Int
        ) : PlatformTexture() {
            override fun set(bytes: ByteArray, colorSpace: ColorSpace) {}
            override fun set(bytes: ByteBuffer, colorSpace: ColorSpace) {}
            override fun setJpeg(bytes: ByteArray) {}
            override fun setJpeg(bytes: ByteBuffer) {}
        }
    }
}



