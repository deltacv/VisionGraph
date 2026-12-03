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

@file:JvmName("BrowserMain")

package org.deltacv.visiongraph.platform.browser

import picocli.CommandLine
import java.util.concurrent.Callable
import kotlin.system.exitProcess

class BrowserCli : Callable<Int> {

    @CommandLine.Option(names = ["--host"], description = ["Bind address (default: 127.0.0.1)"])
    var host: String = "127.0.0.1"

    @CommandLine.Option(names = ["-p", "--port"], description = ["HTTP port (default: 8080)"])
    var httpPort: Int = 8080

    @CommandLine.Option(names = ["--ws-port"], description = ["WebSocket port (default: 8081)"])
    var wsPort: Int = 8081

    @CommandLine.Option(names = ["--token"], description = ["Optional access token"])
    var token: String? = null

    @CommandLine.Option(names = ["--fps"], description = ["Target FPS (default: 60)"])
    var fps: Int = 60

    @CommandLine.Option(names = ["--max-dpr"], description = ["Max devicePixelRatio (default: 2.0)"])
    var maxDpr: Float = 2.0f

    @CommandLine.Option(names = ["--render-mode"], description = ["Render mode: auto, webgl, jpeg (default: auto)"])
    var renderMode: String = "auto"

    override fun call(): Int {
        val app = BrowserVisionGraphApp(
            host = host,
            httpPort = httpPort,
            wsPort = wsPort,
            token = token,
            targetFps = fps,
            maxDpr = maxDpr,
            renderMode = renderMode,
            showWelcomeWindow = true
        )

        Runtime.getRuntime().addShutdownHook(Thread {
            app.stop()
        })

        app.run()
        return 0
    }
}

fun main(args: Array<String>) {
    val exitCode = CommandLine(BrowserCli()).execute(*args)
    exitProcess(exitCode)
}
