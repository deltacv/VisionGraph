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

import com.github.serivesmejia.eocvsim.util.JavaProcess
import com.github.serivesmejia.eocvsim.util.JavaProcess.SLF4JIOReceiver
import com.github.serivesmejia.eocvsim.util.SysUtil
import com.github.serivesmejia.eocvsim.util.event.EventHandler
import org.deltacv.common.util.loggerForThis
import org.deltacv.visiongraph.plugin.engine.EOCVSimIpcEngine
import org.deltacv.visiongraph.remoteui.RemoteUiHost
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Manages and executes the VisionGraph process in a dedicated daemon thread.
 *
 * This object is responsible for starting VisionGraph within a static daemon thread, allowing it
 * to run in the background without blocking the main thread. The daemon thread will remain active
 * as long as VisionGraph is running and will exit when VisionGraph stops or the application shuts down.
 *
 * It is expected that the VisionGraph process will be initialized and controlled through this object.
 */
object VisionGraphProcessRunner {

    val logger by loggerForThis()

    val paperVisionEngine = EOCVSimIpcEngine()
    val remoteUiHost = RemoteUiHost(paperVisionEngine).also { host ->
        paperVisionEngine.onClientConnected {
            host.notifyClientConnected()
        }
    }

    val onPaperVisionStart = EventHandler("VisionGraphProcessRunner-OnPaperVisionStart")

    val onPaperVisionExit = EventHandler("VisionGraphProcessRunner-OnPaperVisionExit")
    val onPaperVisionExitError = EventHandler("VisionGraphProcessRunner-OnPaperVisionExitError")

    private val pool = Executors.newFixedThreadPool(1)

    @Volatile
    var isRunning = false
        private set

    @Volatile
    var lastExitCode = 0
        private set

    @Volatile
    private var currentJob: Future<*>? = null

    fun execPaperVision(classpath: String, remoteUi: Boolean = false, hosted: Boolean = false) {
        if(isRunning) return

        isRunning = true

        onPaperVisionStart.run()

        currentJob = pool.submit {
            var exitCode = -1
            try {
                logger.info("Starting VisionGraph process...")
                logger.info("Classpath: $classpath")

                val programParams = buildList {
                    add("-q")
                    add("-i=${paperVisionEngine.server.port}")
                    if (remoteUi) add("--remoteui")
                    if (hosted) add("--hosted")
                }

                exitCode = if(!remoteUi && SysUtil.OS == SysUtil.OperatingSystem.MACOS) {
                    logger.info("Running on macOS, adding platform-specific flags")

                    val jvmArgs = listOf("-XstartOnFirstThread", "-Djava.awt.headless=true")

                    JavaProcess.execClasspath(
                        VisionGraphIpcMain::class.java,
                        SLF4JIOReceiver(logger),
                        classpath,
                        jvmArgs,
                        programParams
                    )
                } else {
                    val jvmArgs = if (remoteUi) listOf("-Djava.awt.headless=true") else listOf()
                    JavaProcess.execClasspath(
                        VisionGraphIpcMain::class.java,
                        SLF4JIOReceiver(logger),
                        classpath,
                        jvmArgs,
                        programParams,
                    )
                }

                lastExitCode = exitCode
                logger.warn("VisionGraph process has exited with exit code $exitCode")
            } finally {
                isRunning = false
                currentJob = null
            }

            onPaperVisionExit.run()

            if(exitCode != 0) {
                onPaperVisionExitError.run()
            }
        }
    }

    fun stopPaperVision() {
        if(!isRunning) return

        currentJob?.cancel(true)
        isRunning = false
        currentJob = null
    }

}



