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

package org.deltacv.visiongraph.platform.browser

import imgui.ImVec2
import org.deltacv.visiongraph.platform.PlatformFileChooserResult
import org.deltacv.visiongraph.platform.PlatformFileFilter
import org.deltacv.visiongraph.platform.PlatformWindow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BrowserWindow(
    initialWidth: Int = 1280,
    initialHeight: Int = 720
) : PlatformWindow {

    interface Transport {
        fun sendTitle(title: String)
        fun sendClipboardSet(text: String)
        fun sendSaveFile(requestId: String, defaultName: String, filters: List<PlatformFileFilter>, content: ByteArray)
        fun sendOpenFileRequest(requestId: String, filters: List<PlatformFileFilter>)
        fun sendCloseRequest() {}
    }

    var transport: Transport? = null

    private var _title: String = "VisionGraph"
    override var title: String
        get() = _title
        set(value) {
            if (_title != value) {
                _title = value
                transport?.sendTitle(value)
            }
        }

    override var icon: String = ""

    private val _size = ImVec2(initialWidth.toFloat(), initialHeight.toFloat())
    override val size: ImVec2
        get() = _size

    override var visible: Boolean = true
    override var maximized: Boolean = false
    override var focus: Boolean = true

    @Volatile
    private var cachedClipboardText: String? = null

    private var closeListener: (() -> Boolean)? = null
    private val pendingOpenFileCallbacks = ConcurrentHashMap<String, (String?, ByteArray?) -> Unit>()

    var shouldClose: Boolean = false
        private set

    fun updateSize(cssWidth: Int, cssHeight: Int) {
        _size.set(cssWidth.toFloat(), cssHeight.toFloat())
    }

    fun updateCachedClipboard(text: String) {
        cachedClipboardText = text
    }

    fun completeOpenFile(requestId: String, fileName: String?, content: ByteArray?) {
        pendingOpenFileCallbacks.remove(requestId)?.invoke(fileName, content)
    }

    override fun requestFocus() {
        focus = true
    }

    override fun close() {
        val allowClose = closeListener?.invoke() ?: true
        if (allowClose) {
            shouldClose = true
            transport?.sendCloseRequest()
        }
    }

    override fun setCloseListener(listener: (() -> Boolean)?) {
        closeListener = listener
    }

    override fun saveFileDialog(
        content: ByteArray,
        defaultName: String,
        vararg platformFileFilter: PlatformFileFilter
    ): PlatformFileChooserResult {
        val bridge = transport ?: return PlatformFileChooserResult.CANCELLED
        val requestId = UUID.randomUUID().toString()
        bridge.sendSaveFile(requestId, defaultName, platformFileFilter.toList(), content)
        return PlatformFileChooserResult.OK
    }

    override fun openFileDialog(
        vararg platformFileFilter: PlatformFileFilter,
        onResult: (fileName: String?, content: ByteArray?) -> Unit
    ) {
        val bridge = transport
        if (bridge == null) {
            onResult(null, null)
            return
        }
        val requestId = UUID.randomUUID().toString()
        pendingOpenFileCallbacks[requestId] = onResult
        bridge.sendOpenFileRequest(requestId, platformFileFilter.toList())
    }

    override fun setClipboardText(text: String) {
        cachedClipboardText = text
        transport?.sendClipboardSet(text)
    }

    override fun getClipboardText(): String? = cachedClipboardText
}
