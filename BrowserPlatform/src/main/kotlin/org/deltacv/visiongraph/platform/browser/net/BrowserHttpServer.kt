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

data class BrowserHttpResponse(
    val status: Int,
    val contentType: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0)
)

class BrowserHttpServer(
    private val host: String,
    private val port: Int,
    private val wsPort: Int,
    private val token: String? = null,
    private val wsPath: String? = null,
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
            dispatchExchange(ex)
        }

        srv.start()
        server = srv
        logger.info("Browser HTTP server listening on http://{}:{}", host, port)
    }

    private fun dispatchExchange(ex: HttpExchange) {
        val body = ex.requestBody.use { it.readBytes() }
        val response = handleRequest(
            method = ex.requestMethod,
            rawPath = ex.requestURI.path,
            queryString = ex.requestURI.rawQuery,
            headers = ex.requestHeaders,
            body = body
        )
        if (response.contentType != null) {
            ex.responseHeaders.add("Content-Type", response.contentType)
        }
        for ((key, value) in response.headers) {
            ex.responseHeaders.add(key, value)
        }
        if (response.body.isEmpty() && response.status != 200) {
            ex.sendResponseHeaders(response.status, -1)
        } else {
            ex.sendResponseHeaders(response.status, response.body.size.toLong())
            ex.responseBody.use { it.write(response.body) }
        }
        ex.close()
    }

    fun handleRequest(
        method: String,
        rawPath: String,
        queryString: String?,
        headers: Map<String, List<String>>,
        body: ByteArray
    ): BrowserHttpResponse {
        if (!checkToken(queryString, headers)) {
            return BrowserHttpResponse(status = 401)
        }

        val path = "/" + rawPath.trimStart('/')
        return when {
            path == "/" || path == "/index.html" ->
                serveResource("/web/index.html", "text/html; charset=utf-8")
            path == "/app.js" ->
                serveResource("/web/app.js", "application/javascript; charset=utf-8")
            path == "/webgl_renderer.js" ->
                serveResource("/web/webgl_renderer.js", "application/javascript; charset=utf-8")
            path == "/style.css" ->
                serveResource("/web/style.css", "text/css; charset=utf-8")
            path == "/favicon.ico" || path == "/ico/ico_ezv.png" ->
                serveResource("/ico/ico_ezv.png", "image/png")
            path == "/config.json" -> {
                val json = if (wsPath != null) {
                    """{"wsPath":"$wsPath","requiresToken":${token != null}}"""
                } else {
                    """{"wsPort":$wsPort,"requiresToken":${token != null}}"""
                }
                BrowserHttpResponse(
                    status = 200,
                    contentType = "application/json; charset=utf-8",
                    body = json.toByteArray()
                )
            }
            path.startsWith("/api/download/") -> {
                pruneExpiredDownloads()
                val fileToken = path.removePrefix("/api/download/")
                val pending = downloads.remove(fileToken)
                    ?: return BrowserHttpResponse(status = 404)
                BrowserHttpResponse(
                    status = 200,
                    contentType = "application/octet-stream",
                    headers = mapOf(
                        "Content-Disposition" to "attachment; filename=\"${pending.fileName.replace("\"", "_")}\""
                    ),
                    body = pending.content
                )
            }
            path.startsWith("/api/upload/") -> {
                if (method.uppercase() != "POST") {
                    return BrowserHttpResponse(status = 405)
                }
                val requestId = path.removePrefix("/api/upload/")
                val rawName = headerValue(headers, "X-File-Name")
                val fileName = rawName?.let { URLDecoder.decode(it, "UTF-8") }
                onUploadCompleted(requestId, fileName, body)
                BrowserHttpResponse(
                    status = 200,
                    contentType = "application/json",
                    body = """{"status":"OK"}""".toByteArray()
                )
            }
            else -> BrowserHttpResponse(status = 404)
        }
    }

    fun registerDownload(fileName: String, content: ByteArray): String {
        pruneExpiredDownloads()
        val id = UUID.randomUUID().toString()
        downloads[id] = PendingDownload(fileName, content, System.currentTimeMillis())
        return "./api/download/$id"
    }

    private fun pruneExpiredDownloads() {
        val now = System.currentTimeMillis()
        downloads.entries.removeIf { now - it.value.createdAtMs > 60_000L }
    }

    private fun headerValue(headers: Map<String, List<String>>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    private fun checkToken(queryString: String?, headers: Map<String, List<String>>): Boolean {
        if (token == null) return true
        val query = queryString ?: ""
        val queryToken = query.split("&")
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx > 0 && part.substring(0, idx) == "token") {
                    URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                } else null
            }.firstOrNull()
        val headerToken = headerValue(headers, "Authorization")?.removePrefix("Bearer ")?.trim()
        return queryToken == token || headerToken == token
    }

    private fun serveResource(resourcePath: String, contentType: String): BrowserHttpResponse {
        val stream = BrowserHttpServer::class.java.getResourceAsStream(resourcePath)
            ?: return BrowserHttpResponse(status = 404)
        val bytes = stream.use { it.readBytes() }
        return BrowserHttpResponse(
            status = 200,
            contentType = contentType,
            body = bytes
        )
    }

    fun stop() {
        server?.stop(0)
        server = null
    }
}
