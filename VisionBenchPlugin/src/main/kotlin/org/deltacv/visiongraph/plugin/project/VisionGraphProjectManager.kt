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

import com.github.serivesmejia.eocvsim.util.JavaProcess
import com.github.serivesmejia.eocvsim.util.JavaProcess.SLF4JIOReceiver
import com.github.serivesmejia.eocvsim.util.SysUtil
import org.deltacv.common.util.loggerForThis
import org.deltacv.visiongraph.plugin.VisionGraphIpcMain
import org.deltacv.eocvsim.plugin.api.CanvasEditorOpenResult
import org.deltacv.eocvsim.plugin.api.EOCVSimApi
import org.deltacv.eocvsim.plugin.api.WebEditorOpenResult
import org.deltacv.eocvsim.plugin.api.PipelineManagerApi
import org.deltacv.eocvsim.plugin.api.RecoveryEntry
import org.deltacv.eocvsim.plugin.api.WorkspaceActionResult
import org.deltacv.eocvsim.plugin.api.WorkspaceCloseGuard
import org.deltacv.eocvsim.sandbox.nio.SandboxFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.deltacv.visiongraph.engine.client.response.JsonElementResponse
import org.deltacv.visiongraph.engine.client.response.OkResponse
import org.deltacv.visiongraph.platform.defaultPaperVisionFolderPath
import org.deltacv.visiongraph.plugin.VisionGraphPlugin
import org.deltacv.visiongraph.plugin.VisionGraphProcessRunner
import org.deltacv.visiongraph.plugin.engine.EOCVSimIpcEngine
import org.deltacv.visiongraph.plugin.engine.message.DiscardCurrentRecoveryMessage
import org.deltacv.visiongraph.plugin.engine.message.EditorChangeMessage
import org.deltacv.visiongraph.plugin.engine.message.GetCurrentProjectMessage
import org.deltacv.visiongraph.plugin.engine.message.SaveCurrentProjectMessage
import org.deltacv.visiongraph.plugin.gui.eocvsim.dialog.VisionGraphDialogFactory
import org.deltacv.visiongraph.plugin.previz.SinglePipelineCompiler
import org.deltacv.visiongraph.util.event.PaperEventHandler
import org.deltacv.visiongraph.util.hashCodeString
import org.deltacv.visiongraph.util.toValidIdentifier
import org.openftc.easyopencv.OpenCvPipeline
import java.awt.Window
import java.io.File
import java.io.FileNotFoundException
import java.lang.ref.WeakReference
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter

class VisionGraphProjectManager(
    val classpath: String,
    val pluginFileSystem: SandboxFileSystem,
    val engine: EOCVSimIpcEngine,
    val plugin: VisionGraphPlugin,
    val eocvSim: EOCVSimApi,
) {

    val projectFs: SandboxFileSystem
        get() = eocvSim.workspaceApi.projectFileSystem

    val projectRoot: Path
        get() = projectFs.getPath("/")

    /**
     * Relative directory inside the project where new VisionGraph files are created.
     * Reads "graphs" from eocvsim_workspace.json -> plugins["org.deltacv.visiongraph"].paths["graphs"],
     * defaulting to "visiongraph" for hybrid projects or "." if graphs already sit at root.
     */
    val graphsRelativeRoot: String
        get() = eocvSim.workspaceApi.getPluginConfig()?.paths?.get("graphs")
            ?.trim()?.trim('/')?.ifEmpty { "." }
            ?: "visiongraph"

    private val workspaceKey: String
        get() = "${eocvSim.workspaceApi.projectName}_${projectFs.hash}".replace(Regex("[^A-Za-z0-9_.-]"), "_")

    private val workspaceCacheRoot: Path
        get() = pluginFileSystem.getPath("/", workspaceKey)

    private val codegenExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VisionGraph-HeadlessCodeGen").apply { isDaemon = true }
    }
    private val codegenInFlight = AtomicBoolean(false)
    private val failedCodeGenHashes = ConcurrentHashMap<String, String>()

    val onMainUpdate = eocvSim.mainLoopHook

    var projectTree = VisionGraphProjectTree(projectFs, projectRoot)
        private set

    var projects = listOf<VisionGraphProjectTree.TreeNode.Project>()
        private set

    var currentProject: VisionGraphProjectTree.TreeNode.Project? = null
        private set

    var currentPaperVisionProject: VisionGraphProject? = null
        private set

    val previewPipelines = mutableListOf<WeakReference<Class<out OpenCvPipeline>>>()
    private val registeredGraphClasses = mutableListOf<Class<*>>()

    fun paperVisionProjectFrom(
        project: VisionGraphProjectTree.TreeNode.Project,
        tree: JsonElement
    ) = VisionGraphProject(
        Instant.now().toEpochMilli(),
        findProjectFolderPath(project)?.toString() ?: "",
        project.name,
        tree
    )

    val logger by loggerForThis()

    val onRefresh = PaperEventHandler("VisionGraphProjectManager-onRefresh")

    private val prettyProjectJson = Json { prettyPrint = true }

    internal val isProjectOpen = java.util.concurrent.atomic.AtomicBoolean(false)

    private val webEditorController = WebEditorSessionController(this, eocvSim, classpath)
    private val desktopLauncher = DesktopEditorLauncher(eocvSim, classpath, isProjectOpen)

    fun init() {
        engine.setMessageHandlerOf<DiscardCurrentRecoveryMessage> {
            discardCurrentRecovery()
            webEditorController.clearDirtyAndUnsaved()
            respond(OkResponse())
        }

        engine.setMessageHandlerOf<SaveCurrentProjectMessage> {
            saveCurrentProject(message.json)
            webEditorController.clearDirtyAndUnsaved()
            respond(OkResponse())
        }

        engine.setMessageHandlerOf<GetCurrentProjectMessage> {
            respond(JsonElementResponse(currentPaperVisionProject!!.data))
        }

        engine.setMessageHandlerOf<EditorChangeMessage> {
            if (currentProject != null) {
                sendRecoveryProject(currentProject!!, message.json)
                webEditorController.onEditorChange(message.json)
            }
        }

        // Prevent switching/closing the active VisionBench project while VisionGraph editor is open
        eocvSim.workspaceApi.registerCloseGuard(WorkspaceCloseGuard { _ ->
            val hasActiveEditor = webEditorController.hasActiveSession() ||
                (VisionGraphProcessRunner.isRunning && isProjectOpen.get())

            if (!hasActiveEditor) {
                return@WorkspaceCloseGuard true
            }

            if (eocvSim.runtimeMode != EOCVSimApi.RuntimeMode.DESKTOP) {
                return@WorkspaceCloseGuard false
            }

            var forceCloseConfirmed = false
            val showPrompt = {
                val options = arrayOf("Force Close", "Cancel")
                val choice = JOptionPane.showOptionDialog(
                    eocvSim.visualizerApi.frame,
                    "A VisionGraph editor session is still active.\nDo you want to force close it and continue?",
                    "VisionGraph Editor Running",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE,
                    null,
                    options,
                    options[1]
                )
                forceCloseConfirmed = (choice == JOptionPane.YES_OPTION)
            }

            if (SwingUtilities.isEventDispatchThread()) {
                showPrompt()
            } else {
                SwingUtilities.invokeAndWait(showPrompt)
            }

            if (forceCloseConfirmed) {
                webEditorController.forceClose()
                true
            } else {
                false
            }
        })

        // React to project switches (New Project / Open Project / Close Project)
        eocvSim.workspaceApi.onWorkspaceChangeHook {
            closeCurrentProject()
            refresh()
        }

        eocvSim.recoveryApi.registerHandler(
            onRecover = { entry -> recoverFromEntry(entry) },
            onDiscard = { entry -> logger.info("Discarded recovery snapshot for ${entry.originalPath}") }
        )

        // React to external file additions/renames/deletions on disk (git pull, explorer, etc.)
        eocvSim.workspaceApi.onWorkspaceFilesChangeHook {
            val changed = eocvSim.workspaceApi.lastChangedPaths
            if (changed.isEmpty() || changed.any { VisionGraphProjectTree.isGraphFileName(it.fileName?.toString() ?: "") }) {
                refresh()
            }
        }

        VisionGraphProcessRunner.onPaperVisionExit {
            syncGraphsToPipelineManager()
        }
    }

    private fun ensurePluginWorkspaceConfig() {
        if (eocvSim.workspaceApi.isDefaultWorkspace) return
        if (eocvSim.workspaceApi.getPluginConfig()?.paths?.get("graphs") == null) {
            eocvSim.workspaceApi.updatePluginConfig { cfg ->
                cfg.enabled = true
                cfg.paths.putIfAbsent("graphs", "visiongraph")
            }
        }
    }

    private fun defaultTargetFolder(path: String): String {
        val trimmed = path.trim().trim('/')
        if (trimmed.isNotEmpty()) return trimmed
        return if (graphsRelativeRoot == ".") "" else graphsRelativeRoot
    }

    fun refresh() {
        projectTree = VisionGraphProjectTree(projectFs, projectRoot)
        projects = recursiveSearchProjects(projectTree.rootTree)

        onRefresh.run()
        syncGraphsToPipelineManager()
    }

    private fun recursiveSearchProjects(root: VisionGraphProjectTree.TreeNode.Folder): List<VisionGraphProjectTree.TreeNode.Project> {
        val list = mutableListOf<VisionGraphProjectTree.TreeNode.Project>()

        for (node in root.nodes) {
            when (node) {
                is VisionGraphProjectTree.TreeNode.Folder -> {
                    list.addAll(recursiveSearchProjects(node))
                }

                is VisionGraphProjectTree.TreeNode.Project -> {
                    list.add(node)
                }
            }
        }

        return list
    }

    fun importProjectAsk(ancestor: Window) {
        SwingUtilities.invokeLater {
            JFileChooser().apply {
                fileFilter = FileNameExtensionFilter("VisionGraph Project (.paperproj, .pvproj)", "paperproj", "pvproj")

                if (showSaveDialog(ancestor) == JFileChooser.APPROVE_OPTION) {
                    VisionGraphDialogFactory.displayNewProjectDialog(
                        ancestor,
                        projectTree.projects,
                        projectTree.folders,
                        VisionGraphProjectTree.stripGraphExtension(selectedFile.name)
                    ) { projectGroup, projectName ->
                        try {
                            importProject(projectGroup ?: "", projectName, selectedFile)
                        } catch (e: FileAlreadyExistsException) {
                            throw e // new project dialog will handle this
                        } catch (e: Exception) {
                            JOptionPane.showMessageDialog(
                                ancestor,
                                "Project file failed to load: ${e.javaClass.simpleName} ${e.message}"
                            )
                            logger.warn("Project file ${selectedFile.absolutePath} failed to load", e)
                            return@displayNewProjectDialog
                        }

                        JOptionPane.showConfirmDialog(
                            ancestor,
                            "Do you wish to open the project that was just imported?",
                            "Project Imported",
                            JOptionPane.YES_NO_OPTION,
                            JOptionPane.WARNING_MESSAGE
                        ).takeIf { it == JOptionPane.YES_OPTION }?.run {
                            findProject(defaultTargetFolder(projectGroup ?: ""), "$projectName.paperproj")?.let {
                                requestOpenProject(it)
                            }
                        }
                    }
                }
            }
        }
    }

    fun cloneProjectAsk(project: VisionGraphProjectTree.TreeNode.Project, ancestor: Window) {
        SwingUtilities.invokeLater {
            VisionGraphDialogFactory.displayNewProjectDialog(
                ancestor,
                projectTree.projects,
                projectTree.folders,
                "${VisionGraphProjectTree.stripGraphExtension(project.name)} (Copy)"
            ) { projectGroup, projectName ->
                try {
                    cloneProject(projectGroup ?: "", projectName, project)
                } catch (e: FileAlreadyExistsException) {
                    throw e // new project dialog will handle this
                } catch (e: Exception) {
                    JOptionPane.showMessageDialog(
                        ancestor,
                        "Project file failed to load: ${e.javaClass.simpleName} ${e.message}"
                    )
                    logger.warn("Project file ${project.name} failed to load", e)
                    return@displayNewProjectDialog
                }

                JOptionPane.showConfirmDialog(
                    ancestor,
                    "Do you wish to open the project that was just cloned?",
                    "Project Imported",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE
                ).takeIf { it == JOptionPane.YES_OPTION }?.run {
                    findProject(defaultTargetFolder(projectGroup ?: ""), "$projectName.paperproj")?.let {
                        requestOpenProject(it)
                    }
                }
            }
        }
    }

    /**
     * Headless-safe project creation for declarative WorkspaceActionDescriptor.onSubmit.
     * Returns true if created, false if the name is invalid or already exists.
     */
    fun createNewProject(targetFs: SandboxFileSystem, rawName: String): Boolean {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return false

        val baseName = VisionGraphProjectTree.stripGraphExtension(trimmed)
        if (baseName.isBlank()) return false

        val fileName = if (VisionGraphProjectTree.isGraphFileName(trimmed)) trimmed else "$baseName.paperproj"

        ensurePluginWorkspaceConfig()

        val effectivePath = defaultTargetFolder("")
        val root = targetFs.getPath("/")
        val projectPath = if (effectivePath.isEmpty()) root else root.resolve(effectivePath)
        targetFs.createDirectories(projectPath)

        val projectFile = projectPath.resolve(fileName)
        if (targetFs.exists(projectFile)) return false

        targetFs.writeText(
            projectFile,
            Json.encodeToString(
                VisionGraphProject(
                    Instant.now().toEpochMilli(),
                    effectivePath,
                    baseName,
                    JsonObject(emptyMap())
                )
            ),
            createParents = true
        )

        refresh()
        return true
    }

    /**
     * Headless-safe project import from uploaded bytes for declarative WorkspaceActionDescriptor.onSubmit.
     * Returns the imported file name on success, or null if invalid or already exists.
     */
    fun importProjectBytes(
        targetFs: SandboxFileSystem,
        originalFilename: String,
        bytes: ByteArray,
        targetNameOverride: String? = null
    ): String? {
        if (bytes.isEmpty() || !VisionGraphProjectTree.isGraphFileName(originalFilename)) return null

        val decoded = try {
            Json.decodeFromString<VisionGraphProject>(bytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            logger.warn("Failed to parse uploaded VisionGraph project '$originalFilename'", e)
            return null
        }

        val rawTarget = targetNameOverride?.trim()?.takeIf { it.isNotEmpty() } ?: originalFilename.trim()
        val baseName = VisionGraphProjectTree.stripGraphExtension(rawTarget)
        if (baseName.isBlank()) return null

        val fileName = if (VisionGraphProjectTree.isGraphFileName(rawTarget)) rawTarget else "$baseName.paperproj"

        ensurePluginWorkspaceConfig()

        val effectivePath = defaultTargetFolder("")
        val root = targetFs.getPath("/")
        val projectPath = if (effectivePath.isEmpty()) root else root.resolve(effectivePath)
        targetFs.createDirectories(projectPath)

        val projectFile = projectPath.resolve(fileName)
        if (targetFs.exists(projectFile)) return null

        targetFs.writeText(
            projectFile,
            Json.encodeToString(
                VisionGraphProject(
                    Instant.now().toEpochMilli(),
                    effectivePath,
                    baseName,
                    decoded.data
                )
            ),
            createParents = true
        )

        refresh()
        return fileName
    }

    fun importProject(path: String, name: String, file: File) {
        newProject(path, name, jsonElement = Json.decodeFromString<VisionGraphProject>(SysUtil.loadFileStr(file)).data)
    }

    fun cloneProject(path: String, newName: String, project: VisionGraphProjectTree.TreeNode.Project) {
        newProject(path, newName, jsonElement = Json.decodeFromString<VisionGraphProject>(readProjectFile(project)).data)
    }

    fun newProjectAsk(ancestor: Window) {
        SwingUtilities.invokeLater {
            VisionGraphDialogFactory.displayNewProjectDialog(
                ancestor,
                projectTree.projects,
                projectTree.folders,
            ) { projectGroup, projectName ->
                newProject(projectGroup ?: "", projectName)

                JOptionPane.showConfirmDialog(
                    ancestor,
                    "Do you wish to open the project that was just created?",
                    "Project Created",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE
                ).takeIf { it == JOptionPane.YES_OPTION }?.run {
                    findProject(defaultTargetFolder(projectGroup ?: ""), "$projectName.paperproj")?.let {
                        requestOpenProject(it)
                    }
                }
            }
        }
    }

    fun newProject(
        path: String,
        name: String,
        jsonElement: JsonElement? = null,
        appendExtension: Boolean = true,
        overwrite: Boolean = false
    ) {
        ensurePluginWorkspaceConfig()

        val effectivePath = defaultTargetFolder(path)
        val projectPath = if (effectivePath.isEmpty()) projectRoot else projectRoot.resolve(effectivePath)
        projectFs.createDirectories(projectPath)

        val fileName = if (appendExtension && !VisionGraphProjectTree.isGraphFileName(name)) "$name.paperproj" else name
        val projectFile = projectPath.resolve(fileName)

        if (!overwrite && projectFs.exists(projectFile)) {
            throw FileAlreadyExistsException(projectFile.toString())
        }

        projectFs.writeText(
            projectFile,
            prettyProjectJson.encodeToString(
                VisionGraphProject(
                    Instant.now().toEpochMilli(),
                    effectivePath,
                    name,
                    jsonElement ?: JsonObject(emptyMap())
                )
            ),
            createParents = true
        )

        refresh()
    }

    fun deleteProject(project: VisionGraphProjectTree.TreeNode.Project) {
        bulkDeleteProjects(project)
    }

    fun bulkDeleteProjects(vararg projects: VisionGraphProjectTree.TreeNode.Project) {
        for (project in projects) {
            val path = findProjectPath(project) ?: throw FileNotFoundException("Project $project not found in tree")
            projectFs.deleteIfExists(path)
        }

        refresh()
    }

    fun readProjectFile(project: VisionGraphProjectTree.TreeNode.Project) =
        projectFs.readText(
            findProjectPath(project) ?: throw FileNotFoundException("Project $project not found in tree")
        )

    fun requestOpenProject(project: VisionGraphProjectTree.TreeNode.Project) {
        onMainUpdate.once {
            openProject(project)
        }
    }

    fun previewProject(project: VisionGraphProjectTree.TreeNode.Project?) {
        onMainUpdate.once {
            if (project == null) {
                plugin.isRunningPreviewPipeline = false
                return@once
            }

            try {
                val sourceFile = latestSourcePathFor(project)
                if (!pluginFileSystem.exists(sourceFile)) return@once

                val source = pluginFileSystem.readText(sourceFile)
                val clazz = SinglePipelineCompiler.compilePipeline(source)

                previewPipelines.add(WeakReference(clazz))

                plugin.isRunningPreviewPipeline = true

                eocvSim.pipelineManagerApi.changePipelineAnonymous(clazz, force = true)
            } catch (e: Exception) {
                logger.warn("Failed to show pipeline preview for project ${project.name}", e)
                plugin.isRunningPreviewPipeline = false
                return@once
            }
        }
    }

    enum class UiMode {
        SKIKO,
        BROWSER,
        LWJGL
    }

    var uiMode: UiMode = UiMode.SKIKO

    internal fun setActiveProjectState(project: VisionGraphProjectTree.TreeNode.Project, decoded: VisionGraphProject) {
        currentPaperVisionProject = decoded
        currentProject = project
    }

    internal fun setActiveProjectNode(project: VisionGraphProjectTree.TreeNode.Project) {
        currentProject = project
    }

    internal fun updateActiveProjectJson(project: VisionGraphProjectTree.TreeNode.Project, json: JsonElement) {
        currentPaperVisionProject = paperVisionProjectFrom(project, json)
    }

    internal fun clearActiveProject() {
        currentProject = null
        isProjectOpen.set(false)
    }

    internal fun findProjectByRelativePath(normalizedRelPath: String): VisionGraphProjectTree.TreeNode.Project? {
        var targetNode = projects.firstOrNull {
            findProjectPath(it)?.toString()?.replace('\\', '/')?.trimStart('/') == normalizedRelPath
        }
        if (targetNode == null) {
            refresh()
            targetNode = projects.firstOrNull {
                findProjectPath(it)?.toString()?.replace('\\', '/')?.trimStart('/') == normalizedRelPath
            }
        }
        return targetNode
    }

    fun isWebEditorDirty(relativePath: String): Boolean =
        webEditorController.isDirty(relativePath)

    fun openProject(project: VisionGraphProjectTree.TreeNode.Project) {
        if (eocvSim.runtimeMode == EOCVSimApi.RuntimeMode.HEADLESS) {
            logger.warn("VisionGraph visual editor is not available in headless CLI mode.")
            return
        }

        if (eocvSim.runtimeMode == EOCVSimApi.RuntimeMode.SERVER) {
            val rel = findProjectPath(project)?.toString()?.replace('\\', '/')?.trimStart('/') ?: "${project.name}.paperproj"
            webEditorController.openWebByRelativePath(rel)
            return
        }

        if (!isProjectOpen.compareAndSet(false, true) || VisionGraphProcessRunner.isRunning) {
            logger.warn("Ignoring duplicate openProject call for ${project.name}")
            return
        }

        logger.info("Opening ${project.name} (runtimeMode=${eocvSim.runtimeMode}, uiMode=$uiMode)")

        try {
            currentPaperVisionProject = Json.decodeFromString<VisionGraphProject>(readProjectFile(project))
            currentProject = project

            when (uiMode) {
                UiMode.SKIKO -> desktopLauncher.openWithSkiko(project)
                UiMode.BROWSER -> desktopLauncher.openWithBrowser()
                UiMode.LWJGL -> desktopLauncher.openWithLwjgl()
            }
        } catch (t: Throwable) {
            isProjectOpen.set(false)
            throw t
        }
    }

    fun openGraphAction(graphNode: VisionGraphProjectTree.TreeNode.Project): WorkspaceActionResult {
        if (eocvSim.runtimeMode == EOCVSimApi.RuntimeMode.HEADLESS) {
            return WorkspaceActionResult(
                success = false,
                message = "VisionGraph visual editor is not available in headless CLI mode."
            )
        }
        val rel = findProjectPath(graphNode)?.toString()?.replace('\\', '/')?.trimStart('/')
            ?: "${graphNode.name}.paperproj"
        return WorkspaceActionResult(
            success = true,
            openUrl = "#code:$rel",
            refreshWorkspace = false
        )
    }

    fun openGraphWebByRelativePath(relativePath: String): WebEditorOpenResult =
        webEditorController.openWebByRelativePath(relativePath)

    fun openGraphCanvasByRelativePath(relativePath: String): CanvasEditorOpenResult =
        webEditorController.openCanvasByRelativePath(relativePath)

    fun saveCurrentWebEditor(relativePath: String): WorkspaceActionResult =
        webEditorController.saveCurrent(relativePath)

    fun discardWebEditorChanges(relativePath: String) =
        webEditorController.discardChanges(relativePath)

    fun closeWebEditorIfMatching(relativePath: String) =
        webEditorController.closeIfMatching(relativePath)

    fun saveCurrentProject(json: JsonElement) {
        val project = currentProject ?: return
        val path = findProjectPath(project) ?: return

        logger.info("Saving $path")

        projectFs.writeText(
            path,
            prettyProjectJson.encodeToString(paperVisionProjectFrom(project, json)),
            createParents = true
        )
        syncGraphsToPipelineManager()
    }

    fun findProject(path: String, name: String): VisionGraphProjectTree.TreeNode.Project? {
        val paths = path.split("/").filter { it.isNotBlank() }

        // Start at the root of the project tree
        var currentNode: VisionGraphProjectTree.TreeNode = projectTree.rootTree

        if (path.isNotBlank() || path != "/") {
            // Traverse the path segments
            for (segment in paths) {
                if (currentNode is VisionGraphProjectTree.TreeNode.Folder) {
                    // Find the subfolder with the matching segment name
                    val nextNode = currentNode.nodes.find { it.name == segment }
                    if (nextNode != null) {
                        currentNode = nextNode
                    } else {
                        // If the segment is not found, return null
                        return null
                    }
                } else {
                    // If we encounter a non-folder node before the path is fully traversed, return null
                    return null
                }
            }
        }

        // At the end of the path, check for a project with the given name
        if (currentNode is VisionGraphProjectTree.TreeNode.Folder) {
            return currentNode.nodes.find {
                it is VisionGraphProjectTree.TreeNode.Project && it.name == name
            } as? VisionGraphProjectTree.TreeNode.Project
        }

        // If the final node is not a folder or doesn't contain the project, return null
        return null
    }

    fun findProjectFolderPath(project: VisionGraphProjectTree.TreeNode.Project) =
        findProjectPath(project)?.toAbsolutePath()?.parent

    fun findProjectPath(project: VisionGraphProjectTree.TreeNode.Project) =
        findProjectPath(project, projectTree.rootTree, projectRoot)

    private fun findProjectPath(
        targetProject: VisionGraphProjectTree.TreeNode.Project,
        currentNode: VisionGraphProjectTree.TreeNode,
        currentPath: Path
    ): Path? {
        return when (currentNode) {
            is VisionGraphProjectTree.TreeNode.Folder -> {
                for (node in currentNode.nodes) {
                    val path = findProjectPath(targetProject, node, currentPath.resolve(currentNode.name))
                    if (path != null) {
                        return path
                    }
                }
                null
            }

            is VisionGraphProjectTree.TreeNode.Project -> {
                if (currentNode == targetProject) {
                    return currentPath.resolve(currentNode.name)
                }
                null
            }
        }
    }

    private fun scopedProjectPath(projectPath: String): String =
        "${eocvSim.workspaceApi.projectName}::$projectPath"

    private fun parseScopedProjectPath(scoped: String): Pair<String?, String> {
        val parts = scoped.split("::", limit = 2)
        return if (parts.size == 2) parts[0] to parts[1] else null to scoped
    }

    fun sendRecoveryProject(
        projectNode: VisionGraphProjectTree.TreeNode.Project,
        tree: JsonElement
    ) {
        val rawPath = findProjectPath(projectNode)?.toString() ?: return
        val project = paperVisionProjectFrom(projectNode, tree)
        val payload = Json.encodeToString(project)

        eocvSim.recoveryApi.recordSnapshot(
            originalPath = rawPath,
            label = projectNode.name,
            contentHash = payload.hashCodeString,
            payload = payload
        )
    }

    fun discardCurrentRecovery() {
        val current = currentProject ?: return
        val rawPath = findProjectPath(current)?.toString() ?: return

        logger.info("Discarding recovery for $rawPath")
        eocvSim.recoveryApi.clearSnapshot(rawPath)
    }

    private fun recoverFromEntry(entry: RecoveryEntry): Boolean {
        val project = runCatching {
            Json.decodeFromString<VisionGraphProject>(entry.payload)
        }.onFailure {
            logger.warn("Failed to decode recovered VisionGraphProject for ${entry.originalPath}", it)
        }.getOrNull() ?: return false

        val projectPath = projectFs.getPath(entry.originalPath)
        if (projectFs.exists(projectPath)) {
            projectFs.delete(projectPath)
        }

        newProject(
            project.path,
            project.name,
            jsonElement = project.data,
            appendExtension = false,
            overwrite = true
        )
        refresh()
        logger.info("Recovered project ${entry.originalPath} from ${entry.timestamp}")
        return true
    }

    private fun cacheBasePathFor(project: VisionGraphProjectTree.TreeNode.Project?): Pair<Path, String> {
        if (project == null) {
            return workspaceCacheRoot to "unsaved_project_${System.currentTimeMillis()}"
        }
        val relDir = (findProjectFolderPath(project)?.toString() ?: "")
            .replace('\\', '/')
            .trim('/')
        val dir = if (relDir.isEmpty()) workspaceCacheRoot else workspaceCacheRoot.resolve(relDir)
        val baseName = VisionGraphProjectTree.stripGraphExtension(project.name)
        return dir to baseName
    }

    private fun latestSourcePathFor(project: VisionGraphProjectTree.TreeNode.Project?): Path {
        val (dir, baseName) = cacheBasePathFor(project)
        return dir.resolve("$baseName.java")
    }

    private fun latestHashPathFor(project: VisionGraphProjectTree.TreeNode.Project): Path {
        val (dir, baseName) = cacheBasePathFor(project)
        return dir.resolve("$baseName.sha256")
    }

    private fun computePaperProjHash(project: VisionGraphProjectTree.TreeNode.Project): String? {
        return runCatching {
            val content = readProjectFile(project)
            val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    private fun isCacheValid(project: VisionGraphProjectTree.TreeNode.Project, currentHash: String?): Boolean {
        if (currentHash == null) return false
        val srcPath = latestSourcePathFor(project)
        val hashPath = latestHashPathFor(project)
        if (!pluginFileSystem.exists(srcPath) || !pluginFileSystem.exists(hashPath)) return false
        return runCatching { pluginFileSystem.readText(hashPath).trim() == currentHash }.getOrDefault(false)
    }

    fun saveLatestSource(source: String, project: VisionGraphProjectTree.TreeNode.Project? = currentProject) {
        val sourceFile = latestSourcePathFor(project)
        pluginFileSystem.writeText(sourceFile, source, createParents = true)
        if (project != null) {
            computePaperProjHash(project)?.let { hash ->
                pluginFileSystem.writeText(latestHashPathFor(project), hash, createParents = true)
            }
        }
    }

    private fun graphClassNameFor(
        graphNode: VisionGraphProjectTree.TreeNode.Project,
        duplicateBaseNames: Set<String>
    ): String {
        val baseName = VisionGraphProjectTree.stripGraphExtension(graphNode.name)
        val rawName = if (baseName in duplicateBaseNames) {
            val folder = (findProjectFolderPath(graphNode)?.fileName?.toString() ?: "").trim()
            if (folder.isNotEmpty()) "${folder}_$baseName" else baseName
        } else {
            baseName
        }
        return rawName.toValidIdentifier().ifBlank { "VisionGraphPipeline" }
    }

    private fun compilePreviewOrPlaceholderClass(
        graphNode: VisionGraphProjectTree.TreeNode.Project,
        duplicateBaseNames: Set<String>
    ): Class<out OpenCvPipeline>? {
        val className = graphClassNameFor(graphNode, duplicateBaseNames)
        val sourceFile = latestSourcePathFor(graphNode)

        if (pluginFileSystem.exists(sourceFile)) {
            try {
                val cachedSource = pluginFileSystem.readText(sourceFile)
                val compiled = SinglePipelineCompiler.compilePipeline(cachedSource)
                if (compiled.simpleName == className) {
                    return compiled
                }
                // Rewrite public class name to match graph name if it differs
                val renamedSource = cachedSource.replaceFirst(
                    Regex("\\bpublic\\s+class\\s+${Regex.escape(compiled.simpleName)}\\b"),
                    "public class $className"
                )
                return SinglePipelineCompiler.compilePipeline(renamedSource)
            } catch (e: Exception) {
                logger.warn("Failed to compile cached preview for ${graphNode.name}, falling back to placeholder", e)
            }
        }

        val placeholderSource = """
            import android.graphics.Canvas;
            import android.graphics.Color;
            import android.graphics.Paint;
            import org.firstinspires.ftc.robotcore.external.Telemetry;
            import org.opencv.core.Mat;
            import org.openftc.easyopencv.OpenCvPipeline;

            public class $className extends OpenCvPipeline {
                private final Telemetry telemetry;
                private final Paint paint = new Paint();

                public $className(Telemetry telemetry) {
                    this.telemetry = telemetry;
                    paint.setColor(Color.WHITE);
                    paint.setTextSize(20f);
                    paint.setAntiAlias(true);
                }

                @Override
                public Mat processFrame(Mat input) {
                    telemetry.addLine("VisionGraph: $className");
                    telemetry.addLine("Press 'Edit Graph' to edit.");
                    telemetry.update();
                    return input;
                }

                @Override
                public void onDrawFrame(Canvas canvas, int onscreenWidth, int onscreenHeight, float scaleBmpPxToCanvasPx, float scaleCanvasDensity, Object userContext) {
                    canvas.drawText("Press 'Edit Graph' to edit", 12f, 28f, paint);
                }
            }
        """.trimIndent()

        return try {
            SinglePipelineCompiler.compilePipeline(placeholderSource)
        } catch (e: Exception) {
            logger.warn("Failed to compile placeholder pipeline for ${graphNode.name}", e)
            null
        }
    }

    fun syncGraphsToPipelineManager() {
        val snapshotProjects = projects.toList()
        val baseNameCounts = snapshotProjects
            .groupingBy { VisionGraphProjectTree.stripGraphExtension(it.name) }
            .eachCount()
        val duplicateBaseNames = baseNameCounts.filterValues { it > 1 }.keys

        data class StaleEntry(
            val node: VisionGraphProjectTree.TreeNode.Project,
            val className: String,
            val hash: String,
            val pathKey: String
        )

        val staleEntries = mutableListOf<StaleEntry>()
        for (graphNode in snapshotProjects) {
            val hash = computePaperProjHash(graphNode) ?: continue
            val pathKey = findProjectPath(graphNode)?.toString() ?: graphNode.name
            if (!isCacheValid(graphNode, hash) && failedCodeGenHashes[pathKey] != hash) {
                staleEntries.add(
                    StaleEntry(
                        node = graphNode,
                        className = graphClassNameFor(graphNode, duplicateBaseNames),
                        hash = hash,
                        pathKey = pathKey
                    )
                )
            }
        }

        if (staleEntries.isNotEmpty() && codegenInFlight.compareAndSet(false, true)) {
            codegenExecutor.submit {
                var anyUpdated = false
                val tempDir = Files.createTempDirectory("vg-headless-codegen").toFile()
                try {
                    val tasks = mutableListOf<VisionGraphIpcMain.CodeGenTask>()
                    val taskMeta = mutableListOf<Pair<StaleEntry, java.io.File>>()
                    for ((idx, entry) in staleEntries.withIndex()) {
                        val decoded = runCatching {
                            Json.decodeFromString<VisionGraphProject>(readProjectFile(entry.node))
                        }.getOrNull()
                        if (decoded == null) {
                            failedCodeGenHashes[entry.pathKey] = entry.hash
                            continue
                        }
                        val inFile = java.io.File(tempDir, "in_$idx.json")
                        val outFile = java.io.File(tempDir, "out_$idx.java")
                        inFile.writeText(Json.encodeToString(decoded.data))
                        tasks.add(
                            VisionGraphIpcMain.CodeGenTask(
                                className = entry.className,
                                inputJsonPath = inFile.absolutePath,
                                outputJavaPath = outFile.absolutePath
                            )
                        )
                        taskMeta.add(entry to outFile)
                    }

                    if (tasks.isNotEmpty()) {
                        val manifestFile = java.io.File(tempDir, "manifest.json")
                        manifestFile.writeText(Json.encodeToString(tasks))

                        val exitCode = JavaProcess.execClasspath(
                            VisionGraphIpcMain::class.java,
                            SLF4JIOReceiver(logger),
                            classpath,
                            listOf("-Djava.awt.headless=true"),
                            listOf("--codegen=${manifestFile.absolutePath}")
                        )
                        logger.info("Headless batch codegen finished with exit code {} ({} graphs)", exitCode, tasks.size)

                        for ((entry, outFile) in taskMeta) {
                            if (outFile.exists()) {
                                val generated = outFile.readText()
                                pluginFileSystem.writeText(latestSourcePathFor(entry.node), generated, createParents = true)
                                pluginFileSystem.writeText(latestHashPathFor(entry.node), entry.hash, createParents = true)
                                failedCodeGenHashes.remove(entry.pathKey)
                                anyUpdated = true
                            } else {
                                failedCodeGenHashes[entry.pathKey] = entry.hash
                            }
                        }
                    }
                } catch (e: Exception) {
                    logger.warn("Headless batch codegen failed", e)
                } finally {
                    tempDir.deleteRecursively()
                    codegenInFlight.set(false)
                }

                if (anyUpdated) {
                    syncGraphsToPipelineManager()
                }
            }
        }

        onMainUpdate.once {
            val pm = eocvSim.pipelineManagerApi

            for (oldClass in registeredGraphClasses) {
                pm.setPipelineAction(oldClass, null)
            }
            pm.removeAllPipelinesFrom(PipelineManagerApi.PipelineSource.PLUGIN)
            registeredGraphClasses.clear()

            for (graphNode in snapshotProjects) {
                val clazz = compilePreviewOrPlaceholderClass(graphNode, duplicateBaseNames) ?: continue
                pm.addPipelineClass(
                    clazz,
                    PipelineManagerApi.PipelineSource.PLUGIN,
                    hidden = false
                )
                pm.setPipelineAction(
                    clazz,
                    PipelineManagerApi.PipelineActionDescriptor(
                        label = "Edit Graph",
                        apiIcon = org.deltacv.eocvsim.plugin.api.ApiIcon.GRAPH,
                        tooltip = "Open ${graphNode.name} in the VisionGraph node editor",
                        onSubmit = { _ -> openGraphAction(graphNode) }
                    )
                )
                registeredGraphClasses.add(clazz)
            }
        }
    }

    fun exportGraphJavaToProjectSources(className: String, javaSource: String, packagePath: String = ""): Path {
        val srcRoot = eocvSim.workspaceApi.sourcesRelativePath.trim().trim('/').ifEmpty { "." }
        val pkgRel = packagePath.trim().trim('/').replace('.', '/')
        val targetRel = listOf(srcRoot, pkgRel, "$className.java")
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")
        return projectFs.writeText(targetRel, javaSource, createParents = true)
    }

    fun hasLegacySandboxProjects(): Boolean =
        pluginFileSystem.listFiles("/", recursive = true, extension = "paperproj")
            .any { !it.toString().startsWith("/.latest_source/") }

    fun migrateLegacySandboxProjects(): Int {
        ensurePluginWorkspaceConfig()
        val legacyFiles = pluginFileSystem.listFiles("/", recursive = true, extension = "paperproj")
            .filter { !it.toString().startsWith("/.latest_source/") }
        var migrated = 0
        for (legacyPath in legacyFiles) {
            val rel = legacyPath.toString().trimStart('/')
            val targetRel = if (graphsRelativeRoot == ".") rel else "$graphsRelativeRoot/$rel"
            val targetPath = projectFs.getPath(targetRel)
            if (!projectFs.exists(targetPath)) {
                projectFs.writeBytes(targetPath, pluginFileSystem.readAllBytes(legacyPath), createParents = true)
                migrated++
            }
        }
        if (migrated > 0) refresh()
        return migrated
    }

    fun closeCurrentProject() {
        currentProject = null
    }

}



