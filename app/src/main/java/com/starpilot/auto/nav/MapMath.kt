package com.starpilot.auto.nav

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Small-area projection: metres east/north of an origin, and the car's heading-up frame. */
internal object MapMath {
    private const val EARTH_RADIUS = 6_371_008.8

    private fun rad(deg: Double) = Math.toRadians(deg)

    /** East and north metres of p from origin (equirectangular; accurate to a few cm over a few km). */
    fun toLocal(origin: GeoPoint, p: GeoPoint): DoubleArray {
        val east = rad(p.lon - origin.lon) * EARTH_RADIUS * cos(rad(origin.lat))
        val north = rad(p.lat - origin.lat) * EARTH_RADIUS
        return doubleArrayOf(east, north)
    }

    fun fromLocal(origin: GeoPoint, east: Double, north: Double): GeoPoint = GeoPoint(
        origin.lat + Math.toDegrees(north / EARTH_RADIUS),
        origin.lon + Math.toDegrees(east / (EARTH_RADIUS * cos(rad(origin.lat))))
    )

    fun move(p: GeoPoint, bearingDeg: Double, meters: Double): GeoPoint =
        fromLocal(p, meters * sin(rad(bearingDeg)), meters * cos(rad(bearingDeg)))

    fun distance(a: GeoPoint, b: GeoPoint): Double {
        val d = toLocal(a, b)
        return sqrt(d[0] * d[0] + d[1] * d[1])
    }

    /** Compass bearing from a to b, 0 north, clockwise. */
    fun bearing(a: GeoPoint, b: GeoPoint): Double {
        val d = toLocal(a, b)
        return (Math.toDegrees(atan2(d[0], d[1])) + 360.0) % 360.0
    }

    /** East/north metres to the car frame: (metres ahead, metres right) for a car heading bearingDeg. */
    fun carFrame(east: Double, north: Double, bearingDeg: Double): DoubleArray {
        val h = rad(bearingDeg)
        return doubleArrayOf(east * sin(h) + north * cos(h), east * cos(h) - north * sin(h))
    }

    fun normalize(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0

    /** Signed smallest difference to - from, in degrees (-180, 180]. */
    fun delta(from: Double, to: Double): Double {
        var d = normalize(to) - normalize(from)
        if (d > 180) d -= 360.0
        if (d <= -180) d += 360.0
        return d
    }

    /** Index of the route vertex nearest p, searching forward from a hint so loops don't jump back. */
    fun nearestIndex(route: List<GeoPoint>, p: GeoPoint, hint: Int = 0): Int {
        if (route.isEmpty()) return 0
        var best = hint.coerceIn(0, route.lastIndex)
        var bestDistance = Double.MAX_VALUE
        val end = minOf(route.size, best + 400)
        for (i in maxOf(0, best - 20) until end) {
            val d = distance(route[i], p)
            if (d < bestDistance) { bestDistance = d; best = i }
        }
        if (bestDistance > 250) {
            for (i in route.indices) {
                val d = distance(route[i], p)
                if (d < bestDistance) { bestDistance = d; best = i }
            }
        }
        return best
    }
}
