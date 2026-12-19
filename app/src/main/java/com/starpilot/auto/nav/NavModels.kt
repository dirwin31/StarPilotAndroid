package com.starpilot.auto.nav

import org.json.JSONArray
import org.json.JSONObject

/** Location keeps the map smooth between StarPilot updates; notifications carry turn-by-turn (NF-3). */
internal fun navigationPermissions(): List<String> = buildList {
    add(android.Manifest.permission.ACCESS_FINE_LOCATION)
    add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
    if (android.os.Build.VERSION.SDK_INT >= 33) add(android.Manifest.permission.POST_NOTIFICATIONS)
}

/** A WGS84 position. */
internal data class GeoPoint(val lat: Double, val lon: Double) {
    val valid: Boolean get() = lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
}

/** A position with an optional compass bearing, as reported by StarPilot or the phone. */
internal data class Fix(val point: GeoPoint, val bearing: Double?, val atMillis: Long, val source: String)

internal data class NavLane(val active: Boolean, val directions: List<String>, val activeDirection: String?)

internal data class NavInstruction(
    val text: String,
    val type: String,
    val modifier: String?,
    val distanceMeters: Double,
    val remainingDistanceMeters: Double,
    val remainingDurationSeconds: Double,
    val lanes: List<NavLane>
)

/** A destination in the shape StarPilot's navigation owner accepts. */
internal data class NavPlace(
    val name: String,
    val point: GeoPoint,
    val address: String? = null,
    val id: String? = null,
    val label: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name.take(256))
        put("latitude", point.lat)
        put("longitude", point.lon)
        if (!address.isNullOrBlank()) put("address", address.take(512))
        if (!id.isNullOrBlank()) put("id", id.take(64))
        if (!label.isNullOrBlank()) put("label", label)
    }

    companion object {
        fun parse(json: JSONObject?): NavPlace? {
            json ?: return null
            val name = json.optString("name").trim()
            val point = GeoPoint(json.optDouble("latitude", Double.NaN), json.optDouble("longitude", Double.NaN))
            if (name.isEmpty() || !point.valid) return null
            return NavPlace(name, point, json.optString("address").takeIf { it.isNotBlank() },
                json.optString("id").takeIf { it.isNotBlank() }, json.optString("label").takeIf { it.isNotBlank() })
        }

        fun list(array: JSONArray?): List<NavPlace> =
            (0 until (array?.length() ?: 0)).mapNotNull { parse(array?.optJSONObject(it)) }
    }
}

internal data class NavStatus(
    val status: String,
    val enabled: Boolean,
    val hasKey: Boolean,
    val revision: String,
    val destination: NavPlace?,
    val instruction: NavInstruction?,
    /** Null when the device said the route is unchanged since the routeKey we sent. */
    val route: List<GeoPoint>?,
    val routeKey: String?,
    val isMetric: Boolean,
    val location: Fix?,
    val favorites: List<NavPlace>,
    val recents: List<NavPlace>
) {
    val guiding: Boolean get() = status == "guiding" && instruction != null
    val routing: Boolean get() = destination != null && (status == "routing" || status == "waitingForLocation")

    companion object {
        fun parse(json: JSONObject, nowMillis: Long): NavStatus {
            val instruction = json.optJSONObject("instruction")?.let { item ->
                val lanes = item.optJSONArray("lanes")
                NavInstruction(
                    text = item.optString("text"),
                    type = item.optString("maneuverType"),
                    modifier = item.optString("maneuverModifier").takeIf { it.isNotBlank() },
                    distanceMeters = item.optDouble("distanceMeters", Double.NaN),
                    remainingDistanceMeters = item.optDouble("remainingDistanceMeters", Double.NaN),
                    remainingDurationSeconds = item.optDouble("remainingDurationSeconds", Double.NaN),
                    lanes = (0 until (lanes?.length() ?: 0)).mapNotNull { i ->
                        val lane = lanes?.optJSONObject(i) ?: return@mapNotNull null
                        val directions = lane.optJSONArray("directions")
                        NavLane(lane.optBoolean("active"),
                            (0 until (directions?.length() ?: 0)).map { directions!!.optString(it) }.filter { it.isNotBlank() },
                            lane.optString("activeDirection").takeIf { it.isNotBlank() })
                    }
                )
            }
            val route = if (json.optBoolean("routeUnchanged")) null else {
                val points = json.optJSONArray("route")
                (0 until (points?.length() ?: 0)).mapNotNull { i ->
                    val p = points?.optJSONObject(i) ?: return@mapNotNull null
                    GeoPoint(p.optDouble("latitude", Double.NaN), p.optDouble("longitude", Double.NaN)).takeIf { it.valid }
                }
            }
            val location = json.optJSONObject("location")?.let { loc ->
                val point = GeoPoint(loc.optDouble("latitude", Double.NaN), loc.optDouble("longitude", Double.NaN))
                val bearing = loc.optDouble("bearing", Double.NaN).takeIf { it.isFinite() }
                if (point.valid) Fix(point, bearing, nowMillis, loc.optString("source", "StarPilot")) else null
            }
            return NavStatus(
                status = json.optString("status", "unavailable"),
                enabled = json.optBoolean("enabled", false),
                hasKey = json.optBoolean("hasKey", false),
                revision = json.optString("revision"),
                destination = NavPlace.parse(json.optJSONObject("destination")),
                instruction = instruction,
                route = route,
                routeKey = json.optString("routeKey").takeIf { it.matches(Regex("[0-9a-f]{16}")) },
                isMetric = json.optBoolean("isMetric", false),
                location = location,
                favorites = NavPlace.list(json.optJSONArray("favorites")),
                recents = NavPlace.list(json.optJSONArray("recents"))
            )
        }
    }
}
