package com.starpilot.auto.nav

import org.json.JSONObject

/** A mapped stop sign, traffic light or yield sign ([kind] stop, light or yield), in meters east/north of origin. */
internal class RoadControl(val kind: String, val origin: GeoPoint, val east: Float, val north: Float) {
    companion object {
        private val KINDS = setOf("stop", "light", "yield")

        /** Parses the "controls" of /api/drive/roads: [{"k": kind, "e": east, "n": north}]. */
        fun parse(json: JSONObject): List<RoadControl> {
            val origin = json.optJSONObject("origin") ?: return emptyList()
            val point = GeoPoint(origin.optDouble("latitude", Double.NaN), origin.optDouble("longitude", Double.NaN))
            if (!point.valid) return emptyList()
            val controls = json.optJSONArray("controls") ?: return emptyList()
            return (0 until minOf(controls.length(), 400)).mapNotNull { i ->
                val c = controls.optJSONObject(i) ?: return@mapNotNull null
                val kind = c.optString("k").takeIf { it in KINDS } ?: return@mapNotNull null
                val east = c.optDouble("e", Double.NaN).toFloat()
                val north = c.optDouble("n", Double.NaN).toFloat()
                if (!east.isFinite() || !north.isFinite()) null else RoadControl(kind, point, east, north)
            }
        }
    }
}

/** One road centre line, in meters east/north of origin. Class 0 motorway, 1 major, 2 street, 3 link, 4 minor. */
internal class RoadLine(val roadClass: Int, val origin: GeoPoint, val east: FloatArray, val north: FloatArray) {
    val size: Int get() = minOf(east.size, north.size)

    /** The line in meters (x east, y north), built once and moved onto the screen with one matrix per frame. */
    val path: android.graphics.Path by lazy {
        android.graphics.Path().apply {
            moveTo(east[0], north[0])
            for (i in 1 until size) lineTo(east[i], north[i])
        }
    }

    companion object {
        /** Parses /api/drive/roads: {"origin": {...}, "roads": [{"c": class, "p": [e0, n0, e1, n1, ...]}]}. */
        fun parse(json: JSONObject): List<RoadLine> {
            val origin = json.optJSONObject("origin") ?: return emptyList()
            val point = GeoPoint(origin.optDouble("latitude", Double.NaN), origin.optDouble("longitude", Double.NaN))
            if (!point.valid) return emptyList()
            val roads = json.optJSONArray("roads") ?: return emptyList()
            return (0 until minOf(roads.length(), 3000)).mapNotNull { i ->
                val road = roads.optJSONObject(i) ?: return@mapNotNull null
                val coords = road.optJSONArray("p") ?: return@mapNotNull null
                val n = coords.length() / 2
                if (n < 2) return@mapNotNull null
                val east = FloatArray(n) { coords.optDouble(it * 2, Double.NaN).toFloat() }
                val north = FloatArray(n) { coords.optDouble(it * 2 + 1, Double.NaN).toFloat() }
                if (east.any { !it.isFinite() } || north.any { !it.isFinite() }) return@mapNotNull null
                RoadLine(road.optInt("c", 4).coerceIn(0, 4), point, east, north)
            }.sortedByDescending { it.roadClass }
        }
    }
}
