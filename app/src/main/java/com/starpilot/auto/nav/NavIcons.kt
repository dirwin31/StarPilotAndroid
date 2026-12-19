package com.starpilot.auto.nav

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.DrawableRes
import androidx.car.app.model.CarIcon
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import com.starpilot.auto.R

/** Maneuver and lane icons from Material Symbols' navigation set, so turn cards match the host's own arrows. */
internal object NavIcons {
    private val cache = object : LinkedHashMap<String, CarIcon>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CarIcon>?) = size > 48
    }

    @DrawableRes
    private fun turn(modifier: String?): Int = when (modifier?.lowercase()) {
        "uturn" -> R.drawable.ic_maneuver_u_turn_left
        "sharp left" -> R.drawable.ic_maneuver_turn_sharp_left
        "left" -> R.drawable.ic_maneuver_turn_left
        "slight left" -> R.drawable.ic_maneuver_turn_slight_left
        "slight right" -> R.drawable.ic_maneuver_turn_slight_right
        "right" -> R.drawable.ic_maneuver_turn_right
        "sharp right" -> R.drawable.ic_maneuver_turn_sharp_right
        else -> R.drawable.ic_maneuver_straight
    }

    /** Where each glyph's stem sits in its 960-wide viewport, so a lane's arrows share one stem. */
    private val STEM_X = mapOf(
        R.drawable.ic_maneuver_straight to 480, R.drawable.ic_maneuver_turn_left to 640, R.drawable.ic_maneuver_turn_right to 320,
        R.drawable.ic_maneuver_turn_slight_left to 560, R.drawable.ic_maneuver_turn_slight_right to 400,
        R.drawable.ic_maneuver_turn_sharp_left to 680, R.drawable.ic_maneuver_turn_sharp_right to 280,
        R.drawable.ic_maneuver_u_turn_left to 680
    )

    @DrawableRes
    fun maneuverIcon(type: String?, modifier: String?): Int {
        val left = modifier?.contains("left") == true
        val right = modifier?.contains("right") == true
        return when (type?.lowercase()) {
            "arrive" -> R.drawable.ic_maneuver_location_on
            "depart" -> R.drawable.ic_maneuver_navigation
            "roundabout", "rotary", "roundabout turn", "exit roundabout", "exit rotary" ->
                if (left) R.drawable.ic_maneuver_roundabout_left else R.drawable.ic_maneuver_roundabout_right
            "merge" -> R.drawable.ic_maneuver_merge
            "on ramp", "off ramp" -> when {
                left -> R.drawable.ic_maneuver_ramp_left
                right -> R.drawable.ic_maneuver_ramp_right
                else -> R.drawable.ic_maneuver_straight
            }
            "fork" -> when {
                left -> R.drawable.ic_maneuver_fork_left
                right -> R.drawable.ic_maneuver_fork_right
                else -> R.drawable.ic_maneuver_straight
            }
            else -> turn(modifier)
        }
    }

    fun maneuver(context: Context, type: String?, modifier: String?): CarIcon = cache.getOrPut("m|$type|$modifier") {
        CarIcon.Builder(IconCompat.createWithResource(context, maneuverIcon(type, modifier))).build()
    }

    /** A strip of lane arrows; recommended lanes are bright, others dim. */
    fun lanes(context: Context, lanes: List<NavLane>): CarIcon? {
        if (lanes.isEmpty()) return null
        val key = "l|" + lanes.joinToString(";") { "${it.active}:${it.activeDirection}:${it.directions.joinToString(",")}" }
        return cache.getOrPut(key) {
            val cell = 64
            val shown = lanes.take(10)
            val bitmap = Bitmap.createBitmap(cell * shown.size, cell, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            shown.forEachIndexed { i, lane ->
                val directions = lane.directions.ifEmpty { listOf("straight") }
                // Dim arrows first so the recommended one sits on top where a lane allows several.
                directions.sortedBy { lane.active && (lane.activeDirection == null || lane.activeDirection == it) }.forEach { direction ->
                    val chosen = lane.active && (lane.activeDirection == null || lane.activeDirection == direction)
                    val id = turn(direction)
                    val drawable = ContextCompat.getDrawable(context, id)?.mutate() ?: return@forEach
                    val size = cell - 8
                    val shift = (480 - (STEM_X[id] ?: 480)) * size / 960
                    drawable.setBounds(i * cell + 4 + shift, 4, i * cell + 4 + shift + size, 4 + size)
                    drawable.alpha = if (chosen) 255 else 90
                    drawable.draw(canvas)
                }
            }
            CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
        }
    }
}
