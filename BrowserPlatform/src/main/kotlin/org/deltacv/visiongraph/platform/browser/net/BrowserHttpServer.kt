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

package org.deltacv.visiongraph.platform.browser.net

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.deltacv.visiongraph.util.loggerForThis
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class BrowserHttpServer(
    private val host: String,
    private val port: Int,
    private val wsPort: Int,
    private val token: String? = null,
    private val onUploadCompleted: (requestId: String, fileName: String?, bytes: ByteArray) -> Unit
) {
    private val logger by loggerForThis()

    private data class PendingDownload(
        val fileName: String,
        val content: ByteArray,
        val createdAtMs: Long
    )

    private val downloads = ConcurrentHashMap<String, PendingDownload>()
    private var server: HttpServer? = null

    fun start() {
        val srv = HttpServer.create(InetSocketAddress(host, port), 0)
        srv.executor = Executors.newCachedThreadPool()

        srv.createContext("/") { ex ->
            if (!checkToken(ex)) return@createContext
            val path = ex.requestURI.path
            when (path) {
                "/", "/index.html" -> serveResource(ex, "/web/index.html", "text/html; charset=utf-8")
                "/app.js" -> serveResource(ex, "/web/app.js", "application/javascript; charset=utf-8")
                "/webgl_renderer.js" -> serveResource(ex, "/web/webgl_renderer.js", "application/javascript; charset=utf-8")
                "/style.css" -> serveResource(ex, "/web/style.css", "text/css; charset=utf-8")
                "/favicon.ico", "/ico/ico_ezv.png" -> serveResource(ex, "/ico/ico_ezv.png", "image/png")
                "/config.json" -> {
                    val json = """{"wsPort":$wsPort,"requiresToken":${token != null}}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                    ex.sendResponseHeaders(200, json.size.toLong())
                    ex.responseBody.use { it.write(json) }
                }
                else -> {
                    ex.sendResponseHeaders(404, -1)
                    ex.close()
                }
            }
        }

        srv.createContext("/api/download/") { ex ->
            if (!checkToken(ex)) return@createContext
            pruneExpiredDownloads()
            val fileToken = ex.requestURI.path.removePrefix("/api/download/")
            val pending = downloads.remove(fileToken)
            if (pending == null) {
                ex.sendResponseHeaders(404, -1)
                ex.close()
                return@createContext
            }
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.responseHeaders.add("Content-Disposition", "attachment; filename=\"${pending.fileName.replace("\"", "_")}\"")
            ex.sendResponseHeaders(200, pending.content.size.toLong())
            ex.responseBody.use { it.write(pending.content) }
        }

        srv.createContext("/api/upload/") { ex ->
            if (!checkToken(ex)) return@createContext
            if (ex.requestMethod.uppercase() != "POST") {
                ex.sendResponseHeaders(405, -1)
                ex.close()
                return@createContext
            }
            val requestId = ex.requestURI.path.removePrefix("/api/upload/")
            val rawName = ex.requestHeaders.getFirst("X-File-Name")
            val fileName = rawName?.let { URLDecoder.decode(it, "UTF-8") }
            val bytes = ex.requestBody.use { it.readBytes() }
            onUploadCompleted(requestId, fileName, bytes)

            val ok = """{"status":"OK"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, ok.size.toLong())
            ex.responseBody.use { it.write(ok) }
        }

        srv.start()
        server = srv
        logger.info("Browser HTTP server listening on http://{}:{}", host, port)
    }

    fun registerDownload(fileName: String, content: ByteArray): String {
        pruneExpiredDownloads()
        val id = UUID.randomUUID().toString()
        downloads[id] = PendingDownload(fileName, content, System.currentTimeMillis())
        return "/api/download/$id"
    }

    private fun pruneExpiredDownloads() {
        val now = System.currentTimeMillis()
        downloads.entries.removeIf { now - it.value.createdAtMs > 60_000L }
    }

    private fun checkToken(ex: HttpExchange): Boolean {
        if (token == null) return true
        val query = ex.requestURI.rawQuery ?: ""
        val queryToken = query.split("&")
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx > 0 && part.substring(0, idx) == "token") {
                    URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                } else null
            }.firstOrNull()
        val headerToken = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.trim()
        if (queryToken == token || headerToken == token) return true

        ex.sendResponseHeaders(401, -1)
        ex.close()
        return false
    }

    private fun serveResource(ex: HttpExchange, resourcePath: String, contentType: String) {
        val stream = BrowserHttpServer::class.java.getResourceAsStream(resourcePath)
        if (stream == null) {
            ex.sendResponseHeaders(404, -1)
            ex.close()
            return
        }
        val bytes = stream.use { it.readBytes() }
        ex.responseHeaders.add("Content-Type", contentType)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    fun stop() {
        server?.stop(0)
        server = null
    }
}
