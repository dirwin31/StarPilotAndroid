package com.starpilot.auto.nav

import androidx.car.app.model.Distance
import androidx.car.app.navigation.model.LaneDirection
import androidx.car.app.navigation.model.Maneuver
import kotlin.math.roundToInt

/** Maps StarPilot (Mapbox-style) maneuver names to Android Auto types, and formats distances. */
internal object Maneuvers {
    fun type(maneuver: String?, modifier: String?): Int {
        val m = modifier?.lowercase()
        return when (maneuver?.lowercase()) {
            "arrive" -> when (m) {
                "left", "slight left", "sharp left" -> Maneuver.TYPE_DESTINATION_LEFT
                "right", "slight right", "sharp right" -> Maneuver.TYPE_DESTINATION_RIGHT
                "straight" -> Maneuver.TYPE_DESTINATION_STRAIGHT
                else -> Maneuver.TYPE_DESTINATION
            }
            "depart" -> Maneuver.TYPE_DEPART
            "roundabout", "rotary", "roundabout turn" -> Maneuver.TYPE_ROUNDABOUT_ENTER_CCW
            "exit roundabout", "exit rotary" -> Maneuver.TYPE_ROUNDABOUT_EXIT_CCW
            "merge" -> when (m) {
                "left", "slight left", "sharp left" -> Maneuver.TYPE_MERGE_LEFT
                "right", "slight right", "sharp right" -> Maneuver.TYPE_MERGE_RIGHT
                else -> Maneuver.TYPE_MERGE_SIDE_UNSPECIFIED
            }
            "on ramp" -> when (m) {
                "slight left" -> Maneuver.TYPE_ON_RAMP_SLIGHT_LEFT
                "left" -> Maneuver.TYPE_ON_RAMP_NORMAL_LEFT
                "sharp left" -> Maneuver.TYPE_ON_RAMP_SHARP_LEFT
                "slight right" -> Maneuver.TYPE_ON_RAMP_SLIGHT_RIGHT
                "right" -> Maneuver.TYPE_ON_RAMP_NORMAL_RIGHT
                "sharp right" -> Maneuver.TYPE_ON_RAMP_SHARP_RIGHT
                "uturn" -> Maneuver.TYPE_ON_RAMP_U_TURN_LEFT
                else -> Maneuver.TYPE_STRAIGHT
            }
            "off ramp" -> when (m) {
                "slight left" -> Maneuver.TYPE_OFF_RAMP_SLIGHT_LEFT
                "left", "sharp left" -> Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT
                "slight right" -> Maneuver.TYPE_OFF_RAMP_SLIGHT_RIGHT
                "right", "sharp right" -> Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT
                else -> Maneuver.TYPE_STRAIGHT
            }
            "fork" -> when (m) {
                "left", "slight left", "sharp left" -> Maneuver.TYPE_FORK_LEFT
                "right", "slight right", "sharp right" -> Maneuver.TYPE_FORK_RIGHT
                else -> Maneuver.TYPE_STRAIGHT
            }
            "ferry" -> Maneuver.TYPE_FERRY_BOAT
            "continue" -> when (m) {
                "slight left" -> Maneuver.TYPE_KEEP_LEFT
                "slight right" -> Maneuver.TYPE_KEEP_RIGHT
                null, "straight" -> Maneuver.TYPE_STRAIGHT
                else -> turn(m)
            }
            "new name" -> if (m == null || m == "straight") Maneuver.TYPE_NAME_CHANGE else turn(m)
            "turn", "end of road", "notification" -> turn(m)
            null, "" -> Maneuver.TYPE_UNKNOWN
            else -> turn(m)
        }
    }

    private fun turn(modifier: String?): Int = when (modifier) {
        "uturn" -> Maneuver.TYPE_U_TURN_LEFT
        "sharp left" -> Maneuver.TYPE_TURN_SHARP_LEFT
        "left" -> Maneuver.TYPE_TURN_NORMAL_LEFT
        "slight left" -> Maneuver.TYPE_TURN_SLIGHT_LEFT
        "slight right" -> Maneuver.TYPE_TURN_SLIGHT_RIGHT
        "right" -> Maneuver.TYPE_TURN_NORMAL_RIGHT
        "sharp right" -> Maneuver.TYPE_TURN_SHARP_RIGHT
        "straight" -> Maneuver.TYPE_STRAIGHT
        else -> Maneuver.TYPE_UNKNOWN
    }

    /** Arrow angle for drawn icons: 0 straight ahead, negative left, 180 a U-turn. */
    fun arrowAngle(modifier: String?): Float = when (modifier?.lowercase()) {
        "uturn" -> 180f
        "sharp left" -> -135f
        "left" -> -90f
        "slight left" -> -45f
        "slight right" -> 45f
        "right" -> 90f
        "sharp right" -> 135f
        else -> 0f
    }

    fun laneShape(direction: String?): Int = when (direction?.lowercase()) {
        "straight", "through" -> LaneDirection.SHAPE_STRAIGHT
        "slight left" -> LaneDirection.SHAPE_SLIGHT_LEFT
        "left" -> LaneDirection.SHAPE_NORMAL_LEFT
        "sharp left" -> LaneDirection.SHAPE_SHARP_LEFT
        "slight right" -> LaneDirection.SHAPE_SLIGHT_RIGHT
        "right" -> LaneDirection.SHAPE_NORMAL_RIGHT
        "sharp right" -> LaneDirection.SHAPE_SHARP_RIGHT
        "uturn" -> LaneDirection.SHAPE_U_TURN_LEFT
        else -> LaneDirection.SHAPE_UNKNOWN
    }

    private val ONTO = Regex("""\b(?:onto|toward|towards)\s+(.+?)\s*$""", RegexOption.IGNORE_CASE)

    /** The street a spoken instruction leads onto ("Turn left onto Orbit Street" gives "Orbit Street"), or null. */
    fun road(text: String): String? = ONTO.find(text)?.groupValues?.get(1)?.takeIf { it.length in 2..60 }

    /** Display value and Distance unit, rounded the way drivers read distances. */
    fun distance(meters: Double, metric: Boolean): Pair<Double, Int> {
        val m = if (meters.isFinite()) meters.coerceAtLeast(0.0) else 0.0
        return if (metric) when {
            m < 100 -> ((m / 10).roundToInt() * 10.0) to Distance.UNIT_METERS
            m < 1000 -> ((m / 50).roundToInt() * 50.0).coerceAtMost(950.0) to Distance.UNIT_METERS
            m < 10_000 -> ((m / 100).roundToInt() / 10.0) to Distance.UNIT_KILOMETERS_P1
            else -> (m / 1000).roundToInt().toDouble() to Distance.UNIT_KILOMETERS
        } else {
            val feet = m * 3.28084
            val miles = m / 1609.344
            when {
                feet < 100 -> ((feet / 10).roundToInt() * 10.0) to Distance.UNIT_FEET
                miles < 0.19 -> ((feet / 50).roundToInt() * 50.0) to Distance.UNIT_FEET
                miles < 10 -> ((miles * 10).roundToInt() / 10.0) to Distance.UNIT_MILES_P1
                else -> miles.roundToInt().toDouble() to Distance.UNIT_MILES
            }
        }
    }

    fun spokenDistance(meters: Double, metric: Boolean): String {
        val (value, unit) = distance(meters, metric)
        val number = if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()
        return when (unit) {
            Distance.UNIT_METERS -> "$number meters"
            Distance.UNIT_KILOMETERS, Distance.UNIT_KILOMETERS_P1 -> "$number kilometers"
            Distance.UNIT_FEET -> "$number feet"
            else -> if (value == 1.0) "1 mile" else "$number miles"
        }
    }

    /** Spoken prompt thresholds in meters, farthest first, scaled to speed. */
    fun promptThresholds(speedMs: Double): List<Double> =
        if (speedMs > 22) listOf(1600.0, 500.0, 120.0) else listOf(500.0, 150.0, 35.0)
}
