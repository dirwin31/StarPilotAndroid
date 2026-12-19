package com.starpilot.auto.nav

import com.starpilot.auto.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** A curve in the car frame: x meters ahead, y meters to the right. */
internal class SceneCurve(val x: FloatArray, val y: FloatArray, val weight: Float) {
    val size: Int get() = minOf(x.size, y.size)
}

internal data class SceneLead(val d: Float, val y: Float, val vRel: Float?, val fromModel: Boolean)
internal data class SceneCar(val id: Int, val d: Float, val y: Float, val vRel: Float)
internal data class SceneAlert(val text1: String, val text2: String, val status: String)

/** Where the driving model plans to stop with no lead to stop behind; [should] is the model's own stop call. */
internal data class SceneStop(val d: Float, val should: Boolean)

/** A road-object detection: [kind] is person, cyclist, light or stop; [lamp] is red or green for a light. */
internal data class SceneObject(val kind: String, val d: Float, val y: Float, val lamp: String?)

/** One /api/drive/scene sample: geometry only, display only. */
internal class DriveScene(
    val live: Boolean,
    val speed: Float = 0f,
    val yawRate: Float = 0f,
    val standstill: Boolean = false,
    val cruiseEnabled: Boolean = false,
    val setSpeed: Float? = null,
    val latActive: Boolean = false,
    val longActive: Boolean = false,
    val engaged: Boolean = false,
    val experimental: Boolean = false,
    val blinkerLeft: Boolean = false,
    val blinkerRight: Boolean = false,
    val blindLeft: Boolean = false,
    val blindRight: Boolean = false,
    val speedLimit: Float? = null,
    val advisory: Float? = null,
    val road: String? = null,
    val alert: SceneAlert? = null,
    val lanes: List<SceneCurve> = emptyList(),
    val edges: List<SceneCurve> = emptyList(),
    val path: SceneCurve? = null,
    val leads: List<SceneLead> = emptyList(),
    val cars: List<SceneCar> = emptyList(),
    val stop: SceneStop? = null,
    val objects: List<SceneObject> = emptyList(),
    val receivedAtMillis: Long = 0L
) {
    companion object {
        val OFFLINE = DriveScene(false)
        private val OBJECT_KINDS = setOf("person", "cyclist", "light", "stop")

        private fun curve(json: JSONObject?, weightKey: String?): SceneCurve? {
            json ?: return null
            val xs = json.optJSONArray("x") ?: return null
            val ys = json.optJSONArray("y") ?: return null
            val n = minOf(xs.length(), ys.length(), 64)
            if (n < 2) return null
            val x = FloatArray(n) { xs.optDouble(it, 0.0).toFloat() }
            val y = FloatArray(n) { ys.optDouble(it, 0.0).toFloat() }
            if (x.any { !it.isFinite() } || y.any { !it.isFinite() }) return null
            val weight = if (weightKey == null) 1f else json.optDouble(weightKey, 0.0).toFloat()
            return SceneCurve(x, y, if (weight.isFinite()) weight else 0f)
        }

        private fun curves(array: JSONArray?, weightKey: String): List<SceneCurve> =
            (0 until minOf(array?.length() ?: 0, 8)).mapNotNull { curve(array?.optJSONObject(it), weightKey) }

        private fun JSONObject.optFloatOrNull(key: String): Float? =
            if (isNull(key)) null else optDouble(key, Double.NaN).toFloat().takeIf { it.isFinite() }

        /** [detected] keeps the camera detector's objects; release builds leave them out. */
        fun parse(json: JSONObject, nowMillis: Long, detected: Boolean = BuildConfig.DETECTED_OBJECTS): DriveScene {
            if (!json.optBoolean("live")) return OFFLINE
            val engaged = json.optJSONObject("engaged") ?: JSONObject()
            val cruise = json.optJSONObject("cruise") ?: JSONObject()
            val blinker = json.optJSONObject("blinker") ?: JSONObject()
            val blind = json.optJSONObject("blindspot") ?: JSONObject()
            val alert = json.optJSONObject("alert")?.let {
                SceneAlert(it.optString("text1").take(80), it.optString("text2").take(120), it.optString("status"))
            }?.takeIf { it.text1.isNotBlank() || it.text2.isNotBlank() }
            val leads = json.optJSONArray("leads")
            val cars = json.optJSONArray("cars")
            val objects = json.optJSONArray("objects")?.takeIf { detected }
            return DriveScene(
                live = true,
                speed = json.optDouble("speed", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                yawRate = json.optDouble("yawRate", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                standstill = json.optBoolean("standstill"),
                cruiseEnabled = cruise.optBoolean("enabled"),
                setSpeed = cruise.optFloatOrNull("set")?.takeIf { it in 0.5f..90f },
                latActive = engaged.optBoolean("lat"),
                longActive = engaged.optBoolean("long"),
                engaged = engaged.optBoolean("active") || engaged.optBoolean("enabled"),
                experimental = engaged.optBoolean("experimental"),
                blinkerLeft = blinker.optBoolean("left"),
                blinkerRight = blinker.optBoolean("right"),
                blindLeft = blind.optBoolean("left"),
                blindRight = blind.optBoolean("right"),
                speedLimit = json.optFloatOrNull("speedLimit")?.takeIf { it > 0f },
                advisory = json.optFloatOrNull("advisory")?.takeIf { it > 0f },
                road = json.optString("road").takeIf { it.isNotBlank() && it != "null" },
                alert = alert,
                lanes = curves(json.optJSONArray("lanes"), "p"),
                edges = curves(json.optJSONArray("edges"), "std"),
                path = curve(json.optJSONObject("path"), null),
                leads = (0 until minOf(leads?.length() ?: 0, 2)).mapNotNull { i ->
                    val ld = leads?.optJSONObject(i) ?: return@mapNotNull null
                    val d = ld.optDouble("d", Double.NaN).toFloat()
                    val y = ld.optDouble("y", Double.NaN).toFloat()
                    if (!d.isFinite() || !y.isFinite() || d <= 0f) null
                    else SceneLead(d, y, ld.optFloatOrNull("vRel"), ld.optString("source") == "model")
                },
                cars = (0 until minOf(cars?.length() ?: 0, 12)).mapNotNull { i ->
                    val car = cars?.optJSONObject(i) ?: return@mapNotNull null
                    val d = car.optDouble("d", Double.NaN).toFloat()
                    val y = car.optDouble("y", Double.NaN).toFloat()
                    if (!d.isFinite() || !y.isFinite()) null
                    else SceneCar(car.optInt("id"), d, y, car.optDouble("vRel", 0.0).toFloat())
                },
                stop = json.optJSONObject("stop")?.let { stop ->
                    stop.optFloatOrNull("d")?.takeIf { it in 0f..120f }?.let { SceneStop(it, stop.optBoolean("should")) }
                },
                objects = (0 until minOf(objects?.length() ?: 0, 16)).mapNotNull { i ->
                    val o = objects?.optJSONObject(i) ?: return@mapNotNull null
                    val kind = o.optString("kind").takeIf { it in OBJECT_KINDS } ?: return@mapNotNull null
                    val d = o.optFloatOrNull("d")?.takeIf { it > 0f && it <= 120f } ?: return@mapNotNull null
                    val y = o.optFloatOrNull("y")?.takeIf { abs(it) <= 40f } ?: return@mapNotNull null
                    SceneObject(kind, d, y, o.optString("lamp").takeIf { kind == "light" && (it == "red" || it == "green") })
                },
                receivedAtMillis = nowMillis
            )
        }
    }
}
