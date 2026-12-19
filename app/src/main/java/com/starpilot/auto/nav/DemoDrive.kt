package com.starpilot.auto.nav

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** Simulated StarPilot navigation and scene answers for Test Mode and Android Auto's test drive (NF-7). */
internal class DemoDrive(private val clock: () -> Long) {
    private class Track(val points: List<DoubleArray>, val cumulative: DoubleArray, val turns: List<Pair<Double, String>>, val closed: Boolean) {
        val length: Double get() = cumulative.last()
    }

    companion object {
        val ORIGIN = GeoPoint(37.7793, -122.4193)
        const val SPEED = 13.4
        private val STREETS = listOf("Galaxy Avenue", "Orbit Street", "Nova Road", "Comet Lane", "Pulsar Way", "Nebula Drive")
        private const val LANE_WIDTH = 3.6
    }

    private var track = loopFrom(doubleArrayOf(0.0, 0.0), 90.0)
    private var startedAt = clock()
    private var startS = 0.0
    private var destination: NavPlace? = null
    private var arrivedAt: Long? = null
    private var revision = 1
    private val recents = ArrayList<NavPlace>()

    private fun local(p: GeoPoint) = MapMath.toLocal(ORIGIN, p)
    private fun geo(e: Double, n: Double) = MapMath.fromLocal(ORIGIN, e, n)

    private fun build(corners: List<DoubleArray>, closed: Boolean): Track {
        val points = ArrayList<DoubleArray>()
        val turns = ArrayList<Pair<Int, String>>()
        val count = corners.size
        for (i in 0 until count) {
            val b = corners[i]
            val hasPrev = closed || i > 0
            val hasNext = closed || i < count - 1
            if (!hasPrev || !hasNext) { points += b; continue }
            val a = corners[(i - 1 + count) % count]
            val c = corners[(i + 1) % count]
            val l1 = hypot(b[0] - a[0], b[1] - a[1])
            val l2 = hypot(c[0] - b[0], c[1] - b[1])
            if (l1 < 1 || l2 < 1) continue
            val u1 = doubleArrayOf((b[0] - a[0]) / l1, (b[1] - a[1]) / l1)
            val u2 = doubleArrayOf((c[0] - b[0]) / l2, (c[1] - b[1]) / l2)
            val angle = Math.toDegrees(atan2(u1[0] * u2[1] - u1[1] * u2[0], u1[0] * u2[0] + u1[1] * u2[1]))
            val r = minOf(14.0, l1 / 2, l2 / 2)
            val p1 = doubleArrayOf(b[0] - u1[0] * r, b[1] - u1[1] * r)
            val p2 = doubleArrayOf(b[0] + u2[0] * r, b[1] + u2[1] * r)
            val magnitude = abs(angle)
            if (magnitude >= 20) {
                val side = if (angle > 0) "left" else "right"
                val modifier = when { magnitude < 60 -> "slight $side"; magnitude < 135 -> side; else -> "sharp $side" }
                turns += (points.size + 3) to modifier
            }
            for (k in 0..6) {
                val t = k / 6.0
                val e = (1 - t) * (1 - t) * p1[0] + 2 * (1 - t) * t * b[0] + t * t * p2[0]
                val n = (1 - t) * (1 - t) * p1[1] + 2 * (1 - t) * t * b[1] + t * t * p2[1]
                points += doubleArrayOf(e, n)
            }
        }
        if (closed) points += points.first()
        val cumulative = DoubleArray(points.size)
        for (i in 1 until points.size) cumulative[i] = cumulative[i - 1] + hypot(points[i][0] - points[i - 1][0], points[i][1] - points[i - 1][1])
        return Track(points, cumulative, turns.map { (index, modifier) -> cumulative[index.coerceAtMost(points.lastIndex)] to modifier }, closed)
    }

    private fun loopFrom(start: DoubleArray, heading: Double): Track {
        val h = Math.toRadians(heading)
        val f = doubleArrayOf(sin(h), cos(h))
        val r = doubleArrayOf(cos(h), -sin(h))
        fun at(ahead: Double, right: Double) = doubleArrayOf(start[0] + f[0] * ahead + r[0] * right, start[1] + f[1] * ahead + r[1] * right)
        return build(listOf(at(0.0, 0.0), at(520.0, 0.0), at(520.0, 380.0), at(-140.0, 380.0), at(-140.0, 0.0)), closed = true)
    }

    /** Parked in Park until a route starts, so Test Mode shows settings both editable and locked while driving. */
    private val parked: Boolean get() = destination == null

    private fun distanceAlong(now: Long): Double {
        if (parked) return startS
        val s = startS + SPEED * (now - startedAt) / 1000.0
        return if (track.closed) s % track.length else s.coerceAtMost(track.length)
    }

    private fun pointAt(s: Double): Pair<DoubleArray, Double> {
        val cum = track.cumulative
        var i = cum.indexOfFirst { it >= s }.let { if (it <= 0) 1 else it }
        if (i >= track.points.size) i = track.points.lastIndex
        val a = track.points[i - 1]
        val b = track.points[i]
        val span = (cum[i] - cum[i - 1]).coerceAtLeast(1e-6)
        val t = ((s - cum[i - 1]) / span).coerceIn(0.0, 1.0)
        val heading = (Math.toDegrees(atan2(b[0] - a[0], b[1] - a[1])) + 360) % 360
        return doubleArrayOf(a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t) to heading
    }

    private fun headingAt(s: Double) = pointAt(if (track.closed) ((s % track.length) + track.length) % track.length else s.coerceIn(0.0, track.length)).second

    private fun street(index: Int) = STREETS[((index % STREETS.size) + STREETS.size) % STREETS.size]

    private fun settle(now: Long) {
        val arrived = arrivedAt
        if (destination != null && arrived == null && distanceAlong(now) >= track.length - 3) arrivedAt = now
        if (arrived != null && now - arrived > 12_000) finishTrip(now)
    }

    private fun finishTrip(now: Long) {
        val (point, heading) = pointAt(distanceAlong(now))
        track = loopFrom(point, heading)
        startedAt = now
        startS = 0.0
        destination = null
        arrivedAt = null
        revision++
    }

    @Synchronized fun request(path: String, payload: JSONObject?): JSONObject {
        val now = clock()
        settle(now)
        return when (path.substringBefore('?')) {
            "/api/navigation/status" -> status(now, path.substringAfter("routeKey=", "").takeIf { path.contains("routeKey=") })
            "/api/navigation/search" -> search(now, requireNotNull(payload).optString("query"))
            "/api/navigation/action" -> action(now, requireNotNull(payload))
            "/api/drive/scene" -> scene(now)
            "/api/drive/roads" -> roads(path)
            else -> throw IllegalArgumentException("Unknown demo navigation request")
        }
    }

    private fun place(p: NavPlace) = p.toJson()

    private fun routeKey(): String = "%016x".format(revision.toLong() * 2_654_435_761L + 0x5bd1e995L)

    private fun status(now: Long, knownKey: String?): JSONObject {
        val s = distanceAlong(now)
        val (point, heading) = pointAt(s)
        val location = geo(point[0], point[1])
        val result = JSONObject()
            .put("enabled", true).put("hasKey", true).put("revision", "demo-$revision").put("isMetric", false)
            .put("location", JSONObject().put("latitude", location.lat).put("longitude", location.lon)
                .put("bearing", heading).put("validForMs", 2500).put("source", "Demo"))
            .put("favorites", JSONArray()
                .put(place(NavPlace("Home", geo(-900.0, 650.0), "1 Demo Street", label = "Home")))
                .put(place(NavPlace("Work", geo(1400.0, -500.0), "200 Orbit Street", label = "Work"))))
            .put("recents", JSONArray().apply { recents.take(5).forEach { put(place(it)) } })
        val dest = destination
        val key = routeKey()
        result.put("routeKey", key)
        if (dest == null) {
            result.put("status", "noDestination").put("destination", JSONObject.NULL).put("instruction", JSONObject.NULL)
            if (knownKey == key) result.put("routeUnchanged", true) else result.put("route", JSONArray())
            return result
        }
        result.put("destination", place(dest))
        if (knownKey == key) result.put("routeUnchanged", true)
        else result.put("route", JSONArray().apply {
            track.points.forEach { p -> val g = geo(p[0], p[1]); put(JSONObject().put("latitude", g.lat).put("longitude", g.lon)) }
        })
        val remaining = (track.length - s).coerceAtLeast(0.0)
        if (arrivedAt != null) {
            return result.put("status", "arrived").put("instruction", JSONObject().put("text", "You have arrived at ${dest.name}")
                .put("maneuverType", "arrive").put("maneuverModifier", "right").put("distanceMeters", 0)
                .put("remainingDistanceMeters", 0).put("remainingDurationSeconds", 0).put("lanes", JSONArray()))
        }
        val turnIndex = track.turns.indexOfFirst { it.first > s + 1 }
        val instruction = JSONObject().put("remainingDistanceMeters", remaining).put("remainingDurationSeconds", remaining / SPEED)
        if (turnIndex < 0) {
            instruction.put("text", "Your destination is on the right").put("maneuverType", "arrive").put("maneuverModifier", "right")
                .put("distanceMeters", remaining).put("lanes", JSONArray())
        } else {
            val (at, modifier) = track.turns[turnIndex]
            val distance = at - s
            val verb = if (modifier.startsWith("slight")) "Bear" else "Turn"
            instruction.put("text", "$verb ${modifier.removePrefix("slight ").removePrefix("sharp ")} onto ${street(turnIndex + 1)}")
                .put("maneuverType", "turn").put("maneuverModifier", modifier).put("distanceMeters", distance)
            val left = modifier.contains("left")
            instruction.put("lanes", if (distance < 400) JSONArray()
                .put(JSONObject().put("active", left).put("directions", JSONArray().put("left")).put("activeDirection", if (left) "left" else JSONObject.NULL))
                .put(JSONObject().put("active", false).put("directions", JSONArray().put("straight")))
                .put(JSONObject().put("active", !left).put("directions", JSONArray().put("straight").put("right")).put("activeDirection", if (!left) "right" else JSONObject.NULL))
            else JSONArray())
        }
        return result.put("status", "guiding").put("instruction", instruction)
    }

    private fun search(now: Long, query: String): JSONObject {
        val q = query.trim()
        require(q.length >= 2) { "Enter at least two characters to search" }
        val (point, heading) = pointAt(distanceAlong(now))
        val base = geo(point[0], point[1])
        val names = listOf(q.replaceFirstChar { it.uppercase() }, "$q Market", "$q Station")
        val results = JSONArray()
        names.forEachIndexed { i, name ->
            val p = MapMath.move(base, heading + 35.0 + i * 70.0, 700.0 + i * 450.0)
            results.put(place(NavPlace(name, p, "${(i + 1) * 120} ${street(i + 2)}")))
        }
        return JSONObject().put("results", results).put("provider", "demo")
    }

    private fun action(now: Long, body: JSONObject): JSONObject {
        when (body.optString("action")) {
            "select" -> {
                val place = NavPlace.parse(body.optJSONObject("destination")) ?: throw IllegalArgumentException("Choose a destination")
                val (point, heading) = pointAt(distanceAlong(now))
                val target = local(place.point)
                val h = Math.toRadians(heading)
                val ahead = doubleArrayOf(point[0] + sin(h) * 90, point[1] + cos(h) * 90)
                val corners = mutableListOf(point, ahead)
                val turn = if (abs(sin(h)) > abs(cos(h))) doubleArrayOf(target[0], ahead[1]) else doubleArrayOf(ahead[0], target[1])
                if (hypot(turn[0] - ahead[0], turn[1] - ahead[1]) > 25) corners += turn
                if (hypot(target[0] - corners.last()[0], target[1] - corners.last()[1]) > 25) corners += target
                track = build(corners, closed = false)
                startedAt = now
                startS = 0.0
                destination = place
                arrivedAt = null
                revision++
                recents.removeAll { it.name == place.name }
                recents.add(0, place)
            }
            "clear" -> if (destination != null) finishTrip(now)
            "selectRoute" -> Unit
            else -> throw IllegalArgumentException("This demo action is unavailable")
        }
        return status(now, null)
    }

    /** A small street network: the drive's own streets plus cross streets, like stored road tiles. */
    private fun roads(path: String): JSONObject {
        val query = path.substringAfter('?', "").split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val center = GeoPoint(query["latitude"]?.toDoubleOrNull() ?: ORIGIN.lat, query["longitude"]?.toDoubleOrNull() ?: ORIGIN.lon)
        val offset = MapMath.toLocal(center, ORIGIN)
        val roads = JSONArray()
        fun add(roadClass: Int, points: List<DoubleArray>) {
            val coords = JSONArray()
            points.forEach { coords.put(it[0] + offset[0]).put(it[1] + offset[1]) }
            roads.put(JSONObject().put("c", roadClass).put("p", coords))
        }
        add(1, track.points)
        val controls = JSONArray()
        var s = 60.0
        while (s < track.length) {
            // Signals at every third cross street, on the drive's own road like a mapped intersection node.
            if (((s - 60) / 130).roundToInt() % 3 == 0) {
                val (at, _) = pointAt(s)
                controls.put(JSONObject().put("k", "light").put("e", at[0] + offset[0]).put("n", at[1] + offset[1]))
            }
            val (b, heading) = pointAt(s)
            val h = Math.toRadians(heading)
            val nx = cos(h); val ny = -sin(h)
            add(if (((s / 130).toInt()) % 3 == 0) 1 else 2,
                listOf(doubleArrayOf(b[0] - nx * 220, b[1] - ny * 220), doubleArrayOf(b[0] + nx * 220, b[1] + ny * 220)))
            s += 130.0
        }
        return JSONObject().put("origin", JSONObject().put("latitude", center.lat).put("longitude", center.lon))
            .put("roads", roads).put("controls", controls).put("tiles", 1).put("truncated", false)
    }

    private fun scene(now: Long): JSONObject {
        val s = distanceAlong(now)
        val t = now / 1000.0
        val h0 = headingAt(s)
        val k = Math.toRadians(MapMath.delta(h0, headingAt(s + 35))) / 35.0
        fun curve(offset: Double) = JSONObject().apply {
            val xs = JSONArray(); val ys = JSONArray()
            for (i in 0..16) { val x = i * 6.0; xs.put(x); ys.put(offset - k * x * x / 2) }
            put("x", xs); put("y", ys)
        }
        val lanes = JSONArray()
        listOf(-1.5 * LANE_WIDTH to 0.45, -0.5 * LANE_WIDTH to 0.95, 0.5 * LANE_WIDTH to 0.95, 1.5 * LANE_WIDTH to 0.6)
            .forEach { (offset, p) -> lanes.put(curve(offset).put("p", p)) }
        val leadD = if (parked) 9.0 else 24 + 8 * sin(t / 5)
        val sideD = 6 + 11 * sin(t / 7)
        val cars = JSONArray().put(JSONObject().put("id", 1).put("d", sideD).put("y", LANE_WIDTH - k * sideD * sideD / 2).put("vRel", 1.5 * cos(t / 7)))
        if ((t % 20) < 13) cars.put(JSONObject().put("id", 2).put("d", 38 + 6 * sin(t / 3)).put("y", -LANE_WIDTH - k * 1400).put("vRel", -0.4))
        val turning = !parked && abs(k) > 0.004
        val objects = JSONArray()
        var stop: JSONObject? = null
        fun side(at: Double, right: Double) = right - k * at * at / 2
        var street = floor((s - 60) / 130).toInt() + 1
        while (true) {
            val d = 60 + 130.0 * street - s
            if (d > 75 || 60 + 130.0 * street > track.length) break
            if (street % 3 == 0) {
                // The light itself comes from the map (roads); openpilot stops for it until the car gets close.
                if (!parked && d > 40 && stop == null) stop = JSONObject().put("d", d - 4).put("should", true)
            } else {
                objects.put(JSONObject().put("kind", "person").put("d", d - 3).put("y", side(d - 3, 2 * LANE_WIDTH + 2.2)).put("lamp", JSONObject.NULL))
                objects.put(JSONObject().put("kind", "person").put("d", d + 4).put("y", side(d + 4, -2 * LANE_WIDTH - 2.6)).put("lamp", JSONObject.NULL))
            }
            street++
        }
        val bikeD = 45 + 15 * sin(t / 9)
        if ((t % 30) < 18) objects.put(JSONObject().put("kind", "cyclist").put("d", bikeD).put("y", side(bikeD, 2 * LANE_WIDTH - 0.8)).put("lamp", JSONObject.NULL))
        val dest = destination
        val streetIndex = track.turns.count { it.first <= s }
        return JSONObject().put("version", 1).put("live", true).put("ageMs", 40)
            .put("speed", if (parked) 0.0 else SPEED).put("accel", if (parked) 0.0 else 0.1).put("yawRate", if (parked) 0.0 else k * SPEED)
            .put("steeringDeg", if (parked) 0.0 else Math.toDegrees(k * 2.7 * 15))
            .put("standstill", parked).put("gear", if (parked) "park" else "drive")
            .put("cruise", JSONObject().put("enabled", !parked).put("set", 15.6))
            .put("blinker", JSONObject().put("left", turning && k > 0).put("right", turning && k < 0))
            .put("blindspot", JSONObject().put("left", false).put("right", sideD < 3))
            .put("engaged", JSONObject().put("enabled", !parked).put("active", !parked).put("lat", !parked).put("long", !parked).put("experimental", false))
            .put("alert", JSONObject.NULL)
            .put("speedLimit", 13.41).put("advisory", if (turning) 8.9 else JSONObject.NULL)
            .put("road", if (dest == null) street(streetIndex) else street(streetIndex))
            .put("lanes", lanes)
            .put("edges", JSONArray().put(curve(-2 * LANE_WIDTH).put("std", 0.4)).put(curve(2 * LANE_WIDTH).put("std", 0.5)))
            .put("path", curve(0.0))
            .put("leads", JSONArray().put(JSONObject().put("d", leadD).put("y", -k * leadD * leadD / 2)
                .put("v", if (parked) 0.0 else SPEED + 1.6 * cos(t / 5)).put("vRel", if (parked) 0.0 else 1.6 * cos(t / 5)).put("source", "radar")))
            .put("cars", cars)
            .put("stop", stop ?: JSONObject.NULL)
            .put("objects", objects)
    }}
