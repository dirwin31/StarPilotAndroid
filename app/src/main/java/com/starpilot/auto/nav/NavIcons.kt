package com.starpilot.auto.nav

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import kotlin.math.cos
import kotlin.math.sin

/** Turn arrows and lane strips drawn at runtime, so every StarPilot maneuver has a matching icon. */
internal object NavIcons {
    private val cache = object : LinkedHashMap<String, CarIcon>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CarIcon>?) = size > 48
    }

    private fun paint(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = width
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /** Draws a road arrow that leaves the bottom centre and bends by angle degrees (negative is left). */
    private fun arrow(canvas: Canvas, cx: Float, bottom: Float, size: Float, angle: Float, color: Int, width: Float) {
        val stroke = paint(color, width)
        val path = Path()
        val stemTop = bottom - size * 0.45f
        path.moveTo(cx, bottom)
        path.lineTo(cx, stemTop)
        val rad = Math.toRadians(angle.toDouble())
        val reach = size * 0.42f
        val tipX: Float
        val tipY: Float
        if (angle >= 179f) {
            // U-turn to the left: up, over and back down.
            val r = size * 0.18f
            path.quadTo(cx, stemTop - r * 1.6f, cx - r, stemTop - r * 1.6f)
            path.quadTo(cx - 2 * r, stemTop - r * 1.6f, cx - 2 * r, stemTop)
            tipX = cx - 2 * r
            tipY = stemTop + r * 0.9f
            path.lineTo(tipX, tipY)
            canvas.drawPath(path, stroke)
            head(canvas, tipX, tipY, Math.PI.toFloat(), size, color)
            return
        }
        tipX = cx + (sin(rad) * reach).toFloat()
        tipY = stemTop - (cos(rad) * reach).toFloat()
        path.quadTo(cx, stemTop - reach * 0.35f, tipX, tipY)
        canvas.drawPath(path, stroke)
        head(canvas, tipX, tipY, rad.toFloat(), size, color)
    }

    private fun head(canvas: Canvas, x: Float, y: Float, rad: Float, size: Float, color: Int) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
        val len = size * 0.2f
        val half = size * 0.15f
        val dx = sin(rad.toDouble()).toFloat()
        val dy = -cos(rad.toDouble()).toFloat()
        val p = Path()
        p.moveTo(x + dx * len, y + dy * len)
        p.lineTo(x - dy * half, y + dx * half)
        p.lineTo(x + dy * half, y - dx * half)
        p.close()
        canvas.drawPath(p, fill)
    }

    fun maneuver(type: String?, modifier: String?): CarIcon = cache.getOrPut("m|$type|$modifier") {
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val white = Color.WHITE
        when (type?.lowercase()) {
            "arrive" -> {
                val pin = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = white; style = Paint.Style.FILL }
                canvas.drawCircle(64f, 46f, 26f, pin)
                val tail = Path().apply { moveTo(42f, 58f); lineTo(64f, 112f); lineTo(86f, 58f); close() }
                canvas.drawPath(tail, pin)
                canvas.drawCircle(64f, 46f, 10f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })
            }
            "roundabout", "rotary", "roundabout turn", "exit roundabout", "exit rotary" -> {
                canvas.drawCircle(64f, 54f, 22f, paint(white, 11f))
                arrow(canvas, 64f, 120f, 110f, Maneuvers.arrowAngle(modifier).coerceIn(-135f, 135f), white, 12f)
            }
            "merge" -> {
                canvas.drawLine(30f, 118f, 30f, 70f, paint(0x99FFFFFF.toInt(), 10f))
                arrow(canvas, 64f, 122f, 118f, if (modifier?.contains("left") == true) -30f else 30f, white, 13f)
            }
            else -> arrow(canvas, 64f, 122f, 118f, Maneuvers.arrowAngle(modifier), white, 14f)
        }
        CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
    }

    /** A strip of lane arrows; recommended lanes are bright, others dim. */
    fun lanes(lanes: List<NavLane>): CarIcon? {
        if (lanes.isEmpty()) return null
        val key = "l|" + lanes.joinToString(";") { "${it.active}:${it.activeDirection}:${it.directions.joinToString(",")}" }
        return cache.getOrPut(key) {
            val cell = 56
            val bitmap = Bitmap.createBitmap(cell * lanes.size.coerceAtMost(10), cell, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            lanes.take(10).forEachIndexed { i, lane ->
                val directions = lane.directions.ifEmpty { listOf("straight") }
                directions.forEach { direction ->
                    val chosen = lane.active && (lane.activeDirection == null || lane.activeDirection == direction)
                    arrow(canvas, i * cell + cell / 2f, cell - 4f, cell - 8f, Maneuvers.arrowAngle(direction),
                        if (chosen) Color.WHITE else 0x66FFFFFF, 6f)
                }
            }
            CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
        }
    }
}
