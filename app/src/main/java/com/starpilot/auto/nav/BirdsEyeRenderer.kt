package com.starpilot.auto.nav

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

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
    /** Meters from the car to the top of the visible area. */
    val metersAhead: Float,
    val panX: Float,
    val panY: Float,
    val visible: Rect,
    val stable: Rect,
    val showHud: Boolean,
    /** Nearby road centre lines from StarPilot's stored road tiles; empty when the device has none. */
    val roads: List<RoadLine> = emptyList(),
    /** Mapped stop signs, traffic lights and yield signs from the same tiles. */
    val controls: List<RoadControl> = emptyList()
)

/** Angled bird's-eye view from a chase camera, with openpilot's view of the road drawn as 3D geometry; never camera pixels. */
internal class BirdsEyeRenderer {
    private companion object {
        const val NEAR = 1.0
        const val BEHIND_M = 40.0
        const val FOV_DEG = 36.0
        // Which mapped controls are on the car's own road, as the comma's 3D drive view decides.
        const val CONTROL_ON_ROAD = 3.0      // m from a map line heading the car's way
        const val CONTROL_MATCH_COS = 0.866  // that line within 30 degrees of the car's heading
        const val CONTROL_PATH_Y = 10.0      // m from the driving path at that distance
        const val CONTROL_MERGE = 25.0       // m: one kind this close is one intersection
        const val CONTROL_MAX = 2
        const val CONTROL_STOP_SNAP = 20.0f  // m: drawn at the stop line when the planned stop is this near
        const val CONTROL_SIDE = 3.2         // m right of the path where the posts stand
    }

    private class Palette(
        val haze: Int, val ground: Int, val groundFar: Int, val grid: Int,
        val street: Int, val major: Int, val motorway: Int, val roadEdge: Int,
        val surface: Int, val lane: Int, val edge: Int, val route: Int, val routeGlow: Int,
        val body: Int, val side: Int, val roof: Int, val glass: Int, val shadow: Int,
        val panel: Int, val panelBorder: Int, val text: Int, val subtle: Int
    )

    private val night = Palette(
        0xFF05080D.toInt(), 0xFF0C121C.toInt(), 0xFF070B12.toInt(), 0x10FFFFFF,
        0xFF151D29.toInt(), 0xFF1B2636.toInt(), 0xFF243249.toInt(), 0x22FFFFFF,
        0xFF161F2B.toInt(), 0xE0E8EEF6.toInt(), 0xFFC3CEDC.toInt(), 0xFF3D8BFF.toInt(), 0x403D8BFF,
        0xFF6C7889.toInt(), 0xFF4D5766.toInt(), 0xFF8E9AAB.toInt(), 0xFF1A212C.toInt(), 0x70000000,
        0xB80A0F17.toInt(), 0x2EFFFFFF, Color.WHITE, 0xFF8F9BAB.toInt()
    )
    private val day = Palette(
        0xFFC4CED9.toInt(), 0xFFD9E0E8.toInt(), 0xFFCAD3DD.toInt(), 0x12000000,
        0xFFF3F5F8.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFE2A6.toInt(), 0x1F000000,
        0xFFEDF1F5.toInt(), 0xD9505A69.toInt(), 0xFF3E4754.toInt(), 0xFF1F6FEB.toInt(), 0x381F6FEB,
        0xFF6B7788.toInt(), 0xFF4F5968.toInt(), 0xFF95A0AF.toInt(), 0xFF26303C.toInt(), 0x30000000,
        0xD9FFFFFF.toInt(), 0x1F000000, 0xFF11151B.toInt(), 0xFF5B6573.toInt()
    )

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); textAlign = Paint.Align.CENTER }
    private val shape = Path().apply { fillType = Path.FillType.WINDING }
    private val rect = RectF()

    // Chase camera: behind and above the look-at point, pitched down; car frame is (ahead, right, up) in meters.
    private var camA = 0.0
    private var camR = 0.0
    private var camH = 0.0
    private var cosP = 1.0
    private var sinP = 0.0
    private var focal = 1.0
    private var camDist = 1.0
    private var cx = 0f
    private var cy = 0f
    private val pt = FloatArray(2)

    private fun depthOf(a: Double, z: Double) = (a - camA) * cosP - (z - camH) * sinP

    /** Screen position of a car-frame point into [pt]; false when it is behind the camera. */
    private fun project(a: Double, r: Double, z: Double = 0.0): Boolean {
        val dx = a - camA
        val dz = z - camH
        val depth = (dx * cosP - dz * sinP)
        if (depth < NEAR * 0.999) return false
        val up = dx * sinP + dz * cosP
        pt[0] = (cx + focal * (r - camR) / depth).toFloat()
        pt[1] = (cy - focal * up / depth).toFloat()
        return true
    }

    private val ca = DoubleArray(24)
    private val cr = DoubleArray(24)
    private val cz = DoubleArray(24)

    /** Adds a polygon to [into], clipped to the near plane so geometry behind the camera never folds over. */
    private fun polygon(into: Path, a: DoubleArray, r: DoubleArray, z: DoubleArray, n: Int) {
        var m = 0
        for (i in 0 until n) {
            val j = (i + 1) % n
            val di = depthOf(a[i], z[i]) - NEAR
            val dj = depthOf(a[j], z[j]) - NEAR
            if (di >= 0) { ca[m] = a[i]; cr[m] = r[i]; cz[m] = z[i]; m++ }
            if ((di >= 0) != (dj >= 0)) {
                val t = di / (di - dj)
                ca[m] = a[i] + (a[j] - a[i]) * t; cr[m] = r[i] + (r[j] - r[i]) * t; cz[m] = z[i] + (z[j] - z[i]) * t; m++
            }
        }
        if (m < 3) return
        for (i in 0 until m) {
            if (!project(ca[i], cr[i], cz[i])) return
            if (i == 0) into.moveTo(pt[0], pt[1]) else into.lineTo(pt[0], pt[1])
        }
        into.close()
    }

    private val qa = DoubleArray(4)
    private val qr = DoubleArray(4)
    private val qz = DoubleArray(4)

    private fun quad(into: Path, a0: Double, r0: Double, a1: Double, r1: Double, a2: Double, r2: Double, a3: Double, r3: Double, z: Double = 0.0) {
        qa[0] = a0; qr[0] = r0; qa[1] = a1; qr[1] = r1; qa[2] = a2; qr[2] = r2; qa[3] = a3; qr[3] = r3
        qz.fill(z)
        polygon(into, qa, qr, qz, 4)
    }

    // A reusable car-frame polyline.
    private var pa = DoubleArray(512)
    private var pr = DoubleArray(512)
    private var pn = 0

    private fun begin() { pn = 0 }
    private fun add(a: Double, r: Double) {
        if (pn == pa.size) { pa = pa.copyOf(pn * 2); pr = pr.copyOf(pn * 2) }
        if (pn > 0 && abs(pa[pn - 1] - a) < 0.01 && abs(pr[pn - 1] - r) < 0.01) return
        pa[pn] = a; pr[pn] = r; pn++
    }

    /** A flat band [half] meters each side of the current polyline, from arc length [from] to [to]. */
    private fun ribbon(into: Path, half: Double, from: Int = 0, to: Int = pn - 1) {
        if (to - from < 1) return
        var la = 0.0; var lr = 0.0; var ra = 0.0; var rr = 0.0
        for (i in from..to) {
            val i0 = (i - 1).coerceAtLeast(from)
            val i1 = (i + 1).coerceAtMost(to)
            val da = pa[i1] - pa[i0]
            val dr = pr[i1] - pr[i0]
            val len = hypot(da, dr).takeIf { it > 1e-6 } ?: 1.0
            val na = -dr / len * half
            val nr = da / len * half
            val nla = pa[i] - na; val nlr = pr[i] - nr
            val nra = pa[i] + na; val nrr = pr[i] + nr
            if (i > from) quad(into, la, lr, nla, nlr, nra, nrr, ra, rr)
            la = nla; lr = nlr; ra = nra; rr = nrr
        }
    }

    /** Dashes along the current polyline, [on] meters painted and [off] meters gap. */
    private fun dashes(into: Path, half: Double, on: Double, off: Double) {
        if (pn < 2) return
        val sa = pa.copyOf(pn); val sr = pr.copyOf(pn); val count = pn
        var s = 0.0
        var next = 0.0
        var painting = true
        begin()
        add(sa[0], sr[0])
        for (i in 1 until count) {
            var a0 = sa[i - 1]; var r0 = sr[i - 1]
            val seg = hypot(sa[i] - a0, sr[i] - r0)
            var used = 0.0
            while (s + (seg - used) >= next + (if (painting) on else off)) {
                val step = next + (if (painting) on else off) - s
                used += step; s += step
                val t = used / seg
                val a = sa[i - 1] + (sa[i] - sa[i - 1]) * t
                val r = sr[i - 1] + (sr[i] - sr[i - 1]) * t
                if (painting) { add(a, r); ribbon(into, half); begin() } else { begin(); add(a, r) }
                next = s
                painting = !painting
                a0 = a; r0 = r
            }
            s += seg - used
            if (painting) add(sa[i], sr[i])
        }
        if (painting) ribbon(into, half)
    }

    private fun geo(ego: GeoPoint, point: GeoPoint, bearing: Double) {
        val local = MapMath.toLocal(ego, point)
        val car = MapMath.carFrame(local[0], local[1], bearing)
        add(car[0], car[1])
    }

    private fun drawPath(canvas: Canvas, color: Int) {
        fill.color = color
        fill.shader = null
        canvas.drawPath(shape, fill)
        shape.reset()
    }

    fun draw(canvas: Canvas, width: Int, height: Int, frame: MapFrame) {
        val p = if (frame.dark) night else day
        val area = if (frame.visible.isEmpty) Rect(0, 0, width, height) else frame.visible
        val close = frame.metersAhead <= 450f
        val scene = frame.scene
        val live = scene.live && close

        // Steeper for the route overview. The camera sits where our car lands 80% down the view and the top of the
        // view meets the ground [MapFrame.metersAhead] ahead.
        val t = ((frame.metersAhead - 40f) / 860f).coerceIn(0f, 1f).toDouble()
        val pitch = Math.toRadians(38.0 + 24.0 * t)
        cosP = cos(pitch); sinP = sin(pitch)
        focal = height / (2 * tan(Math.toRadians(FOV_DEG / 2)))
        cx = area.exactCenterX()
        cy = area.top + area.height() * 0.42f
        val topAngle = pitch - atan((cy - area.top) / focal)
        val egoAngle = pitch - atan((cy - (area.top + area.height() * 0.8f)) / focal)
        camH = frame.metersAhead / (1 / tan(topAngle) - 1 / tan(egoAngle))
        val behind = camH / tan(egoAngle)
        camDist = hypot(camH, behind)
        val perPixel = camDist / focal
        camR = -frame.panX * perPixel
        camA = -behind + frame.panY * perPixel / sinP

        fill.shader = LinearGradient(0f, 0f, 0f, height.toFloat(), p.groundFar, p.ground, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        fill.shader = null

        frame.ego?.let { ego ->
            if (frame.roads.isEmpty()) drawGrid(canvas, frame, ego, p)
            drawRoads(canvas, frame, ego, p)
            if (live) drawRoadSurface(canvas, scene, p)
            drawRoute(canvas, frame, ego, p, live)
            if (live) drawLaneMarkings(canvas, scene, p)
        }
        drawObjects(canvas, frame, p, live)
        frame.ego?.let { ego -> frame.destination?.let { drawDestination(canvas, ego, it, frame.bearing, p) } }

        // Distance haze: the far ground fades out instead of ending at a hard edge.
        fill.shader = LinearGradient(0f, area.top.toFloat(), 0f, area.top + area.height() * 0.14f,
            p.haze, p.haze and 0x00FFFFFF, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, width.toFloat(), area.top + area.height() * 0.14f, fill)
        fill.shader = null

        if (frame.showHud) drawHud(canvas, frame, p, if (frame.stable.isEmpty) area else frame.stable)
    }

    private fun drawGrid(canvas: Canvas, frame: MapFrame, ego: GeoPoint, p: Palette) {
        val spacing = when {
            frame.metersAhead <= 150f -> 10.0
            frame.metersAhead <= 500f -> 50.0
            else -> 200.0
        }
        val reach = frame.metersAhead * 2.5
        val anchor = GeoPoint((ego.lat * 200).roundToInt() / 200.0, (ego.lon * 200).roundToInt() / 200.0)
        val local = MapMath.toLocal(anchor, ego)
        val e0 = floor((local[0] - reach) / spacing) * spacing
        val n0 = floor((local[1] - reach) / spacing) * spacing
        val count = ceil(2 * reach / spacing).toInt().coerceAtMost(120)
        line.color = p.grid
        line.strokeWidth = 1.2f
        for (i in 0..count) {
            val e = e0 + i * spacing - local[0]
            val n = n0 + i * spacing - local[1]
            segment(canvas, e, -reach, e, reach, frame.bearing)
            segment(canvas, -reach, n, reach, n, frame.bearing)
        }
    }

    private fun segment(canvas: Canvas, e1: Double, n1: Double, e2: Double, n2: Double, bearing: Double) {
        val a = MapMath.carFrame(e1, n1, bearing)
        val b = MapMath.carFrame(e2, n2, bearing)
        var a0 = a[0]; var r0 = a[1]; var a1 = b[0]; var r1 = b[1]
        val d0 = depthOf(a0, 0.0) - NEAR; val d1 = depthOf(a1, 0.0) - NEAR
        if (d0 < 0 && d1 < 0) return
        if (d0 < 0) { val k = d0 / (d0 - d1); a0 += (a1 - a0) * k; r0 += (r1 - r0) * k }
        if (d1 < 0) { val k = d1 / (d1 - d0); a1 += (a0 - a1) * k; r1 += (r0 - r1) * k }
        if (!project(a0, r0)) return
        val x0 = pt[0]; val y0 = pt[1]
        if (!project(a1, r1)) return
        canvas.drawLine(x0, y0, pt[0], pt[1], line)
    }

    private fun drawRoads(canvas: Canvas, frame: MapFrame, ego: GeoPoint, p: Palette) {
        if (frame.roads.isEmpty()) return
        val origin = MapMath.toLocal(ego, frame.roads[0].origin)
        val reach = frame.metersAhead * 3.0
        for (pass in 0..1) {
            for (roadClass in 4 downTo 0) {
                for (road in frame.roads) {
                    if (road.roadClass != roadClass) continue
                    begin()
                    var near = false
                    for (i in 0 until road.size) {
                        val e = origin[0] + road.east[i]
                        val n = origin[1] + road.north[i]
                        if (abs(e) < reach && abs(n) < reach) near = true
                        val car = MapMath.carFrame(e, n, frame.bearing)
                        add(car[0], car[1])
                    }
                    if (!near) continue
                    val half = when (roadClass) { 0 -> 9.0; 1 -> 6.5; 2 -> 4.5; 3 -> 3.5; else -> 2.6 }
                    ribbon(shape, if (pass == 0) half + 0.9 else half)
                }
                drawPath(canvas, if (pass == 0) p.roadEdge else when (roadClass) { 0 -> p.motorway; 1 -> p.major; else -> p.street })
            }
        }
    }

    private fun curve(curve: SceneCurve) {
        begin()
        add(-BEHIND_M, curve.y[0].toDouble())
        for (i in 0 until curve.size) add(curve.x[i].toDouble(), curve.y[i].toDouble())
    }

    private fun drawRoadSurface(canvas: Canvas, scene: DriveScene, p: Palette) {
        if (scene.edges.size < 2) return
        val left = scene.edges[0]
        val right = scene.edges[1]
        val n = minOf(left.size, right.size)
        quad(shape, -BEHIND_M, left.y[0] - 0.6, left.x[0].toDouble(), left.y[0] - 0.6,
            right.x[0].toDouble(), right.y[0] + 0.6, -BEHIND_M, right.y[0] + 0.6)
        for (i in 1 until n) {
            quad(shape, left.x[i - 1].toDouble(), left.y[i - 1] - 0.6, left.x[i].toDouble(), left.y[i] - 0.6,
                right.x[i].toDouble(), right.y[i] + 0.6, right.x[i - 1].toDouble(), right.y[i - 1] + 0.6)
        }
        drawPath(canvas, p.surface)
    }

    private fun drawRoute(canvas: Canvas, frame: MapFrame, ego: GeoPoint, p: Palette, live: Boolean) {
        if (frame.route.size < 2) return
        begin()
        for (i in frame.routeStart.coerceIn(0, frame.route.lastIndex) until frame.route.size) geo(ego, frame.route[i], frame.bearing)
        // Up close openpilot's own path shows where the car is going; the route takes over beyond it.
        if (live) return
        val scale = (camDist / 120.0).coerceAtLeast(1.0)
        ribbon(shape, 7.0 * scale)
        drawPath(canvas, p.routeGlow)
        ribbon(shape, 3.2 * scale)
        drawPath(canvas, p.route)
    }

    private fun drawLaneMarkings(canvas: Canvas, scene: DriveScene, p: Palette) {
        scene.path?.let { planned ->
            val color = when {
                scene.latActive && scene.experimental -> 0xFFFF9F43.toInt()
                scene.latActive -> 0xFF2FD27C.toInt()
                else -> if (p === day) 0xFF2B3340.toInt() else Color.WHITE
            }
            curve(planned)
            ribbon(shape, 1.3)
            drawPath(canvas, (color and 0x00FFFFFF) or 0x2E000000)
            ribbon(shape, 0.55)
            drawPath(canvas, (color and 0x00FFFFFF) or 0x8C000000.toInt())
        }
        scene.stop?.let { stop ->
            val a = stop.d.toDouble()
            val r = scene.path?.let { yAt(it, stop.d) } ?: 0.0
            if (stop.should) {
                quad(shape, a - 2.5, r - 2.2, a + 0.6, r - 2.2, a + 0.6, r + 2.2, a - 2.5, r + 2.2)
                drawPath(canvas, 0x33FF3B30)
            }
            quad(shape, a - 0.5, r - 1.8, a, r - 1.8, a, r + 1.8, a - 0.5, r + 1.8)
            drawPath(canvas, if (stop.should) 0xFFFF4D42.toInt() else p.lane)
        }
        for (lane in scene.lanes) {
            val alpha = (lane.weight.coerceIn(0f, 1f) * 255).roundToInt()
            if (alpha < 30) continue
            curve(lane)
            dashes(shape, 0.09, 3.0, 6.0)
            drawPath(canvas, (p.lane and 0x00FFFFFF) or ((alpha * (p.lane ushr 24) / 255) shl 24))
        }
        for (edge in scene.edges) {
            curve(edge)
            ribbon(shape, 0.13)
            drawPath(canvas, p.edge)
        }
        for ((on, side) in listOf(scene.blindLeft to -1.0, scene.blindRight to 1.0)) {
            if (!on) continue
            begin(); add(-8.0, side * 3.5); add(3.0, side * 3.5)
            ribbon(shape, 1.4)
            drawPath(canvas, 0x40FFB020)
        }
    }

    private fun yAt(curve: SceneCurve, x: Float): Double {
        for (i in 1 until curve.size) {
            if (curve.x[i] >= x) {
                val span = (curve.x[i] - curve.x[i - 1]).takeIf { it > 1e-3f } ?: 1f
                val k = ((x - curve.x[i - 1]) / span).coerceIn(0f, 1f)
                return (curve.y[i - 1] + (curve.y[i] - curve.y[i - 1]) * k).toDouble()
            }
        }
        return curve.y[curve.size - 1].toDouble()
    }

    private class Body(val a: Double, val r: Double, val color: Int, val ego: Boolean)
    private class Item(val depth: Double, val draw: () -> Unit)

    private fun drawObjects(canvas: Canvas, frame: MapFrame, p: Palette, live: Boolean) {
        val scene = frame.scene
        val state = when {
            !scene.live -> 0xFF3D8BFF.toInt()
            scene.latActive && scene.experimental -> 0xFFFF9F43.toInt()
            scene.latActive -> 0xFF2FD27C.toInt()
            scene.engaged -> 0xFF3D8BFF.toInt()
            else -> 0xFF8F9BAB.toInt()
        }
        if (!live) { drawPuck(canvas, state, p); return }
        val egoColor = if (p === night) 0xFFDCE3EC.toInt() else 0xFF3A4350.toInt()
        val bodies = ArrayList<Body>()
        for (car in scene.cars) bodies += Body(car.d.toDouble(), car.y.toDouble(), p.body, false)
        var leadColor = Color.WHITE
        scene.leads.forEachIndexed { i, lead ->
            val color = when {
                i > 0 -> p.body
                (lead.vRel ?: 0f) < -4f -> 0xFFE5484D.toInt()
                (lead.vRel ?: 0f) < -1.5f -> 0xFFFFB020.toInt()
                else -> 0xFF2EC4D6.toInt()
            }
            if (i == 0) leadColor = color
            bodies += Body(lead.d.toDouble(), lead.y.toDouble(), color, false)
        }
        // One soft pool of the engagement colour under our car.
        disc(shape, -1.4, 0.0, 3.6)
        drawPath(canvas, (state and 0x00FFFFFF) or 0x2E000000)
        bodies += Body(-3.7, 0.0, egoColor, true)
        val items = ArrayList<Item>()
        for (body in bodies) items += Item(depthOf(body.a, 0.0)) { car(canvas, body, p, scene) }
        for (o in scene.objects + mapControls(frame)) items += Item(depthOf(o.d.toDouble(), 0.0)) { marker(canvas, o, p, scene) }
        items.sortByDescending { it.depth }
        for (item in items) item.draw()
        scene.leads.firstOrNull()?.takeIf { lead -> scene.objects.none { abs(it.d - lead.d) < 10f && abs(it.y - lead.y) < 8f } }?.let { lead ->
            if (!project(lead.d + 2.3, lead.y + 1.3, 1.6)) return@let
            val meters = lead.d + 1.5f
            val label = if (frame.metric) "${meters.roundToInt()} m" else "${((meters * 3.28084f) / 5).roundToInt() * 5} ft"
            text.textAlign = Paint.Align.LEFT
            text.textSize = 26f
            text.color = if (p === night) 0xCC000000.toInt() else 0xCCFFFFFF.toInt()
            canvas.drawText(label, pt[0] + 2f, pt[1] + 2f, text)
            text.color = leadColor
            canvas.drawText(label, pt[0], pt[1], text)
            text.textAlign = Paint.Align.CENTER
        }
    }

    /** The map's stop signs, lights and yield signs on the car's own road ahead, as markers beside the path. */
    private fun mapControls(frame: MapFrame): List<SceneObject> {
        val ego = frame.ego ?: return emptyList()
        if (frame.controls.isEmpty()) return emptyList()
        val scene = frame.scene
        val far = minOf(100.0, frame.metersAhead * 1.2)
        val candidates = ArrayList<Triple<String, Double, Double>>()
        val origin = MapMath.toLocal(ego, frame.controls[0].origin)
        for (c in frame.controls) {
            val car = MapMath.carFrame(origin[0] + c.east, origin[1] + c.north, frame.bearing)
            val a = car[0]; val r = car[1]
            if (a < -1.0 || a > far) continue
            val path = scene.path?.let { yAt(it, a.toFloat()) } ?: 0.0
            if (abs(r - path) > CONTROL_PATH_Y || !onOurRoad(frame, ego, a, r)) continue
            candidates += Triple(c.kind, a, r)
        }
        candidates.sortBy { it.second }
        val out = ArrayList<SceneObject>()
        for ((kind, a, _) in candidates) {
            if (out.size == CONTROL_MAX) break
            if (out.any { it.kind == kind && abs(it.d - a) < CONTROL_MERGE }) continue
            // The detector, when running, places the same sign more exactly.
            if (scene.objects.any { it.kind == kind && abs(it.d - a) < CONTROL_MERGE }) continue
            val stop = scene.stop?.d?.takeIf { kind != "yield" && abs(it - a.toFloat()) < CONTROL_STOP_SNAP }
            val d = stop ?: a.toFloat()
            val side = scene.path?.let { yAt(it, d) } ?: 0.0
            out += SceneObject(kind, d, (side + CONTROL_SIDE).toFloat(), null)
        }
        return out
    }

    /** True when (a, r) lies on a map line that runs the car's way, not on a cross street. */
    private fun onOurRoad(frame: MapFrame, ego: GeoPoint, a: Double, r: Double): Boolean {
        if (frame.roads.isEmpty()) return true
        val origin = MapMath.toLocal(ego, frame.roads[0].origin)
        for (road in frame.roads) {
            var pa = 0.0; var pr = 0.0
            for (i in 0 until road.size) {
                val car = MapMath.carFrame(origin[0] + road.east[i], origin[1] + road.north[i], frame.bearing)
                if (i > 0) {
                    val da = car[0] - pa; val dr = car[1] - pr
                    val len = hypot(da, dr)
                    if (len > 0.1 && abs(da) / len >= CONTROL_MATCH_COS) {
                        val t = (((a - pa) * da + (r - pr) * dr) / (len * len)).coerceIn(0.0, 1.0)
                        if (hypot(pa + da * t - a, pr + dr * t - r) <= CONTROL_ON_ROAD) return true
                    }
                }
                pa = car[0]; pr = car[1]
            }
        }
        return false
    }

    // ---- road objects: people, cyclists, lights and stop signs as upright markers at their ground points

    private fun outline(p: Palette) = if (p === night) 0xFF070A0F.toInt() else 0xFFF4F6F8.toInt()
    private fun figure(p: Palette) = if (p === night) 0xFFE8EDF3.toInt() else 0xFF2B3340.toInt()

    private fun marker(canvas: Canvas, o: SceneObject, p: Palette, scene: DriveScene) {
        val a = o.d.toDouble()
        val r = o.y.toDouble()
        if (!project(a, r, 0.0)) return
        val gx = pt[0]; val gy = pt[1]
        val tall = when (o.kind) { "light" -> 4.6; "stop", "yield" -> 2.4; else -> 1.75 }
        if (!project(a, r, tall)) return
        // Keep far markers readable and near ones from filling the screen.
        val h = (gy - pt[1]).coerceAtLeast(1f)
        val scale = (if (o.kind == "light") 58f else 34f).div(h).coerceAtLeast(1f).coerceAtMost(3.5f)
        val size = (h * scale).coerceAtMost(cy * 0.55f)
        val ppm = size / tall.toFloat()
        // Ground shadow.
        fill.color = p.shadow
        rect.set(gx - 0.5f * ppm, gy - 0.16f * ppm * sinP.toFloat(), gx + 0.5f * ppm, gy + 0.16f * ppm * sinP.toFloat())
        canvas.drawOval(rect, fill)
        when (o.kind) {
            "person" -> person(canvas, gx, gy, size, p)
            "cyclist" -> cyclist(canvas, gx, gy, size, p)
            "stop" -> stopSign(canvas, gx, gy, size, ppm)
            "yield" -> yieldSign(canvas, gx, gy, size, ppm)
            "light" -> {
                // With no detector colour, red only while openpilot is stopping for it; otherwise the lamps stay dark.
                val lamp = o.lamp ?: scene.stop?.takeIf { it.should && it.d > o.d - 25f && it.d < o.d + 5f }?.let { "red" }
                trafficLight(canvas, gx, gy, size, ppm, lamp)
            }
        }
    }

    /** Fills [shape] with a dark rim, then the figure colour, so markers read on any ground. */
    private fun figurePath(canvas: Canvas, p: Palette, rim: Float) {
        line.color = outline(p); line.strokeWidth = rim * 2; line.strokeJoin = Paint.Join.ROUND
        canvas.drawPath(shape, line)
        fill.color = figure(p)
        canvas.drawPath(shape, fill)
        shape.reset()
    }

    private fun person(canvas: Canvas, x: Float, ground: Float, h: Float, p: Palette) {
        val leg = h * 0.11f
        rect.set(x - h * 0.13f, ground - h * 0.5f, x - h * 0.13f + leg, ground); shape.addRoundRect(rect, leg / 2, leg / 2, Path.Direction.CW)
        rect.set(x + h * 0.13f - leg, ground - h * 0.5f, x + h * 0.13f, ground); shape.addRoundRect(rect, leg / 2, leg / 2, Path.Direction.CW)
        rect.set(x - h * 0.16f, ground - h * 0.8f, x + h * 0.16f, ground - h * 0.44f); shape.addRoundRect(rect, h * 0.08f, h * 0.08f, Path.Direction.CW)
        shape.addCircle(x, ground - h * 0.9f, h * 0.1f, Path.Direction.CW)
        figurePath(canvas, p, (h * 0.03f).coerceAtLeast(1.5f))
    }

    private fun cyclist(canvas: Canvas, x: Float, ground: Float, h: Float, p: Palette) {
        val wheel = h * 0.2f
        val rim = (h * 0.03f).coerceAtLeast(1.5f)
        for (dx in floatArrayOf(-h * 0.3f, h * 0.3f)) {
            line.color = outline(p); line.strokeWidth = h * 0.06f + rim * 2
            canvas.drawCircle(x + dx, ground - wheel, wheel, line)
            line.color = figure(p); line.strokeWidth = h * 0.06f
            canvas.drawCircle(x + dx, ground - wheel, wheel, line)
        }
        // Frame from the rear hub over the pedals to the bars, then the rider leaning forward.
        shape.moveTo(x - h * 0.3f, ground - wheel); shape.lineTo(x - h * 0.02f, ground - wheel)
        shape.lineTo(x + h * 0.22f, ground - h * 0.5f); shape.lineTo(x - h * 0.12f, ground - h * 0.48f); shape.close()
        rect.set(x - h * 0.16f, ground - h * 0.8f, x + h * 0.06f, ground - h * 0.46f); shape.addRoundRect(rect, h * 0.07f, h * 0.07f, Path.Direction.CW)
        shape.addCircle(x + h * 0.04f, ground - h * 0.9f, h * 0.1f, Path.Direction.CW)
        figurePath(canvas, p, rim)
    }

    private fun post(canvas: Canvas, x: Float, ground: Float, top: Float, ppm: Float) {
        line.color = 0xFF9AA3AF.toInt(); line.strokeWidth = (0.12f * ppm).coerceAtLeast(2.5f)
        canvas.drawLine(x, ground, x, top, line)
    }

    private fun stopSign(canvas: Canvas, x: Float, ground: Float, h: Float, ppm: Float) {
        val radius = (0.42f * ppm).coerceAtLeast(9f)
        val cyS = ground - h + radius
        post(canvas, x, ground, cyS, ppm)
        for ((rad, color) in listOf(radius to Color.WHITE, radius * 0.86f to 0xFFC8181F.toInt())) {
            for (i in 0 until 8) {
                val angle = Math.toRadians(22.5 + i * 45.0)
                val px = x + rad * cos(angle).toFloat(); val py = cyS + rad * sin(angle).toFloat()
                if (i == 0) shape.moveTo(px, py) else shape.lineTo(px, py)
            }
            shape.close()
            fill.color = color
            canvas.drawPath(shape, fill)
            shape.reset()
        }
        if (radius >= 14f) {
            text.color = Color.WHITE; text.textSize = radius * 0.52f
            canvas.drawText("STOP", x, cyS + text.textSize * 0.36f, text)
        }
    }

    private fun yieldSign(canvas: Canvas, x: Float, ground: Float, h: Float, ppm: Float) {
        val r = (0.48f * ppm).coerceAtLeast(10f)
        val cyS = ground - h + r * 0.6f
        post(canvas, x, ground, cyS, ppm)
        for ((k, color) in listOf(1f to 0xFFD21E28.toInt(), 0.5f to Color.WHITE)) {
            shape.moveTo(x - r * k, cyS - r * 0.55f * k)
            shape.lineTo(x + r * k, cyS - r * 0.55f * k)
            shape.lineTo(x, cyS + r * 1.05f * k)
            shape.close()
            fill.color = color
            canvas.drawPath(shape, fill)
            shape.reset()
        }
    }

    private fun trafficLight(canvas: Canvas, x: Float, ground: Float, h: Float, ppm: Float, lamp: String?) {
        val w = (0.5f * ppm).coerceAtLeast(12f)
        val boxH = w * 2.5f
        val top = ground - h
        post(canvas, x, ground, top + boxH, ppm)
        rect.set(x - w / 2 - 2f, top - 2f, x + w / 2 + 2f, top + boxH + 2f)
        fill.color = 0xFFC8CDD4.toInt(); canvas.drawRoundRect(rect, w * 0.35f, w * 0.35f, fill)
        rect.set(x - w / 2, top, x + w / 2, top + boxH)
        fill.color = 0xFF1A2029.toInt(); canvas.drawRoundRect(rect, w * 0.32f, w * 0.32f, fill)
        val lamps = listOf(Triple("red", 0xFFFF453A.toInt(), 0xFF4A2522.toInt()),
            Triple("amber", 0xFFFFB020.toInt(), 0xFF4A3B1E.toInt()), Triple("green", 0xFF30E08A.toInt(), 0xFF1F4231.toInt()))
        lamps.forEachIndexed { i, (name, lit, dim) ->
            val ly = top + boxH * (0.19f + 0.31f * i)
            val on = name == lamp
            if (on) {
                fill.color = (lit and 0x00FFFFFF) or 0x55000000
                canvas.drawCircle(x, ly, w * 0.62f, fill)
            }
            fill.color = if (on) lit else dim
            canvas.drawCircle(x, ly, w * 0.3f, fill)
        }
    }

    private fun disc(into: Path, a: Double, r: Double, radius: Double) {
        val n = 24
        val da = DoubleArray(n) { a + radius * cos(it * 2 * Math.PI / n) }
        val dr = DoubleArray(n) { r + radius * sin(it * 2 * Math.PI / n) }
        polygon(into, da, dr, DoubleArray(n), n)
    }

    private val ba = DoubleArray(4)
    private val br = DoubleArray(4)
    private val bz = DoubleArray(4)

    private fun face(canvas: Canvas, color: Int, vararg corners: Double) {
        for (i in 0 until 4) { ba[i] = corners[i * 3]; br[i] = corners[i * 3 + 1]; bz[i] = corners[i * 3 + 2] }
        polygon(shape, ba, br, bz, 4)
        drawPath(canvas, color)
    }

    private fun shade(color: Int, factor: Float): Int {
        val r = ((color shr 16 and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val g = ((color shr 8 and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val b = ((color and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        return (color and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
    }

    /** A car as a shaded body with a glass cabin; [Body.a] is its rear, 4.6 m long. */
    private fun car(canvas: Canvas, body: Body, p: Palette, scene: DriveScene) {
        val a0 = body.a; val a1 = body.a + 4.6
        val r0 = body.r - 0.93; val r1 = body.r + 0.93
        val lo = 0.25; val mid = 0.95; val top = 1.45
        // Contact shadow.
        quad(shape, a0 - 0.5, r0 - 0.35, a1 + 0.3, r0 - 0.35, a1 + 0.3, r1 + 0.35, a0 - 0.5, r1 + 0.35)
        drawPath(canvas, p.shadow)
        box(canvas, a0, a1, r0, r1, lo, mid, body.color, 1f)
        // Cabin: inset, shorter, glass-dark with a light roof.
        val c0 = a0 + 1.15; val c1 = a1 - 1.35
        val i0 = r0 + 0.14; val i1 = r1 - 0.14
        box(canvas, c0, c1, i0, i1, mid, top, p.glass, 1f, roof = shade(body.color, 1.12f))
        // Taillights and, on our car, the turn signals.
        val red = 0xFFFF3B3B.toInt()
        face(canvas, red, a0, r0 + 0.08, mid - 0.08, a0, r0 + 0.42, mid - 0.08, a0, r0 + 0.42, mid - 0.3, a0, r0 + 0.08, mid - 0.3)
        face(canvas, red, a0, r1 - 0.42, mid - 0.08, a0, r1 - 0.08, mid - 0.08, a0, r1 - 0.08, mid - 0.3, a0, r1 - 0.42, mid - 0.3)
        if (body.ego) {
            val amber = 0xFFFFB020.toInt()
            if (scene.blinkerLeft) { disc(shape, a0 + 0.3, r0 - 0.4, 0.55); disc(shape, a1 - 0.3, r0 - 0.4, 0.55); drawPath(canvas, amber) }
            if (scene.blinkerRight) { disc(shape, a0 + 0.3, r1 + 0.4, 0.55); disc(shape, a1 - 0.3, r1 + 0.4, 0.55); drawPath(canvas, amber) }
        }
    }

    private fun box(canvas: Canvas, a0: Double, a1: Double, r0: Double, r1: Double, z0: Double, z1: Double, color: Int, light: Float, roof: Int? = null) {
        // From behind and above: the rear, the side facing the camera, then the top never overlap.
        if (camR < r0) face(canvas, shade(color, 0.62f * light), a0, r0, z0, a1, r0, z0, a1, r0, z1, a0, r0, z1)
        if (camR > r1) face(canvas, shade(color, 0.62f * light), a0, r1, z0, a1, r1, z0, a1, r1, z1, a0, r1, z1)
        if (camA < a0) face(canvas, shade(color, 0.78f * light), a0, r0, z0, a0, r1, z0, a0, r1, z1, a0, r0, z1)
        if (camH > z1) face(canvas, roof ?: shade(color, 1.0f * light), a0, r0, z1, a1, r0, z1, a1, r1, z1, a0, r1, z1)
    }

    /** Route overview: a flat arrow on the ground with a soft glow, sized for the zoom. */
    private fun drawPuck(canvas: Canvas, color: Int, p: Palette) {
        val size = (camDist * 0.045).coerceAtLeast(4.0)
        disc(shape, 0.0, 0.0, size * 1.9)
        drawPath(canvas, (color and 0x00FFFFFF) or 0x30000000)
        qa[0] = size * 1.4; qr[0] = 0.0
        qa[1] = -size; qr[1] = size
        qa[2] = -size * 0.45; qr[2] = 0.0
        qa[3] = -size; qr[3] = -size
        qz.fill(0.0)
        polygon(shape, qa, qr, qz, 4)
        drawPath(canvas, color)
    }

    /** A beacon standing at the destination. */
    private fun drawDestination(canvas: Canvas, ego: GeoPoint, destination: GeoPoint, bearing: Double, p: Palette) {
        val local = MapMath.toLocal(ego, destination)
        val car = MapMath.carFrame(local[0], local[1], bearing)
        val size = (camDist * 0.03).coerceAtLeast(2.0)
        disc(shape, car[0], car[1], size * 2)
        drawPath(canvas, 0x40E5484D)
        disc(shape, car[0], car[1], size * 0.8)
        drawPath(canvas, 0xFFE5484D.toInt())
        if (!project(car[0], car[1], 0.0)) return
        val bx = pt[0]; val by = pt[1]
        if (!project(car[0], car[1], size * 6)) return
        line.color = 0xFFE5484D.toInt()
        line.strokeWidth = 4f
        canvas.drawLine(bx, by, pt[0], pt[1], line)
        fill.color = 0xFFE5484D.toInt()
        canvas.drawCircle(pt[0], pt[1], 13f, fill)
        fill.color = Color.WHITE
        canvas.drawCircle(pt[0], pt[1], 5f, fill)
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
                line.color = 0xFFD0302F.toInt(); line.strokeWidth = size * 0.11f
                canvas.drawCircle(right - size / 2, bottom - size / 2, size / 2 - line.strokeWidth / 2, line)
                text.color = Color.BLACK; text.textSize = size * 0.38f
                canvas.drawText(value, right - size / 2, bottom - size / 2 + text.textSize * 0.36f, text)
            } else {
                rect.set(right - size * 0.78f, bottom - size, right, bottom)
                fill.color = Color.WHITE
                canvas.drawRoundRect(rect, 8f, 8f, fill)
                line.color = Color.BLACK; line.strokeWidth = 3f
                rect.inset(5f, 5f); canvas.drawRoundRect(rect, 6f, 6f, line)
                text.color = Color.BLACK; text.textSize = size * 0.16f
                canvas.drawText("SPEED", rect.centerX(), rect.top + size * 0.2f, text)
                canvas.drawText("LIMIT", rect.centerX(), rect.top + size * 0.36f, text)
                text.textSize = size * 0.4f
                canvas.drawText(value, rect.centerX(), rect.bottom - size * 0.1f, text)
            }
            right -= size * (if (frame.metric) 1f else 0.78f) + 12f
        }
        val panelW = size * 1.3f
        rect.set(right - panelW, bottom - size, right, bottom)
        fill.color = p.panel
        canvas.drawRoundRect(rect, 18f, 18f, fill)
        line.color = p.panelBorder; line.strokeWidth = 1.5f
        canvas.drawRoundRect(rect, 18f, 18f, line)
        text.color = p.text
        text.textSize = size * 0.48f
        canvas.drawText((scene.speed * factor).roundToInt().toString(), rect.centerX(), rect.top + size * 0.55f, text)
        text.textSize = size * 0.14f
        val set = scene.setSpeed?.takeIf { scene.cruiseEnabled }?.let { "SET ${(it * factor).roundToInt()}" } ?: unit.uppercase()
        text.color = if (scene.longActive) 0xFF2FD27C.toInt() else p.subtle
        canvas.drawText(set, rect.centerX(), rect.bottom - size * 0.14f, text)
        if (scene.advisory != null && abs(scene.advisory - (scene.speedLimit ?: 0f)) > 0.5f) {
            text.color = 0xFFFFB020.toInt()
            canvas.drawText("CURVE ${(scene.advisory * factor).roundToInt()}", rect.centerX(), rect.top - 10f, text)
        }
    }
}
