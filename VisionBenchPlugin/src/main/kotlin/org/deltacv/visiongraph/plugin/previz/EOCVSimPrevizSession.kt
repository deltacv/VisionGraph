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
    initialSourceCode: String
) {

    var previzRunning = false
        private set

    private var allClasses = mutableSetOf<Class<*>>()

    private var latestClass: PipelineManagerApi.PipelineClass? = null
    private var latestSourceCode: String? = null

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
            onReleaseRequested = {
                stopPreviz()
            }
        )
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

        startPreviz(initialSourceCode)
    }

    private fun startPreviz(sourceCode: String) {
        previzRunning = true

        logger.info("Starting previz session $sessionName with streamer ${streamer.javaClass.simpleName}")

        refreshPreviz(sourceCode)
    }

    fun refreshPreviz(sourceCode: String) {
        if (!previzRunning) return

        projectManager.plugin.isRunningPreviewPipeline = false

        projectManager.saveLatestSource(sourceCode)

        eocvSimApi.mainLoopHook.once {
            logger.info("Refreshing previz session $sessionName with new source code")

            val newClass = try {
                SinglePipelineCompiler.compilePipeline(sourceCode)
            } catch(e: Exception) {
                logger.error("Exception while building new source code", e)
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

                eocvSimApi.mainLoopHook.once {
                    // defer to next frame to deactivate after eocv sim activates
                    if (eocvSimApi.runtimeMode == EOCVSimApi.RuntimeMode.DESKTOP) {
                        eocvSimApi.visualizerApi.viewportApi.deactivate()
                    }
                }

                latestPipeline = eocvSimApi.pipelineManagerApi.currentOpenCvPipeline()
                latestVirtualReflect = latestPipeline?.let { JvmVirtualReflection.contextOf(it) }

                isChangingPipeline = false
            }
        }
    }

    fun handlePrevizPing() {
        controlHandle?.renew()
        lastWatchdogRenewMs = System.currentTimeMillis()
        eocvSimApi.mainLoopHook.once {
            if (!isChangingPipeline &&
                eocvSimApi.pipelineManagerApi.currentOpenCvPipeline()?.javaClass != latestClass &&
                latestSourceCode != null
            ) {
                refreshPreviz(latestSourceCode!!)
            }
        }
    }

    fun stopPreviz() {
        if (!previzRunning) return
        previzRunning = false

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



