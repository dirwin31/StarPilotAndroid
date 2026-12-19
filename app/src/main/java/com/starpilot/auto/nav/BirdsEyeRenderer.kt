package com.starpilot.auto.nav

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.floor
import kotlin.math.roundToInt

/** Everything one frame needs. Positions are already predicted to the frame time. */
internal class MapFrame(
    val ego: GeoPoint?,
    val bearing: Double,
    val route: List<GeoPoint>,
    val routeStart: Int,
    val destination: GeoPoint?,
    val scene: DriveScene,
    val metric: Boolean,
    val dark: Boolean,
    /** Metres from the car to the top of the visible area. */
    val metersAhead: Float,
    val panX: Float,
    val panY: Float,
    val visible: Rect,
    val stable: Rect,
    val showHud: Boolean,
    /** Nearby road centre lines from StarPilot's stored road tiles; empty when the device has none. */
    val roads: List<RoadLine> = emptyList()
)

/**
 * Draws the bird's-eye map: a north-free, heading-up road map around the car with openpilot's view of the
 * road (lane lines, edges, path, nearby cars) drawn as map geometry. No camera pixels, no video.
 */
internal class BirdsEyeRenderer {
    companion object {
        private const val BEHIND_M = 14f
    }

    private class Palette(val background: Int, val grid: Int, val routeCasing: Int, val route: Int, val roadSurface: Int,
                          val lane: Int, val edge: Int, val car: Int, val carOutline: Int, val text: Int, val panel: Int,
                          val roadCasing: Int, val motorway: Int, val major: Int, val street: Int)

    private val night = Palette(0xFF0C1118.toInt(), 0x1FFFFFFF, 0xFF0B2A5C.toInt(), 0xFF4C8DFF.toInt(), 0x22FFFFFF,
        0xFFE8EDF5.toInt(), 0xFFB0B8C4.toInt(), 0xFF8A94A3.toInt(), 0xFF0C1118.toInt(), Color.WHITE, 0xCC000000.toInt(),
        0xFF05080C.toInt(), 0xFF5B4A2E.toInt(), 0xFF3A4352.toInt(), 0xFF262D38.toInt())
    private val day = Palette(0xFFEEF1F5.toInt(), 0x22000000, 0xFF1A4FA8.toInt(), 0xFF3B7BFF.toInt(), 0x33000000,
        0xFF5A6270.toInt(), 0xFF39404A.toInt(), 0xFF6F7887.toInt(), Color.WHITE, 0xFF11151B.toInt(), 0xE6FFFFFF.toInt(),
        0xFFC9CED6.toInt(), 0xFFFFD58A.toInt(), 0xFFFFFFFF.toInt(), 0xFFFAFBFC.toInt())

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); textAlign = Paint.Align.CENTER }
    private val path = Path()
    private val rect = RectF()

    private var cx = 0f
    private var cy = 0f
    private var scale = 1f
    private val roadMatrix = android.graphics.Matrix()
    private val matrixValues = FloatArray(9)

    /** Screen position of a point in the car frame (metres ahead, metres right). */
    private fun sx(right: Float) = cx + right * scale
    private fun sy(ahead: Float) = cy - ahead * scale

    fun draw(canvas: Canvas, width: Int, height: Int, frame: MapFrame) {
        val p = if (frame.dark) night else day
        canvas.drawColor(p.background)
        val area = if (frame.visible.isEmpty) Rect(0, 0, width, height) else frame.visible
        cx = area.exactCenterX() + frame.panX
        cy = area.top + area.height() * 0.72f + frame.panY
        scale = (area.height() * 0.72f) / frame.metersAhead.coerceAtLeast(10f)

        val close = frame.metersAhead <= 450f
        drawGrid(canvas, frame, p, width, height)
        drawRoads(canvas, frame, p)
        drawRoute(canvas, frame, p, close && frame.scene.live)
        if (frame.scene.live && close) drawScene(canvas, frame.scene, p)
        drawEgo(canvas, frame.scene, p, close)
        if (frame.showHud) drawHud(canvas, frame, p, if (frame.stable.isEmpty) area else frame.stable)
    }

    /** Road centre lines as a vector basemap: wider and brighter for bigger roads. */
    private fun drawRoads(canvas: Canvas, frame: MapFrame, p: Palette) {
        val ego = frame.ego ?: return
        if (frame.roads.isEmpty()) return
        stroke.pathEffect = null
        // East/north metres -> screen is one affine map (rotate to heading-up, scale, place the car), shared by every line.
        val origin = MapMath.toLocal(ego, frame.roads[0].origin)
        val h = Math.toRadians(frame.bearing)
        val c = (cos(h) * scale).toFloat(); val s = (sin(h) * scale).toFloat()
        val oe = origin[0].toFloat(); val on = origin[1].toFloat()
        matrixValues[0] = c; matrixValues[1] = -s; matrixValues[2] = cx + oe * c - on * s
        matrixValues[3] = -s; matrixValues[4] = -c; matrixValues[5] = cy - oe * s - on * c
        matrixValues[6] = 0f; matrixValues[7] = 0f; matrixValues[8] = 1f
        roadMatrix.setValues(matrixValues)
        for (pass in 0..1) for (road in frame.roads) {
            val widthM = when (road.roadClass) { 0 -> 16f; 1 -> 12f; 2 -> 9f; 3 -> 7f; else -> 5f }
            val px = (widthM * scale).coerceIn(2.5f, 34f)
            stroke.strokeWidth = if (pass == 0) px + 3f else px
            stroke.color = if (pass == 0) p.roadCasing else when (road.roadClass) {
                0 -> p.motorway; 1 -> p.major; else -> p.street
            }
            road.path.transform(roadMatrix, path)
            canvas.drawPath(path, stroke)
        }
    }

    /** A faint north-aligned grid gives a sense of motion and scale with no map tiles. */
    private fun drawGrid(canvas: Canvas, frame: MapFrame, p: Palette, width: Int, height: Int) {
        val ego = frame.ego ?: return
        val spacing = when {
            frame.metersAhead <= 60f -> 10.0
            frame.metersAhead <= 200f -> 25.0
            frame.metersAhead <= 800f -> 100.0
            else -> 500.0
        }
        stroke.color = if (frame.roads.isEmpty()) p.grid else (p.grid and 0x00FFFFFF) or 0x0D000000
        stroke.strokeWidth = 1.5f
        stroke.pathEffect = null
        val reach = (maxOf(width, height) / scale) * 1.5
        // Grid lines are fixed on the ground: snap to a world lattice anchored at a rounded origin.
        val anchor = GeoPoint((ego.lat * 200).roundToInt() / 200.0, (ego.lon * 200).roundToInt() / 200.0)
        val local = MapMath.toLocal(anchor, ego)
        val e0 = floor((local[0] - reach) / spacing) * spacing
        val n0 = floor((local[1] - reach) / spacing) * spacing
        val lines = ceil(2 * reach / spacing).toInt().coerceAtMost(200)
        for (i in 0..lines) {
            val e = e0 + i * spacing - local[0]
            val n = n0 + i * spacing - local[1]
            line(canvas, e, -reach, e, reach, frame.bearing)
            line(canvas, -reach, n, reach, n, frame.bearing)
        }
    }

    private fun line(canvas: Canvas, e1: Double, n1: Double, e2: Double, n2: Double, bearing: Double) {
        val a = MapMath.carFrame(e1, n1, bearing)
        val b = MapMath.carFrame(e2, n2, bearing)
        canvas.drawLine(sx(a[1].toFloat()), sy(a[0].toFloat()), sx(b[1].toFloat()), sy(b[0].toFloat()), stroke)
    }

    private fun drawRoute(canvas: Canvas, frame: MapFrame, p: Palette, underScene: Boolean) {
        val ego = frame.ego ?: return
        if (frame.route.size >= 2) {
            path.reset()
            var first = true
            for (i in frame.routeStart.coerceIn(0, frame.route.lastIndex) until frame.route.size) {
                val local = MapMath.toLocal(ego, frame.route[i])
                val car = MapMath.carFrame(local[0], local[1], frame.bearing)
                val x = sx(car[1].toFloat())
                val y = sy(car[0].toFloat())
                if (first) { path.moveTo(x, y); first = false } else path.lineTo(x, y)
            }
            stroke.pathEffect = null
            if (underScene) {
                // Up close the route is a soft band one lane wide under openpilot's lanes, so it never hides them.
                stroke.color = (p.route and 0x00FFFFFF) or 0x55000000
                stroke.strokeWidth = 3.6f * scale
                canvas.drawPath(path, stroke)
            } else {
                val width = (scale * 9f).coerceIn(10f, 46f)
                stroke.color = p.routeCasing
                stroke.strokeWidth = width + 8f
                canvas.drawPath(path, stroke)
                stroke.color = p.route
                stroke.strokeWidth = width
                canvas.drawPath(path, stroke)
            }
        }
        frame.destination?.let { dest ->
            val local = MapMath.toLocal(ego, dest)
            val car = MapMath.carFrame(local[0], local[1], frame.bearing)
            val x = sx(car[1].toFloat())
            val y = sy(car[0].toFloat())
            fill.color = 0xFFE5484D.toInt()
            canvas.drawCircle(x, y - 30f, 18f, fill)
            path.reset(); path.moveTo(x - 14f, y - 22f); path.lineTo(x, y); path.lineTo(x + 14f, y - 22f); path.close()
            canvas.drawPath(path, fill)
            fill.color = Color.WHITE
            canvas.drawCircle(x, y - 30f, 7f, fill)
        }
    }

    /** openpilot's curves start at the car; carry them straight back past the car so the road doesn't end at it. */
    private fun behind(curve: SceneCurve): Float = curve.y[0]

    private fun curvePath(curve: SceneCurve): Path {
        path.reset()
        path.moveTo(sx(behind(curve)), sy(-BEHIND_M))
        for (i in 0 until curve.size) path.lineTo(sx(curve.y[i]), sy(curve.x[i]))
        return path
    }

    private fun drawScene(canvas: Canvas, scene: DriveScene, p: Palette) {
        // Road surface between the two edges.
        if (scene.edges.size >= 2) {
            val left = scene.edges[0]
            val right = scene.edges[1]
            path.reset()
            path.moveTo(sx(behind(left)), sy(-BEHIND_M))
            for (i in 0 until left.size) path.lineTo(sx(left.y[i]), sy(left.x[i]))
            for (i in right.size - 1 downTo 0) path.lineTo(sx(right.y[i]), sy(right.x[i]))
            path.lineTo(sx(behind(right)), sy(-BEHIND_M))
            path.close()
            fill.color = p.roadSurface
            canvas.drawPath(path, fill)
        }
        // Planned path as a ribbon the width of the car; green while openpilot steers.
        scene.path?.let { planned ->
            stroke.pathEffect = null
            stroke.strokeWidth = 1.9f * scale
            stroke.color = when {
                scene.latActive && scene.experimental -> 0x88FF9F43.toInt()
                scene.latActive -> 0x8833D17A.toInt()
                else -> if (p === day) 0x55303844 else 0x55FFFFFF
            }
            canvas.drawPath(curvePath(planned), stroke)
        }
        stroke.strokeWidth = (0.18f * scale).coerceIn(2f, 8f)
        stroke.pathEffect = DashPathEffect(floatArrayOf(3f * scale, 6f * scale), 0f)
        for (lane in scene.lanes) {
            val alpha = (lane.weight.coerceIn(0f, 1f) * 230).roundToInt()
            if (alpha < 25) continue
            stroke.color = (p.lane and 0x00FFFFFF) or (alpha shl 24)
            canvas.drawPath(curvePath(lane), stroke)
        }
        stroke.pathEffect = null
        stroke.strokeWidth = (0.25f * scale).coerceIn(3f, 10f)
        for (edge in scene.edges) {
            val alpha = (230 - (edge.weight.coerceIn(0f, 2f) * 90)).roundToInt().coerceIn(40, 230)
            stroke.color = (p.edge and 0x00FFFFFF) or (alpha shl 24)
            canvas.drawPath(curvePath(edge), stroke)
        }
        // Blind spots: amber bands beside the car.
        fill.color = 0x66FFB020
        if (scene.blindLeft) { rect.set(sx(-4.6f), sy(3f), sx(-1.6f), sy(-6f)); canvas.drawRoundRect(rect, 12f, 12f, fill) }
        if (scene.blindRight) { rect.set(sx(1.6f), sy(3f), sx(4.6f), sy(-6f)); canvas.drawRoundRect(rect, 12f, 12f, fill) }
        for (car in scene.cars) drawCar(canvas, car.d, car.y, p.car, p.carOutline)
        scene.leads.forEachIndexed { i, lead ->
            val color = when {
                i > 0 -> p.car
                (lead.vRel ?: 0f) < -4f -> 0xFFE5484D.toInt()
                (lead.vRel ?: 0f) < -1.5f -> 0xFFFFB020.toInt()
                else -> 0xFF2EC4D6.toInt()
            }
            drawCar(canvas, lead.d, lead.y, color, p.carOutline)
        }
    }

    private fun drawCar(canvas: Canvas, ahead: Float, right: Float, color: Int, outline: Int) {
        val halfW = 0.95f * scale
        val len = 4.6f * scale
        rect.set(sx(right) - halfW, sy(ahead + 4.6f), sx(right) + halfW, sy(ahead + 4.6f) + len)
        fill.color = color
        canvas.drawRoundRect(rect, halfW * 0.6f, halfW * 0.6f, fill)
        stroke.pathEffect = null
        stroke.color = outline
        stroke.strokeWidth = 2f
        canvas.drawRoundRect(rect, halfW * 0.6f, halfW * 0.6f, stroke)
    }

    private fun drawEgo(canvas: Canvas, scene: DriveScene, p: Palette, close: Boolean) {
        val color = when {
            !scene.live -> 0xFF4C8DFF.toInt()
            scene.latActive -> 0xFF33D17A.toInt()
            scene.engaged -> 0xFF4C8DFF.toInt()
            else -> if (p === night) Color.WHITE else 0xFF2B313A.toInt()
        }
        if (close) {
            // Car-sized at close zoom, drawn from the front axle back.
            val halfW = (0.95f * scale).coerceAtLeast(12f)
            val len = (4.6f * scale).coerceAtLeast(30f)
            rect.set(cx - halfW, cy - len * 0.25f, cx + halfW, cy + len * 0.75f)
            fill.color = color
            canvas.drawRoundRect(rect, halfW * 0.7f, halfW * 0.7f, fill)
            fill.color = 0x99000000.toInt()
            rect.set(cx - halfW * 0.7f, cy - len * 0.12f, cx + halfW * 0.7f, cy + len * 0.12f)
            canvas.drawRoundRect(rect, halfW * 0.3f, halfW * 0.3f, fill)
            fill.color = 0xFFFFB020.toInt()
            if (scene.blinkerLeft) canvas.drawCircle(cx - halfW - 10f, cy - len * 0.2f, 8f, fill)
            if (scene.blinkerRight) canvas.drawCircle(cx + halfW + 10f, cy - len * 0.2f, 8f, fill)
        } else {
            // Overview zoom: a navigation chevron.
            path.reset()
            path.moveTo(cx, cy - 26f); path.lineTo(cx + 18f, cy + 18f); path.lineTo(cx, cy + 8f); path.lineTo(cx - 18f, cy + 18f); path.close()
            fill.color = color
            canvas.drawPath(path, fill)
            stroke.pathEffect = null; stroke.color = p.carOutline; stroke.strokeWidth = 3f
            canvas.drawPath(path, stroke)
        }
    }

    /** Speed, set speed and the posted limit in the stable corner: driving information, not directions. */
    private fun drawHud(canvas: Canvas, frame: MapFrame, p: Palette, area: Rect) {
        val scene = frame.scene
        if (!scene.live) return
        val factor = if (frame.metric) 3.6f else 2.23694f
        val unit = if (frame.metric) "km/h" else "mph"
        val size = (area.height() * 0.13f).coerceIn(56f, 120f)
        var right = area.right - 16f
        val bottom = area.bottom - 16f
        scene.speedLimit?.let { limit ->
            val value = (limit * factor).roundToInt().toString()
            if (frame.metric) {
                fill.color = Color.WHITE
                canvas.drawCircle(right - size / 2, bottom - size / 2, size / 2, fill)
                stroke.pathEffect = null; stroke.color = 0xFFD0302F.toInt(); stroke.strokeWidth = size * 0.11f
                canvas.drawCircle(right - size / 2, bottom - size / 2, size / 2 - stroke.strokeWidth / 2, stroke)
                text.color = Color.BLACK; text.textSize = size * 0.38f
                canvas.drawText(value, right - size / 2, bottom - size / 2 + text.textSize * 0.36f, text)
            } else {
                rect.set(right - size * 0.78f, bottom - size, right, bottom)
                fill.color = Color.WHITE
                canvas.drawRoundRect(rect, 8f, 8f, fill)
                stroke.pathEffect = null; stroke.color = Color.BLACK; stroke.strokeWidth = 3f
                rect.inset(5f, 5f); canvas.drawRoundRect(rect, 6f, 6f, stroke)
                text.color = Color.BLACK; text.textSize = size * 0.16f
                canvas.drawText("SPEED", rect.centerX(), rect.top + size * 0.2f, text)
                canvas.drawText("LIMIT", rect.centerX(), rect.top + size * 0.36f, text)
                text.textSize = size * 0.4f
                canvas.drawText(value, rect.centerX(), rect.bottom - size * 0.1f, text)
            }
            right -= size + 12f
        }
        val panelW = size * 1.3f
        rect.set(right - panelW, bottom - size, right, bottom)
        fill.color = p.panel
        canvas.drawRoundRect(rect, 16f, 16f, fill)
        text.color = p.text
        text.textSize = size * 0.46f
        canvas.drawText((scene.speed * factor).roundToInt().toString(), rect.centerX(), rect.top + size * 0.52f, text)
        text.textSize = size * 0.15f
        val set = scene.setSpeed?.takeIf { scene.cruiseEnabled }?.let { "SET ${(it * factor).roundToInt()}" } ?: unit
        text.color = if (scene.longActive) 0xFF33D17A.toInt() else p.text
        canvas.drawText(set, rect.centerX(), rect.bottom - size * 0.14f, text)
        if (scene.advisory != null && abs(scene.advisory - (scene.speedLimit ?: 0f)) > 0.5f) {
            text.color = 0xFFFFB020.toInt()
            canvas.drawText("CURVE ${(scene.advisory * factor).roundToInt()}", rect.centerX(), rect.top - 10f, text)
        }
    }
}
