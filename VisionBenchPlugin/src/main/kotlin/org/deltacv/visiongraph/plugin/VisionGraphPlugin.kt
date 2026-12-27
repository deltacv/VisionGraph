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

package org.deltacv.visiongraph.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.deltacv.eocvsim.plugin.EOCVSimPlugin
import org.deltacv.eocvsim.plugin.api.EOCVSimApi
import org.deltacv.eocvsim.plugin.api.ConfigFieldSchema
import org.deltacv.eocvsim.plugin.api.ConfigFieldType
import org.deltacv.eocvsim.plugin.api.ConfigPathPickerMode
import org.deltacv.eocvsim.plugin.api.ConfigSectionSchema
import org.deltacv.eocvsim.plugin.api.InputSourceApi
import org.deltacv.eocvsim.plugin.api.TunableFieldApi
import org.deltacv.eocvsim.plugin.api.WorkspaceActionDescriptor
import org.deltacv.eocvsim.plugin.api.WorkspaceActionField
import org.deltacv.eocvsim.plugin.api.WorkspaceActionResult
import org.deltacv.eocvsim.plugin.api.WorkspaceConfigDraft
import org.deltacv.eocvsim.plugin.api.WorkspaceFileEditorDescriptor
import org.deltacv.eocvsim.plugin.api.WorkspaceTemplateDescriptor
import org.deltacv.eocvsim.sandbox.nio.SandboxFileSystem
import org.deltacv.eocvsim.virtualreflect.VirtualField
import org.deltacv.visiongraph.engine.client.message.*
import org.deltacv.visiongraph.engine.client.response.ErrorResponse
import org.deltacv.visiongraph.engine.client.response.OkResponse
import org.deltacv.visiongraph.engine.client.response.PrevizStatisticsResponse
import org.deltacv.visiongraph.engine.client.response.StringResponse
import org.deltacv.visiongraph.plugin.gui.eocvsim.dialog.VisionGraphDialogFactory
import org.deltacv.visiongraph.plugin.previz.EOCVSimEngineImageStreamer
import org.deltacv.visiongraph.plugin.previz.EOCVSimPrevizSession
import org.deltacv.visiongraph.plugin.engine.EOCVSimIpcEngine
import org.deltacv.visiongraph.plugin.engine.message.*
import org.deltacv.visiongraph.plugin.engine.message.response.InputSourcesListResponse
import org.deltacv.visiongraph.plugin.project.VisionGraphProject
import org.deltacv.visiongraph.plugin.project.VisionGraphProjectManager
import org.deltacv.visiongraph.plugin.project.VisionGraphProjectTree
import org.deltacv.visiongraph.util.toValidIdentifier
import org.opencv.core.Size
import java.awt.Image
import java.io.File
import java.time.Instant
import java.util.*
import javax.imageio.ImageIO
import javax.swing.Icon
import javax.swing.ImageIcon
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/**
 * Main entry point for the VisionGraph plugin.
 * Specified in the plugin.toml file.
 */
class VisionGraphPlugin : EOCVSimPlugin() {

    val engine = VisionGraphProcessRunner.paperVisionEngine

    var isRunningPreviewPipeline = false

    var currentPrevizSession: EOCVSimPrevizSession? = null

    private val tunableFieldCache = WeakHashMap<VirtualField, TunableFieldApi>()

    val visionGraphProjectManager by lazy {
        VisionGraphProjectManager(
            classpath.joinToString(File.pathSeparator),
            fileSystem,
            engine,
            this,
            eocvSimApi
        )
    }

    override fun onLoad() {
        visionGraphProjectManager.init()

        eocvSimApi.mainLoopHook.once(this::recoverProjects)
        VisionGraphProcessRunner.onPaperVisionExitError.once(this::recoverProjects)

        VisionGraphProcessRunner.onPaperVisionStart {
            eocvSimApi.mainLoopHook.once {
                eocvSimApi.pipelineManagerApi.changePipeline(0, force = true)
            }
        }

        VisionGraphProcessRunner.onPaperVisionExit {
            currentPrevizSession?.stopPreviz()
            currentPrevizSession = null

            if (eocvSimApi.runtimeMode == EOCVSimApi.RuntimeMode.DESKTOP) {
                SwingUtilities.invokeLater {
                    runCatching { eocvSimApi.visualizerApi.viewportApi.activate() }
                }
            }
        }
    }

    override fun onEnable() {
        registerWorkspaceExtensions()

        engine.setMessageHandlerOf<TunerChangeValueMessage> {
            eocvSimApi.mainLoopHook.once {
                val field = currentPrevizSession?.latestVirtualReflect?.getLabeledField(message.label)

                if (field != null) {
                    val tunableField = tunableFieldOf(field) ?: return@once
                    when(message.value) {
                        is TunerValue.ListValue -> for ((i, e) in (message.value as TunerValue.ListValue).asAny().withIndex()) {
                            tunableField.setFieldValue(i, e ?: continue)
                        }
                        else -> tunableField.setFieldValue(0, message.value.asAny() ?: return@once)
                    }
                }

                respond(OkResponse())
            }
        }

        engine.setMessageHandlerOf<GetInputSourcesMessage> {
            eocvSimApi.mainLoopHook.once {
                respond(
                    InputSourcesListResponse(inputSourcesToData())
                )
            }
        }

        engine.setMessageHandlerOf<GetCurrentInputSourceMessage> {
            eocvSimApi.mainLoopHook.once {
                respond(StringResponse(eocvSimApi.inputSourceManagerApi.currentSource?.name ?: ""))
            }
        }

        engine.setMessageHandlerOf<SetInputSourceMessage> {
            eocvSimApi.mainLoopHook.once {
                eocvSimApi.inputSourceManagerApi.setInputSource(message.inputSource)
                respond(OkResponse())
            }
        }

        engine.setMessageHandlerOf<OpenCreateInputSourceMessage> {
            eocvSimApi.mainLoopHook.once {
                if (eocvSimApi.runtimeMode == EOCVSimApi.RuntimeMode.DESKTOP) {
                    eocvSimApi.visualizerApi.dialogFactoryApi.createSourceDialog(message.sourceType.toApi())
                }

                respond(OkResponse())
            }
        }

        engine.setMessageHandlerOf<InputSourceListChangeListenerMessage> {
            val currentSourceAmount = eocvSimApi.inputSourceManagerApi.allSources.size

            eocvSimApi.mainLoopHook {
                if (eocvSimApi.inputSourceManagerApi.allSources.size > currentSourceAmount) {
                    respond(InputSourcesListResponse(inputSourcesToData()))
                }
            }
        }

        engine.setMessageHandlerOf<PrevizAskNameMessage> {
            respond(
                StringResponse(
                    visionGraphProjectManager.currentProject?.name
                        ?.let { VisionGraphProjectTree.stripGraphExtension(it) }
                        ?.toValidIdentifier()
                        ?: "Mack"
                )
            )
        }

        engine.setMessageHandlerOf<AskProjectGenClassNameMessage> {
            respond(
                StringResponse(
                    visionGraphProjectManager.currentProject?.name
                        ?.let { VisionGraphProjectTree.stripGraphExtension(it) }
                        ?.toValidIdentifier()
                        ?: "Mack"
                )
            )
        }

        engine.setMessageHandlerOf<PrevizStartMessage> {
            eocvSimApi.mainLoopHook.once {
                if (currentPrevizSession != null) {
                    logger.warn("Stopping current previz session '${currentPrevizSession?.sessionName}' to start new one")
                    logger.warn("It was not stopped beforehand, make sure to stop previz sessions timely")

                    currentPrevizSession?.stopPreviz()
                }
                (engine as? EOCVSimIpcEngine)?.clearPrevizTextureBindings(message.previzName)

                val streamer = EOCVSimEngineImageStreamer(
                    previzNameProvider = { message.previzName },
                    Size(
                        message.streamWidth.toDouble(),
                        message.streamHeight.toDouble()
                    ),
                    engine
                )

                currentPrevizSession = EOCVSimPrevizSession(
                    message.previzName,
                    eocvSimApi,
                    visionGraphProjectManager,
                    streamer,
                    message.sourceCode
                )

                logger.debug("Starting with new source code\n{}", message.sourceCode)

                respond(OkResponse())
            }
        }

        engine.setMessageHandlerOf<PrevizPingMessage> {
            eocvSimApi.mainLoopHook.once {
                if (currentPrevizSession == null || currentPrevizSession?.sessionName != message.previzName) {
                    respond(ErrorResponse("Previz is not running"))
                } else {
                    currentPrevizSession?.handlePrevizPing()

                    val stats = eocvSimApi.pipelineManagerApi.pollStatistics()

                    respond(PrevizStatisticsResponse(stats.avgFps.toFloat(), stats.avgPipelineTimeMs.toLong()))
                }
            }
        }

        engine.setMessageHandlerOf<PrevizStopMessage> {
            eocvSimApi.mainLoopHook.once {
                if (currentPrevizSession?.sessionName == message.previzName) {
                    currentPrevizSession?.stopPreviz()
                    currentPrevizSession = null
                }
                (engine as? EOCVSimIpcEngine)?.clearPrevizTextureBindings(message.previzName)
            }

            respond(OkResponse())
        }

        engine.setMessageHandlerOf<PrevizSourceCodeMessage> {
            eocvSimApi.mainLoopHook.once {
                if (currentPrevizSession?.sessionName == message.previzName) {
                    currentPrevizSession?.refreshPreviz(message.sourceCode)
                    logger.debug("Received source code\n{}", message.sourceCode)

                    respond(OkResponse())
                } else {
                    respond(ErrorResponse("No previz session with name ${message.previzName}"))
                }
            }
        }

        visionGraphProjectManager.refresh()
    }

    private fun loadVisionGraphIcon(): Icon? = runCatching {
        VisionGraphPlugin::class.java.getResourceAsStream("/ico/ico_ezv.png")?.use { stream ->
            val img = ImageIO.read(stream) ?: return@use null
            ImageIcon(img.getScaledInstance(24, 24, Image.SCALE_SMOOTH))
        }
    }.getOrNull()

    private fun registerWorkspaceExtensions() {
        eocvSimApi.workspaceApi.registerConfigSchema(
            ConfigSectionSchema(
                title = "VisionGraph",
                description = "Visual node-based OpenCV pipeline settings.",
                pathFields = listOf(
                    ConfigFieldSchema(
                        key = "graphs",
                        label = "Graphs Directory",
                        description = "Relative directory where .paperproj graph files are stored.",
                        type = ConfigFieldType.STRING,
                        defaultValue = "visiongraph",
                        pathPicker = ConfigPathPickerMode.DIR
                    )
                )
            )
        )

        eocvSimApi.workspaceApi.registerFileEditor(
            WorkspaceFileEditorDescriptor(
                id = "visiongraph.paperproj",
                label = "VisionGraph",
                extensions = listOf("paperproj"),
                onOpen = { relativePath ->
                    visionGraphProjectManager.openGraphByRelativePath(relativePath)
                },
                onClose = { relativePath ->
                    visionGraphProjectManager.closeWebEditorIfMatching(relativePath)
                },
                onSave = { relativePath ->
                    visionGraphProjectManager.saveCurrentWebEditor(relativePath)
                },
                onDiscard = { relativePath ->
                    visionGraphProjectManager.discardWebEditorChanges(relativePath)
                },
                isDirty = { relativePath ->
                    visionGraphProjectManager.isWebEditorDirty(relativePath)
                }
            )
        )

        eocvSimApi.workspaceApi.registerTemplate(object : WorkspaceTemplateDescriptor() {
            override val id = "visiongraph"
            override val name = "VisionGraph"
            override val description = "Visual node-based OpenCV pipeline project (no Java setup required)"
            override val icon: Icon? = loadVisionGraphIcon()

            override fun extractTo(targetFs: SandboxFileSystem, config: WorkspaceConfigDraft): Boolean {
                config.javaCompilationEnabled = false
                config.sourcesPath = "src"
                config.resourcesPath = "resources"
                config.pluginPaths["graphs"] = "visiongraph"

                val starterName = "MainPipeline"
                val starterGraph = VisionGraphProject(
                    timestamp = Instant.now().toEpochMilli(),
                    path = "visiongraph",
                    name = starterName,
                    data = JsonObject(emptyMap())
                )
                targetFs.writeText(
                    "visiongraph/$starterName.paperproj",
                    Json.encodeToString(starterGraph),
                    createParents = true
                )
                return true
            }
        })

        eocvSimApi.workspaceApi.registerProjectAction(
            WorkspaceActionDescriptor(
                id = "visiongraph.new_graph",
                title = "New VisionGraph Pipeline...",
                description = "Create a new empty VisionGraph pipeline in the active project.",
                submitLabel = "Create",
                fields = listOf(
                    WorkspaceActionField.Text(
                        id = "name",
                        label = "Pipeline Name",
                        placeholder = "MainPipeline",
                        required = true,
                        minLength = 1,
                        regex = Regex("^[A-Za-z_][A-Za-z0-9_]*$"),
                        validationMessage = "Pipeline name must be a valid identifier (letters, digits, underscores)."
                    )
                ),
                onSubmit = { projectFs, inputs ->
                    val name = inputs.string("name")
                    if (name.isBlank()) {
                        return@WorkspaceActionDescriptor WorkspaceActionResult(false, "Pipeline name cannot be empty.")
                    }
                    val created = visionGraphProjectManager.createNewProject(projectFs, name)
                    if (created) {
                        WorkspaceActionResult(true, "Created pipeline '$name'.")
                    } else {
                        WorkspaceActionResult(false, "Could not create pipeline '$name' (already exists or invalid name).")
                    }
                }
            )
        )

        eocvSimApi.workspaceApi.registerProjectAction(
            WorkspaceActionDescriptor(
                id = "visiongraph.import_graph",
                title = "Import VisionGraph Pipeline...",
                description = "Import a .paperproj or .pvproj file into the active project.",
                submitLabel = "Import",
                fields = listOf(
                    WorkspaceActionField.FileUpload(
                        id = "file",
                        label = "Graph File (.paperproj / .pvproj)",
                        acceptExtensions = listOf("paperproj", "pvproj"),
                        required = true
                    ),
                    WorkspaceActionField.Text(
                        id = "name",
                        label = "Target Name (optional)",
                        placeholder = "Defaults to uploaded filename",
                        required = false
                    )
                ),
                onSubmit = { projectFs, inputs ->
                    val uploaded = inputs.file("file")
                        ?: return@WorkspaceActionDescriptor WorkspaceActionResult(false, "No file uploaded.")
                    val targetOverride = inputs.string("name").ifEmpty { null }
                    val importedName = visionGraphProjectManager.importProjectBytes(
                        targetFs = projectFs,
                        originalFilename = uploaded.filename,
                        bytes = uploaded.bytes,
                        targetNameOverride = targetOverride
                    )
                    if (importedName != null) {
                        WorkspaceActionResult(true, "Imported '$importedName'.")
                    } else {
                        WorkspaceActionResult(false, "Failed to import '${uploaded.filename}'.")
                    }
                }
            )
        )

        eocvSimApi.workspaceApi.registerProjectAction(
            WorkspaceActionDescriptor(
                id = "visiongraph.migrate_legacy",
                title = "Import Legacy Sandbox Graphs...",
                submitLabel = "Import",
                isEnabled = { visionGraphProjectManager.hasLegacySandboxProjects() },
                onSubmit = { _, _ ->
                    val count = visionGraphProjectManager.migrateLegacySandboxProjects()
                    WorkspaceActionResult(
                        success = true,
                        message = "Imported $count legacy VisionGraph pipeline(s) into ${eocvSimApi.workspaceApi.projectName}."
                    )
                }
            )
        )
    }

    private fun inputSourcesToData() = eocvSimApi.inputSourceManagerApi.allSources.map {
        IpcInputSourceData(
            it.name,
            it.data.type.toIpc(),
            it.creationTime
        )
    }.toTypedArray().apply { sortBy { it.timestamp } }

    override fun onDisable() {
        VisionGraphProcessRunner.stopPaperVision()

        currentPrevizSession?.stopPreviz()
        currentPrevizSession = null

        visionGraphProjectManager.closeCurrentProject()
    }

    internal fun checkRecoveryOnMainLoop() {
        eocvSimApi.mainLoopHook.once(this::recoverProjects)
    }

    private fun recoverProjects() {
        if (eocvSimApi.runtimeMode != EOCVSimApi.RuntimeMode.DESKTOP) return
        val frame = runCatching { eocvSimApi.visualizerApi.frame }.getOrNull() ?: return
        if (visionGraphProjectManager.recoveredProjects.isNotEmpty()) {
            VisionGraphDialogFactory.displayProjectRecoveryDialog(
                frame, visionGraphProjectManager.recoveredProjects
            ) {
                for (recoveredProject in it) {
                    visionGraphProjectManager.recoverProject(recoveredProject)
                }

                if (it.isNotEmpty()) {
                    JOptionPane.showMessageDialog(
                        frame,
                        "Successfully recovered ${it.size} unsaved project(s)",
                        "VisionGraph Project Recovery",
                        JOptionPane.INFORMATION_MESSAGE
                    )
                }

                visionGraphProjectManager.deleteAllRecoveredProjects()
                visionGraphProjectManager.refresh()
            }
        }
    }

    private fun tunableFieldOf(field: VirtualField): TunableFieldApi? {
        if (tunableFieldCache.containsKey(field)) {
            return tunableFieldCache[field]!!
        }
        val pipeline = currentPrevizSession?.latestPipeline ?: return null
        val tunableField = eocvSimApi.variableTunerApi.newTunableFieldInstanceOf(field, pipeline)

        tunableFieldCache[field] = tunableField
        return tunableField
    }
}

fun IpcInputSourceType.toApi() = when(this) {
    IpcInputSourceType.IMAGE -> InputSourceApi.Type.IMAGE
    IpcInputSourceType.VIDEO -> InputSourceApi.Type.VIDEO
    IpcInputSourceType.CAMERA -> InputSourceApi.Type.CAMERA
    IpcInputSourceType.HTTP -> InputSourceApi.Type.HTTP
}
fun InputSourceApi.Type.toIpc() = when(this) {
    InputSourceApi.Type.IMAGE -> IpcInputSourceType.IMAGE
    InputSourceApi.Type.VIDEO -> IpcInputSourceType.VIDEO
    InputSourceApi.Type.CAMERA -> IpcInputSourceType.CAMERA
    InputSourceApi.Type.HTTP -> IpcInputSourceType.HTTP
}