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

package org.deltacv.visiongraph.plugin.previz

import org.deltacv.eocvsim.plugin.api.EOCVSimApi
import org.deltacv.eocvsim.plugin.api.PipelineManagerApi
import org.deltacv.eocvsim.stream.ImageStreamer
import org.deltacv.eocvsim.virtualreflect.VirtualReflectContext
import org.deltacv.eocvsim.virtualreflect.jvm.JvmVirtualReflection
import org.deltacv.visiongraph.plugin.VisionGraphProcessRunner
import org.deltacv.visiongraph.plugin.engine.EOCVSimIpcEngine
import org.deltacv.visiongraph.engine.client.response.PrevizClearErrorResponse
import org.deltacv.visiongraph.engine.client.response.PrevizRuntimeErrorResponse
import org.deltacv.visiongraph.plugin.engine.message.response.StopPrevizResponse
import org.deltacv.visiongraph.plugin.project.VisionGraphProjectManager
import org.deltacv.visiongraph.util.loggerForThis
import org.openftc.easyopencv.OpenCvPipeline
import org.openftc.easyopencv.OpenCvPipelineWrapper

private fun PipelineManagerApi.currentOpenCvPipeline(): OpenCvPipeline? =
    (currentPipelineInstance as? OpenCvPipelineWrapper)?.pipeline

class EOCVSimPrevizSession(
    val sessionName: String,
    val eocvSimApi: EOCVSimApi,
    val projectManager: VisionGraphProjectManager,
    val streamer: ImageStreamer = NoOpEngineImageStreamer,
    initialSourceCode: String,
    initialLineToNodeId: Map<Int, Int> = emptyMap()
) {

    var previzRunning = false
        private set

    private var allClasses = mutableSetOf<Class<*>>()

    private var latestClass: PipelineManagerApi.PipelineClass? = null
    private var latestSourceCode: String? = null
    @Volatile
    private var latestLineToNodeId: Map<Int, Int> = initialLineToNodeId
    @Volatile
    private var timedOutOrErrored = false
    @Volatile
    private var lastReportedErrorSig: String? = null

    var latestPipeline: OpenCvPipeline? = null
        private set
    var latestVirtualReflect: VirtualReflectContext? = null
        private set

    val logger by loggerForThis()

    private var isChangingPipeline = false

    @Volatile
    private var controlHandle: PipelineManagerApi.PipelineControlHandle? = null

    @Volatile
    private var lastWatchdogRenewMs: Long = 0L

    init {
        controlHandle = eocvSimApi.pipelineManagerApi.acquirePipelineControl(
            reason = "Live Previz ($sessionName)",
            ttlMs = 5000L,
            suppressOutputPrompts = true,
            onReleaseRequested = {
                stopPreviz()
            }
        )
        controlHandle?.onPipelineException { info ->
            if (!previzRunning) return@onPipelineException
            val targetClass = latestClass
            if (targetClass != null && info.pipeline.clazz != targetClass && info.pipeline.clazz.name != sessionName) {
                return@onPipelineException
            }
            timedOutOrErrored = true
            val nodeId = resolveNodeIdFromThrowable(info.throwable)
            val (title, summary) = formatErrorSummary(info.throwable)
            val sig = "$nodeId|$title|$summary"
            if (sig == lastReportedErrorSig) return@onPipelineException
            lastReportedErrorSig = sig
            runCatching {
                VisionGraphProcessRunner.paperVisionEngine.sendResponse(
                    PrevizRuntimeErrorResponse(
                        previzName = sessionName,
                        nodeId = nodeId,
                        title = title,
                        summary = summary,
                        stackTrace = info.message
                    )
                )
            }
        }
        controlHandle?.onPipelineTimeout {
            if (!previzRunning) return@onPipelineTimeout
            timedOutOrErrored = true
            runCatching {
                VisionGraphProcessRunner.paperVisionEngine.sendResponse(
                    PrevizRuntimeErrorResponse(
                        previzName = sessionName,
                        nodeId = null,
                        title = "Pipeline Timeout",
                        summary = "Previz pipeline '$sessionName' exceeded the execution timeout and fell back to DefaultPipeline.",
                        stackTrace = ""
                    )
                )
            }
        }
        lastWatchdogRenewMs = System.currentTimeMillis()

        eocvSimApi.mainLoopHook { hook ->
            if (!previzRunning || !VisionGraphProcessRunner.isRunning) {
                hook.detach()
                controlHandle?.release()
                controlHandle = null
                return@mainLoopHook
            }
            val now = System.currentTimeMillis()
            if (now - lastWatchdogRenewMs >= 1500L) {
                lastWatchdogRenewMs = now
                controlHandle?.renew()
            }
        }

        VisionGraphProcessRunner.onPaperVisionExit.once {
            stopPreviz()
        }

        startPreviz(initialSourceCode, initialLineToNodeId)
    }

    private fun startPreviz(sourceCode: String, lineToNodeId: Map<Int, Int>) {
        previzRunning = true

        logger.info("Starting previz session $sessionName with streamer ${streamer.javaClass.simpleName}")

        refreshPreviz(sourceCode, lineToNodeId)
    }

    fun refreshPreviz(sourceCode: String, lineToNodeId: Map<Int, Int> = emptyMap()) {
        if (!previzRunning) return

        timedOutOrErrored = false
        lastReportedErrorSig = null
        latestLineToNodeId = lineToNodeId
        projectManager.plugin.isRunningPreviewPipeline = false

        projectManager.saveLatestSource(sourceCode)

        eocvSimApi.mainLoopHook.once {
            logger.info("Refreshing previz session $sessionName with new source code")

            val newClass = try {
                SinglePipelineCompiler.compilePipeline(sourceCode)
            } catch(e: Exception) {
                logger.error("Exception while building new source code", e)
                val (title, summary) = formatErrorSummary(e)
                runCatching {
                    VisionGraphProcessRunner.paperVisionEngine.sendResponse(
                        PrevizRuntimeErrorResponse(
                            previzName = sessionName,
                            nodeId = null,
                            title = "Compile Error ($title)",
                            summary = summary,
                            stackTrace = e.stackTraceToString()
                        )
                    )
                }
                return@once
            }

            latestClass = newClass
            allClasses.add(newClass)

            latestSourceCode = sourceCode

            if (streamer is EOCVSimEngineImageStreamer) {
                streamer.refreshed()
            }

            latestClass?.let { eocvSimApi.pipelineManagerApi.removePipeline(it, PipelineManagerApi.PipelineSource.CLASSPATH) }

            eocvSimApi.pipelineManagerApi.addPipelineInstantiator(
                newClass,
                StreamableNoReflectPipelineInstantiator(eocvSimApi.owner, streamer)
            )

            isChangingPipeline = true

            eocvSimApi.mainLoopHook.once {
                eocvSimApi.pipelineManagerApi.changePipelineAnonymous(
                    newClass,
                    force = true
                )
                if (eocvSimApi.pipelineManagerApi.isPaused) {
                    eocvSimApi.pipelineManagerApi.resume()
                }

                eocvSimApi.mainLoopHook.once {
                    // defer to next frame to deactivate after eocv sim activates
                    if (eocvSimApi.runtimeMode == EOCVSimApi.RuntimeMode.DESKTOP) {
                        eocvSimApi.visualizerApi.viewportApi.deactivate()
                    }
                }

                latestPipeline = eocvSimApi.pipelineManagerApi.currentOpenCvPipeline()
                latestVirtualReflect = latestPipeline?.let { JvmVirtualReflection.contextOf(it) }

                isChangingPipeline = false
                if (!timedOutOrErrored) {
                    runCatching {
                        VisionGraphProcessRunner.paperVisionEngine.sendResponse(
                            PrevizClearErrorResponse(sessionName)
                        )
                    }
                }
            }
        }
    }

    fun handlePrevizPing() {
        controlHandle?.renew()
        lastWatchdogRenewMs = System.currentTimeMillis()
        eocvSimApi.mainLoopHook.once {
            if (!isChangingPipeline &&
                !timedOutOrErrored &&
                eocvSimApi.pipelineManagerApi.currentOpenCvPipeline()?.javaClass != latestClass &&
                latestSourceCode != null
            ) {
                refreshPreviz(latestSourceCode!!, latestLineToNodeId)
            }
        }
    }

    private fun resolveNodeIdFromThrowable(throwable: Throwable): Int? {
        val map = latestLineToNodeId
        if (map.isEmpty()) return null
        val visited = HashSet<Throwable>()
        var current: Throwable? = throwable
        while (current != null && visited.add(current)) {
            for (frame in current.stackTrace) {
                if ((frame.className == sessionName || frame.className.startsWith("$sessionName$")) &&
                    frame.lineNumber > 0
                ) {
                    map[frame.lineNumber]?.let { return it }
                }
            }
            current = current.cause
        }
        return null
    }

    private fun formatErrorSummary(throwable: Throwable): Pair<String, String> {
        val root = generateSequence(throwable) { it.cause }.last()
        val title = root::class.java.simpleName.ifBlank { "Runtime Error" }
        val rawMsg = (root.message ?: throwable.message ?: "Unexpected runtime error").trim()
        val cvIdx = rawMsg.indexOf("error: (")
        val cleaned = if (cvIdx >= 0) {
            rawMsg.substring(cvIdx)
                .removePrefix("error: ")
                .substringBefore(" in function ")
                .trim()
        } else {
            rawMsg.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { title }
        }
        return title to cleaned
    }

    fun stopPreviz() {
        if (!previzRunning) return
        previzRunning = false
        lastReportedErrorSig = null

        logger.info("Stopping previz session $sessionName")

        controlHandle?.release()
        controlHandle = null

        if (projectManager.plugin.currentPrevizSession === this) {
            projectManager.plugin.currentPrevizSession = null
        }

        val engine = VisionGraphProcessRunner.paperVisionEngine
        VisionGraphProcessRunner.remoteUiHost.clearPrevizTextureBindings(sessionName)
        runCatching { engine.sendResponse(StopPrevizResponse(sessionName)) }

        if (streamer is EOCVSimEngineImageStreamer) {
            streamer.stop()
        }

        eocvSimApi.mainLoopHook.once {
            eocvSimApi.pipelineManagerApi.changePipeline(0, force = true)
        }
    }

}



