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

package org.deltacv.visiongraph.engine.previz

import org.deltacv.visiongraph.codegen.CodeGenManager
import org.deltacv.visiongraph.codegen.PrevizBuildResult
import org.deltacv.visiongraph.codegen.language.Language
import org.deltacv.visiongraph.codegen.language.jvm.JavaLanguage
import org.deltacv.visiongraph.engine.client.PaperVisionEngineClient
import org.deltacv.visiongraph.engine.client.message.PrevizPingMessage
import org.deltacv.visiongraph.engine.client.message.PrevizSourceCodeMessage
import org.deltacv.visiongraph.engine.client.message.PrevizStartMessage
import org.deltacv.visiongraph.engine.client.message.PrevizStopMessage
import org.deltacv.visiongraph.engine.client.response.OkResponse
import org.deltacv.visiongraph.engine.client.response.PrevizClearErrorResponse
import org.deltacv.visiongraph.engine.client.response.PrevizRuntimeErrorResponse
import org.deltacv.visiongraph.engine.client.response.PrevizStatisticsResponse
import org.deltacv.visiongraph.gui.PrevizErrorWindow
import org.deltacv.visiongraph.gui.Window
import org.deltacv.visiongraph.id.container.IdContext
import org.deltacv.visiongraph.util.ElapsedTime
import org.deltacv.visiongraph.util.event.PaperEventHandler
import org.deltacv.visiongraph.util.loggerForThis

class ClientPrevizManager(
    val defaultPrevizStreamWidth: Int,
    val defaultPrevizStreamHeight: Int,
    val codeGenManager: CodeGenManager,
    val client: PaperVisionEngineClient,
) {

    val offlineImages = arrayOf("/img/PleaseHangOn.png", "/img/TechnicalDifficulties.png")

    var previzName: String? = null
        private set

    var stream = ClientPrevizStream("", client.byteReceiver, offlineImages = offlineImages)
        private set(value) {
            field = value
            onStreamChange.run()
        }

    val livePipelineStatistics = LivePipelineStatistics()

    val onPrevizStart = PaperEventHandler("ClientPrevizManager-OnPrevizStart")
    val onPrevizStop = PaperEventHandler("ClientPrevizManager-OnPrevizStop")

    val onStreamChange = PaperEventHandler("ClientPrevizManager-OnStreamChange")

    val logger by loggerForThis()

    var previzRunning = false
        private set

    private val firstPingTimer = ElapsedTime()
    private val pingTimer = ElapsedTime()

    init {
        client.setResponseHandlerOf<PrevizRuntimeErrorResponse> { err ->
            if (err.previzName != previzName) return@setResponseHandlerOf
            client.onProcess.once {
                showRuntimeError(err)
            }
        }
        client.setResponseHandlerOf<PrevizClearErrorResponse> { clr ->
            if (clr.previzName != previzName) return@setResponseHandlerOf
            client.onProcess.once {
                clearRuntimeError()
            }
        }
    }

    fun startPreviz(previzName: String) {
        startPreviz(previzName, JavaLanguage)
    }

    fun startPreviz(previzName: String, streamWidth: Int, streamHeight: Int, streamSizing: ClientPrevizStream.Sizing) {
        val build = codeGenManager.buildWithSourceMap(previzName, JavaLanguage, true)
        startPreviz(
            previzName,
            build?.source,
            streamWidth,
            streamHeight,
            streamSizing,
            build?.lineToNodeId ?: emptyMap()
        )
    }

    fun startPreviz(previzName: String, language: Language) {
        val build = codeGenManager.buildWithSourceMap(previzName, language, true)
        startPreviz(
            previzName,
            build?.source,
            lineToNodeId = build?.lineToNodeId ?: emptyMap()
        )
    }

    fun startPreviz(
        previzName: String,
        sourceCode: String?,
        streamWidth: Int = defaultPrevizStreamWidth,
        streamHeight: Int = defaultPrevizStreamHeight,
        streamSizing: ClientPrevizStream.Sizing = ClientPrevizStream.Sizing.MINIMIZED,
        lineToNodeId: Map<Int, Int> = emptyMap()
    ) {
        this.previzName = previzName
        clearRuntimeError()

        if (sourceCode == null) {
            logger.warn("Failed to start previz session $previzName, source code is null (probably due to code gen error)")
            return
        }

        logger.info("Starting previz session $previzName")

        client.sendMessage(
            PrevizStartMessage(
                previzName,
                sourceCode,
                streamWidth,
                streamHeight,
                lineToNodeId
            ).onResponseWith<OkResponse> {
                client.onProcess.once {
                    logger.info("Previz session $previzName running")

                    previzRunning = true

                    onPrevizStart.run()

                    stream.stop()

                    stream = ClientPrevizStream(
                        previzName,
                        client.byteReceiver,
                        livePipelineStatistics,
                        width = streamWidth,
                        height = streamHeight,
                        offlineImages = offlineImages,
                        sizing = streamSizing
                    )

                    stream.start()
                    pingTimer.reset()
                    firstPingTimer.reset()
                }
            })
    }

    private fun restartWithStreamResolution(
        previzName: String = this.previzName!!,
        previzStreamWidth: Int = this.defaultPrevizStreamWidth,
        previzStreamHeight: Int = this.defaultPrevizStreamHeight,
        sizing: ClientPrevizStream.Sizing = stream.sizing
    ) {
        if (previzRunning) {
            logger.info("Restarting previz session $previzName with new stream resolution")

            onPrevizStop.once { // restart after fully stopped
                startPreviz(previzName, previzStreamWidth, previzStreamHeight, sizing)
            }

            stopPreviz()
        } else {
            logger.info("Starting previz session $previzName with new stream resolution")
            startPreviz(previzName, previzStreamWidth, previzStreamHeight, sizing)
        }
    }

    fun refreshPreviz() = previzName?.let {
        val build = codeGenManager.buildWithSourceMap(it, JavaLanguage, true)
        refreshPreviz(build?.source, build?.lineToNodeId ?: emptyMap())
    }

    fun refreshPreviz(sourceCode: String?, lineToNodeId: Map<Int, Int> = emptyMap()) {
        if (sourceCode == null) {
            logger.warn("Failed to refresh previz session $previzName, source code is null (probably due to code gen error)")
            return
        }

        if (previzRunning) {
            client.sendMessage(PrevizSourceCodeMessage(previzName!!, sourceCode, lineToNodeId))
        }
    }

    fun stopPreviz() {
        logger.info("Stopping previz session $previzName")
        clearRuntimeError()

        client.sendMessage(PrevizStopMessage(previzName!!).onResponseWith<OkResponse> {
            client.onProcess.once {
                logger.info("Previz session $previzName stopped")
                stream.stop()

                previzRunning = false

                onPrevizStop.run()
            }
        })
    }

    private fun showRuntimeError(err: PrevizRuntimeErrorResponse) {
        val targetNode = err.nodeId?.let { id ->
            runCatching { codeGenManager.visionGraph.nodeEditor.nodes[id] }.getOrNull()
        }
        val existing = runCatching {
            IdContext.local.peekNonNull<Window>().inmutable.filterIsInstance<PrevizErrorWindow>().firstOrNull()
        }.getOrNull()
        if (existing != null &&
            existing.targetNode?.id == targetNode?.id &&
            existing.errorTitle == err.title &&
            existing.summary == err.summary
        ) {
            return
        }
        PrevizErrorWindow(
            errorTitle = err.title,
            summary = err.summary,
            stackTrace = err.stackTrace,
            targetNode = targetNode
        ).enable()
    }

    fun clearRuntimeError() {
        runCatching {
            for (win in IdContext.local.peekNonNull<Window>().inmutable) {
                if (win is PrevizErrorWindow) {
                    win.delete()
                }
            }
        }
    }

    fun update() {
        if (previzName != null && previzRunning && pingTimer.seconds > 1 && firstPingTimer.seconds > 3) {
            client.sendMessage(PrevizPingMessage(previzName!!).onResponseWith<PrevizStatisticsResponse> {
                livePipelineStatistics.fps = it.fps
                livePipelineStatistics.frameTimeMs = it.frameTimeMs
            })

            pingTimer.reset()
        }

        if (stream.popRequestedMaximize() && previzName != null && previzRunning) {
            logger.info("Maximizing previz session $previzName")

            restartWithStreamResolution(
                previzStreamWidth = stream.width * 2,
                previzStreamHeight = stream.height * 2,
                sizing = ClientPrevizStream.Sizing.MAXIMIZED
            )
        }

        if (stream.popRequestedMinimize() && previzName != null && previzRunning) {
            logger.info("Minimizing previz session $previzName")

            restartWithStreamResolution(
                previzStreamWidth = stream.width / 2,
                previzStreamHeight = stream.height / 2,
                sizing = ClientPrevizStream.Sizing.MINIMIZED
            )
        }
    }

}



