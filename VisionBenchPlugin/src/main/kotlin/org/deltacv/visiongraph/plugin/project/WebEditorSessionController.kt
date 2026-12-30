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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.deltacv.common.util.loggerForThis
import org.deltacv.eocvsim.plugin.api.EOCVSimApi
import org.deltacv.eocvsim.plugin.api.PluginProxyHandle
import org.deltacv.eocvsim.plugin.api.PluginProxyTarget
import org.deltacv.eocvsim.plugin.api.WorkspaceActionResult
import org.deltacv.visiongraph.plugin.VisionGraphProcessRunner
import org.deltacv.visiongraph.plugin.engine.message.response.SwitchProjectResponse
import org.deltacv.visiongraph.plugin.remoteui.browser.BrowserUiFrontend
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Manages the hosted web editor session (`WebProxyApi`), dirty state tracking,
 * hot project switching, and crash auto-restart for [VisionGraphProjectManager].
 */
internal class WebEditorSessionController(
    private val manager: VisionGraphProjectManager,
    private val eocvSim: EOCVSimApi,
    private val classpath: String
) {
    private val logger by loggerForThis()
    private val webEditorLock = Any()

    @Volatile
    private var activeWebProxyBasePath: String? = null

    @Volatile
    private var activeWebProxyDir: String? = null

    @Volatile
    private var activeRelativePath: String? = null

    @Volatile
    private var currentProjectDirty: Boolean = false

    @Volatile
    private var latestUnsavedJson: JsonElement? = null

    @Volatile
    private var intentionalWebStop: Boolean = false

    @Volatile
    private var lastCrashRestartAtMs: Long = 0L

    @Volatile
    private var consecutiveCrashRestarts: Int = 0

    fun onEditorChange(json: JsonElement) {
        latestUnsavedJson = json
        setCurrentDirty(true)
    }

    fun clearDirtyAndUnsaved() {
        latestUnsavedJson = null
        setCurrentDirty(false)
    }

    fun isDirty(relativePath: String): Boolean {
        val normalized = normalizePath(relativePath)
        return currentRelativePath() == normalized && currentProjectDirty
    }

    fun openByRelativePath(relativePath: String): WorkspaceActionResult {
        if (eocvSim.runtimeMode != EOCVSimApi.RuntimeMode.SERVER) {
            return WorkspaceActionResult(
                success = false,
                message = "Inline web editor is only available in server mode."
            )
        }
        val normalized = normalizePath(relativePath)

        synchronized(webEditorLock) {
            val currentRel = currentRelativePath()
            val existingDir = activeWebProxyDir
            if (manager.isProjectOpen.get() && VisionGraphProcessRunner.isRunning && currentRel == normalized && existingDir != null) {
                return WorkspaceActionResult(success = true, openUrl = existingDir, refreshWorkspace = false)
            }

            val targetNode = manager.findProjectByRelativePath(normalized) ?: return WorkspaceActionResult(
                success = false,
                message = "VisionGraph file not found in project: $normalized"
            )

            // Daemon already running: hot-swap the active project in-place instead of restarting the JVM
            if (manager.isProjectOpen.get() && VisionGraphProcessRunner.isRunning && existingDir != null) {
                return try {
                    val decoded = Json.decodeFromString<VisionGraphProject>(manager.readProjectFile(targetNode))
                    manager.setActiveProjectState(targetNode, decoded)
                    activeRelativePath = normalized
                    clearDirtyAndUnsaved()
                    VisionGraphProcessRunner.paperVisionEngine.sendResponse(SwitchProjectResponse(decoded.data))
                    WorkspaceActionResult(
                        success = true,
                        openUrl = existingDir,
                        refreshWorkspace = false
                    )
                } catch (t: Throwable) {
                    logger.error("Failed to switch VisionGraph daemon project to $normalized", t)
                    WorkspaceActionResult(
                        success = false,
                        message = "Failed to switch VisionGraph project: ${t.message ?: t.javaClass.simpleName}"
                    )
                }
            }

            if (manager.isProjectOpen.get() || VisionGraphProcessRunner.isRunning) {
                closeLocked()
            }

            if (!manager.isProjectOpen.compareAndSet(false, true)) {
                return WorkspaceActionResult(
                    success = false,
                    message = "VisionGraph editor is busy."
                )
            }

            return try {
                val decoded = Json.decodeFromString<VisionGraphProject>(manager.readProjectFile(targetNode))
                manager.setActiveProjectState(targetNode, decoded)
                activeRelativePath = normalized
                openWithServerWebProxy()
                WorkspaceActionResult(
                    success = true,
                    openUrl = activeWebProxyDir ?: activeWebProxyBasePath,
                    refreshWorkspace = false
                )
            } catch (t: Throwable) {
                manager.isProjectOpen.set(false)
                manager.clearActiveProject()
                logger.error("Failed to open VisionGraph inline editor for $normalized", t)
                WorkspaceActionResult(
                    success = false,
                    message = "Failed to open VisionGraph editor: ${t.message ?: t.javaClass.simpleName}"
                )
            }
        }
    }

    fun saveCurrent(relativePath: String): WorkspaceActionResult {
        val normalized = normalizePath(relativePath)
        synchronized(webEditorLock) {
            if (currentRelativePath() != normalized || !VisionGraphProcessRunner.isRunning) {
                return WorkspaceActionResult(success = false, message = "VisionGraph editor is not active for $normalized")
            }
            manager.findProjectByRelativePath(normalized)?.let { freshNode ->
                if (manager.currentProject !== freshNode) {
                    manager.setActiveProjectNode(freshNode)
                }
            }
            val unsaved = latestUnsavedJson
            if (unsaved != null) {
                manager.saveCurrentProject(unsaved)
                manager.discardCurrentRecovery()
                latestUnsavedJson = null
            }
            setCurrentDirty(false)
            return WorkspaceActionResult(success = true, message = "Saved $normalized")
        }
    }

    fun discardChanges(relativePath: String) {
        val normalized = normalizePath(relativePath)
        synchronized(webEditorLock) {
            if (currentRelativePath() == normalized) {
                manager.discardCurrentRecovery()
                clearDirtyAndUnsaved()
            }
        }
    }

    fun closeIfMatching(relativePath: String) {
        val normalized = normalizePath(relativePath)
        synchronized(webEditorLock) {
            if (currentRelativePath() == normalized) {
                // Keep daemon warm for instant subsequent opens; just clear active project/dirty state
                clearDirtyAndUnsaved()
                activeRelativePath = null
                manager.clearActiveProject()
            }
        }
    }

    private fun closeLocked() {
        intentionalWebStop = true
        val exitLatch = CountDownLatch(1)
        val listener = VisionGraphProcessRunner.onPaperVisionExit.once {
            exitLatch.countDown()
        }
        runCatching { VisionGraphProcessRunner.stopPaperVision() }
        if (VisionGraphProcessRunner.isRunning || manager.isProjectOpen.get()) {
            exitLatch.await(3000L, TimeUnit.MILLISECONDS)
        } else {
            VisionGraphProcessRunner.onPaperVisionExit.removeListener(listener)
        }
        manager.isProjectOpen.set(false)
        activeWebProxyBasePath = null
        activeWebProxyDir = null
        currentProjectDirty = false
        latestUnsavedJson = null
        manager.clearActiveProject()
    }

    private fun openWithServerWebProxy(): String {
        val browserFrontend = BrowserUiFrontend(hostedMode = true)
        val proxyHandle = eocvSim.webProxyApi.registerProxy(
            PluginProxyTarget(
                id = "editor",
                httpHandler = browserFrontend.createHttpHandler(),
                wsHandler = browserFrontend.createWsHandler()
            )
        )
        intentionalWebStop = false
        consecutiveCrashRestarts = 0
        activeWebProxyDir = proxyHandle.basePath
        activeWebProxyBasePath = "${proxyHandle.basePath}index.html"
        VisionGraphProcessRunner.remoteUiHost.attachFrontend(browserFrontend)

        attachWebExitHandler(proxyHandle, browserFrontend)

        VisionGraphProcessRunner.execPaperVision(classpath, remoteUi = true, hosted = true)
        return activeWebProxyBasePath ?: proxyHandle.basePath
    }

    private fun attachWebExitHandler(
        proxyHandle: PluginProxyHandle,
        browserFrontend: BrowserUiFrontend
    ) {
        VisionGraphProcessRunner.onPaperVisionExit.once {
            synchronized(webEditorLock) {
                val exitCode = VisionGraphProcessRunner.lastExitCode
                val activeNode = manager.currentProject
                if (!intentionalWebStop && activeNode != null && exitCode != 0) {
                    val now = System.currentTimeMillis()
                    if (now - lastCrashRestartAtMs > 15_000L) {
                        consecutiveCrashRestarts = 0
                    }
                    if (consecutiveCrashRestarts < 3) {
                        consecutiveCrashRestarts++
                        lastCrashRestartAtMs = now
                        latestUnsavedJson?.let { unsaved ->
                            manager.updateActiveProjectJson(activeNode, unsaved)
                        }
                        logger.warn(
                            "VisionGraph daemon exited unexpectedly (code={}), restarting in-place (attempt {}/3)",
                            exitCode,
                            consecutiveCrashRestarts
                        )
                        attachWebExitHandler(proxyHandle, browserFrontend)
                        VisionGraphProcessRunner.execPaperVision(classpath, remoteUi = true, hosted = true)
                        return@synchronized
                    }
                    logger.error("VisionGraph daemon crashed repeatedly; stopping auto-restart")
                }

                manager.isProjectOpen.set(false)
                activeWebProxyBasePath = null
                activeWebProxyDir = null
                activeRelativePath = null
                clearDirtyAndUnsaved()
                VisionGraphProcessRunner.remoteUiHost.attachFrontend(null)
                runCatching { proxyHandle.close() }
                browserFrontend.stop()
            }
        }
    }

    private fun setCurrentDirty(dirty: Boolean) {
        currentProjectDirty = dirty
        val rel = currentRelativePath() ?: return
        eocvSim.workspaceApi.notifyFileEditorDirtyChanged(rel, dirty)
    }

    private fun currentRelativePath(): String? =
        activeRelativePath
            ?: manager.currentProject?.let { manager.findProjectPath(it) }?.toString()?.let(::normalizePath)

    private fun normalizePath(path: String): String =
        path.replace('\\', '/').trimStart('/')
}
