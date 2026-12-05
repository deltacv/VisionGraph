package org.deltacv.visiongraph.platform.browser

import kotlinx.serialization.json.Json
import org.deltacv.visiongraph.platform.PaperVisionConfig
import org.deltacv.visiongraph.platform.PlatformConfigManager
import org.deltacv.visiongraph.util.loggerForThis

/**
 * [PlatformConfigManager] implementation for the browser platform.
 *
 * Config state is persisted in the browser's cookies as a JSON payload and
 * synchronized dynamically over the WebSocket connection (`hello` -> load,
 * `saveConfig` -> persist).
 */
class BrowserPlatformConfigManager(
    private val sendConfig: (String) -> Unit
) : PlatformConfigManager() {

    private val logger by loggerForThis()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun load() {
        data = PaperVisionConfig()
    }

    override fun save(data: PaperVisionConfig) {
        this.data = data
        val encoded = json.encodeToString(data)
        logger.debug("Sending config to browser cookie: {}", encoded)
        sendConfig(encoded)
    }

    /**
     * Applies a JSON config payload received from the browser's cookie on `hello`.
     * Returns `true` if a valid config was decoded and applied.
     */
    fun applyRemoteConfig(configJson: String?): Boolean {
        if (configJson.isNullOrBlank()) return false
        return try {
            val decoded = json.decodeFromString<PaperVisionConfig>(configJson)
            this.data = decoded
            logger.info("Loaded config from browser cookie (lang={})", decoded.lang)
            true
        } catch (e: Exception) {
            logger.warn("Failed to decode browser cookie config, using defaults: {}", e.message)
            false
        }
    }
}
