package app.offseason.panel

import app.offseason.config.AddonConfig
import org.json.JSONArray
import org.json.JSONObject

/** The settings a PUT /api/config names; everything else stays as it is. */
data class ConfigPatch(
    val torrentioManifestUrls: List<String>? = null,
    val cometManifestUrls: List<String>? = null,
    val localCometManifestUrls: List<String>? = null,
    val debridServices: List<String>? = null,
    val streamQuality: String? = null,
    val resultMode: String? = null,
    val cacheMaxGb: Int? = null,
    val autoNextEpisode: Boolean? = null,
    val allowTorrents: Boolean? = null,
    val startWithTv: Boolean? = null,
    val debugLog: Boolean? = null,
) {
    /** Values are cleaned again by [AddonConfig.save], as they always were. */
    fun applyTo(current: AddonConfig.Snapshot): AddonConfig.Snapshot = current.copy(
        torrentioManifestUrls = torrentioManifestUrls ?: current.torrentioManifestUrls,
        cometManifestUrls = cometManifestUrls ?: current.cometManifestUrls,
        localCometManifestUrls = localCometManifestUrls ?: current.localCometManifestUrls,
        debridServices = debridServices ?: current.debridServices,
        streamQuality = streamQuality ?: current.streamQuality,
        resultMode = resultMode ?: current.resultMode,
        cacheMaxGb = cacheMaxGb ?: current.cacheMaxGb,
        autoNextEpisode = autoNextEpisode ?: current.autoNextEpisode,
        allowTorrents = allowTorrents ?: current.allowTorrents,
    )

    companion object {
        const val MIN_CACHE_GB = 1
        const val MAX_CACHE_GB = 4096

        private val KEYS = setOf(
            "torrentioManifestUrls", "cometManifestUrls", "localCometManifestUrls", "debridServices",
            "streamQuality", "resultMode", "cacheMaxGb", "autoNextEpisode", "allowTorrents",
            "startWithTv", "debugLog",
        )

        /** Throws [BadRequest] on anything the settings form could not have sent. */
        fun parse(body: JSONObject): ConfigPatch {
            body.keys().forEach { if (it !in KEYS) throw BadRequest("unknown setting: $it") }

            fun strings(name: String): List<String>? {
                if (!body.has(name)) return null
                val array = body.get(name) as? JSONArray ?: throw BadRequest("$name must be a list")
                return (0 until array.length()).map {
                    (array.get(it) as? String ?: throw BadRequest("$name must hold text")).trim()
                }.filter { it.isNotBlank() }.distinct()
            }

            fun choice(name: String, allowed: Set<String>): String? {
                if (!body.has(name)) return null
                val value = body.get(name) as? String
                if (value == null || value !in allowed) throw BadRequest("$name must be one of $allowed")
                return value
            }

            fun flag(name: String): Boolean? {
                if (!body.has(name)) return null
                return body.get(name) as? Boolean ?: throw BadRequest("$name must be true or false")
            }

            val cacheMaxGb = if (!body.has("cacheMaxGb")) {
                null
            } else {
                (body.get("cacheMaxGb") as? Int)?.takeIf { it in MIN_CACHE_GB..MAX_CACHE_GB }
                    ?: throw BadRequest("Cache max must be a whole number from $MIN_CACHE_GB to $MAX_CACHE_GB GB")
            }

            return ConfigPatch(
                torrentioManifestUrls = strings("torrentioManifestUrls"),
                cometManifestUrls = strings("cometManifestUrls"),
                localCometManifestUrls = strings("localCometManifestUrls"),
                debridServices = strings("debridServices"),
                streamQuality = choice("streamQuality", setOf(AddonConfig.QUALITY_1080P, AddonConfig.QUALITY_4K_SOUND)),
                resultMode = choice(
                    "resultMode",
                    setOf(AddonConfig.RESULT_FASTEST, AddonConfig.RESULT_FAST, AddonConfig.RESULT_COMPLETE),
                ),
                cacheMaxGb = cacheMaxGb,
                autoNextEpisode = flag("autoNextEpisode"),
                allowTorrents = flag("allowTorrents"),
                startWithTv = flag("startWithTv"),
                debugLog = flag("debugLog"),
            )
        }
    }
}
