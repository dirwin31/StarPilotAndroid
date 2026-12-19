package link.firestar.companion

import org.json.JSONObject

/**
 * The car bridge exposes only the car screen's read and write actions: device status, quick settings,
 * and (bridge version 2) navigation plus the display-only bird's-eye driving scene.
 */
internal object GalaxyBridgePolicy {
    private val NAV_ACTIONS = mapOf(
        "select" to setOf("action", "revision", "destination"),
        "clear" to setOf("action", "revision"),
        "selectRoute" to setOf("action", "revision", "index")
    )
    private val DESTINATION_KEYS = setOf("id", "name", "address", "latitude", "longitude", "label")

    fun allowed(method: String, path: String): Boolean {
        if (path.length > 180 || path.contains("..") || path.contains("//") || path.contains('\\')) return false
        val stats = path.startsWith("/api/drives/stats?timezone=") && runCatching {
            java.net.URLDecoder.decode(path.substringAfter('='), "UTF-8").matches(Regex("[A-Za-z0-9_+/-]{1,50}"))
        }.getOrDefault(false)
        val page = path.removePrefix("/api/settings/pages/").replace(Regex("%2F", RegexOption.IGNORE_CASE), "/")
        val validPage = path.startsWith("/api/settings/pages/") && page.matches(Regex("[A-Za-z0-9_/-]{1,80}")) &&
            !page.contains("..") && !page.contains("//")
        val navigation = path == "/api/navigation/status" || path.matches(Regex("/api/navigation/status\\?routeKey=[0-9a-f]{16}"))
        val roads = path.matches(Regex("/api/drive/roads\\?latitude=-?\\d{1,2}\\.\\d{1,6}&longitude=-?\\d{1,3}\\.\\d{1,6}&radius=\\d{3,4}"))
        val read = path in setOf("/api/system/monitor", "/api/models/status", "/api/drive/scene") || stats || validPage || navigation || roads
        val write = path in setOf("/api/settings/preview", "/api/settings/confirm", "/api/navigation/search", "/api/navigation/action")
        return method == "GET" && read || method == "POST" && write
    }

    fun validBody(path: String, body: JSONObject): Boolean = when (path) {
        "/api/settings/preview" -> validPreview(body.keys().asSequence().toSet(), body.optString("view"), body.optInt("row", -1), body.optString("value"))
        "/api/settings/confirm" -> validConfirm(body.keys().asSequence().toSet(), body.optString("intent"), body.optBoolean("confirmed"), body.optString("page"))
        "/api/navigation/search" -> validSearch(body.keys().asSequence().toSet(), body.opt("query"))
        "/api/navigation/action" -> validNavigationAction(body)
        else -> false
    }

    fun validPreview(keys: Set<String>, view: String, row: Int, value: String) =
        keys == setOf("view", "row", "value") && view.matches(Regex("[A-Za-z0-9_/-]{1,80}")) &&
            row in 0..100 && value in setOf("On", "Off")

    fun validConfirm(keys: Set<String>, intent: String, confirmed: Boolean, page: String) =
        keys == setOf("intent", "confirmed", "page") && intent.length in 1..256 && confirmed &&
            page.matches(Regex("[A-Za-z0-9_/-]{1,80}"))

    fun validSearch(keys: Set<String>, query: Any?) =
        keys == setOf("query") && query is String && query.trim().length in 2..256

    fun validDestination(keys: Set<String>, name: Any?, latitude: Any?, longitude: Any?): Boolean {
        val lat = (latitude as? Number)?.toDouble() ?: return false
        val lon = (longitude as? Number)?.toDouble() ?: return false
        return keys.containsAll(setOf("name", "latitude", "longitude")) && DESTINATION_KEYS.containsAll(keys) &&
            name is String && name.trim().length in 1..256 && lat.isFinite() && lon.isFinite() &&
            lat in -90.0..90.0 && lon in -180.0..180.0
    }

    fun validNavigationAction(body: JSONObject): Boolean {
        val action = body.opt("action") as? String ?: return false
        val fields = NAV_ACTIONS[action] ?: return false
        if (body.keys().asSequence().toSet() != fields) return false
        val revision = body.opt("revision") as? String ?: return false
        if (revision.length !in 1..128) return false
        return when (action) {
            "select" -> {
                val destination = body.opt("destination") as? JSONObject ?: return false
                validDestination(destination.keys().asSequence().toSet(), destination.opt("name"),
                    destination.opt("latitude"), destination.opt("longitude")) &&
                    (destination.opt("address") == null || (destination.opt("address") as? String)?.let { it.length <= 512 } == true) &&
                    (destination.opt("id") == null || (destination.opt("id") as? String)?.let { it.length <= 64 } == true) &&
                    (destination.opt("label") == null || destination.opt("label") is String)
            }
            "selectRoute" -> (body.opt("index") as? Int)?.let { it in 0..9 } == true
            else -> true
        }
    }
}
