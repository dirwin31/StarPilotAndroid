package com.starpilot.auto.nav

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Draws real frames from the simulated drive; the PNGs land in build/birdseye for a visual check. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class BirdsEyeRenderTest {
    private fun frame(dark: Boolean, metersAhead: Float, guiding: Boolean): Bitmap {
        var now = 0L
        val demo = DemoDrive { now }
        var status = NavStatus.parse(demo.request("/api/navigation/status", null), now)
        if (guiding) {
            val place = NavPlace("Demo Market", MapMath.move(status.location!!.point, 60.0, 900.0))
            status = NavStatus.parse(demo.request("/api/navigation/action", JSONObject().put("action", "select")
                .put("revision", status.revision).put("destination", place.toJson())), now)
        }
        now += 9_000
        val current = NavStatus.parse(demo.request("/api/navigation/status", null), now)
        val scene = DriveScene.parse(demo.request("/api/drive/scene", null), now)
        val bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        val ego = current.location!!.point
        val roads = RoadLine.parse(demo.request(String.format(java.util.Locale.US,
            "/api/drive/roads?latitude=%.6f&longitude=%.6f&radius=1500", ego.lat, ego.lon), null))
        BirdsEyeRenderer().draw(Canvas(bitmap), 1280, 720, MapFrame(
            ego = ego, bearing = current.location!!.bearing ?: 0.0, route = status.route.orEmpty(), routeStart = 0,
            destination = current.destination?.point, scene = scene, metric = false, dark = dark, metersAhead = metersAhead,
            panX = 0f, panY = 0f, visible = Rect(420, 90, 1280, 720), stable = Rect(420, 90, 1280, 720), showHud = true, roads = roads))
        return bitmap
    }

    private fun curve(offset: Double) = JSONObject()
        .put("x", JSONArray().apply { for (i in 0..16) put(i * 6.0) })
        .put("y", JSONArray().apply { for (i in 0..16) put(offset) })

    /** A stopped-at-a-light scene with every road object kind close enough to read. */
    private fun objects(dark: Boolean): Bitmap {
        val json = JSONObject().put("live", true).put("speed", 6.0)
            .put("engaged", JSONObject().put("active", true).put("lat", true).put("long", true))
            .put("lanes", JSONArray().put(curve(-1.8).put("p", 0.9)).put(curve(1.8).put("p", 0.9)))
            .put("edges", JSONArray().put(curve(-5.4).put("std", 0.3)).put(curve(5.4).put("std", 0.3)))
            .put("path", curve(0.0))
            .put("stop", JSONObject().put("d", 26.0).put("should", true))
            .put("objects", JSONArray()
                .put(JSONObject().put("kind", "light").put("d", 31.0).put("y", 6.5).put("lamp", "red"))
                .put(JSONObject().put("kind", "light").put("d", 31.0).put("y", -6.5).put("lamp", JSONObject.NULL))
                .put(JSONObject().put("kind", "person").put("d", 22.0).put("y", 7.2))
                .put(JSONObject().put("kind", "person").put("d", 29.0).put("y", 2.5))
                .put(JSONObject().put("kind", "cyclist").put("d", 14.0).put("y", 4.6))
                .put(JSONObject().put("kind", "stop").put("d", 40.0).put("y", -7.0)))
        val scene = DriveScene.parse(json, 0L)
        val bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        BirdsEyeRenderer().draw(Canvas(bitmap), 1280, 720, MapFrame(
            ego = DemoDrive.ORIGIN, bearing = 0.0, route = emptyList(), routeStart = 0, destination = null, scene = scene,
            metric = false, dark = dark, metersAhead = 55f, panX = 0f, panY = 0f, visible = Rect(420, 90, 1280, 720),
            stable = Rect(420, 90, 1280, 720), showHud = true))
        return bitmap
    }

    /** Approaching a mapped light with openpilot stopping for it; a cross street's stop sign must not show. */
    private fun mapped(): Bitmap {
        val json = JSONObject().put("live", true).put("speed", 8.0)
            .put("engaged", JSONObject().put("active", true).put("lat", true).put("long", true))
            .put("lanes", JSONArray().put(curve(-1.8).put("p", 0.9)).put(curve(1.8).put("p", 0.9)))
            .put("edges", JSONArray().put(curve(-5.4).put("std", 0.3)).put(curve(5.4).put("std", 0.3)))
            .put("path", curve(0.0))
            .put("stop", JSONObject().put("d", 30.0).put("should", true))
        val origin = DemoDrive.ORIGIN
        val roadsJson = JSONObject().put("origin", JSONObject().put("latitude", origin.lat).put("longitude", origin.lon))
            .put("roads", JSONArray()
                .put(JSONObject().put("c", 1).put("p", JSONArray(listOf(0.0, -50.0, 0.0, 300.0))))
                .put(JSONObject().put("c", 2).put("p", JSONArray(listOf(-150.0, 40.0, 150.0, 40.0)))))
            .put("controls", JSONArray()
                .put(JSONObject().put("k", "light").put("e", 0.5).put("n", 40.0))
                .put(JSONObject().put("k", "stop").put("e", 14.0).put("n", 40.0)))
        val bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        BirdsEyeRenderer().draw(Canvas(bitmap), 1280, 720, MapFrame(
            ego = origin, bearing = 0.0, route = emptyList(), routeStart = 0, destination = null, scene = DriveScene.parse(json, 0L),
            metric = false, dark = true, metersAhead = 55f, panX = 0f, panY = 0f, visible = Rect(420, 90, 1280, 720),
            stable = Rect(420, 90, 1280, 720), showHud = true, roads = RoadLine.parse(roadsJson), controls = RoadControl.parse(roadsJson)))
        return bitmap
    }

    private fun count(bitmap: Bitmap, color: Int): Int {
        var n = 0
        for (y in 0 until bitmap.height step 2) for (x in 0 until bitmap.width step 2) if (bitmap.getPixel(x, y) == color) n++
        return n
    }

    private fun save(bitmap: Bitmap, name: String) {
        val dir = File("build/birdseye").apply { mkdirs() }
        File(dir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun colors(bitmap: Bitmap): Int {
        val seen = HashSet<Int>()
        for (y in 0 until bitmap.height step 8) for (x in 0 until bitmap.width step 8) seen += bitmap.getPixel(x, y)
        return seen.size
    }

    @Test fun drawsRoadObjectsAndTheStopLine() {
        val night = objects(dark = true)
        save(night, "objects-night.png"); save(objects(dark = false), "objects-day.png")
        var lit = 0
        for (y in 0 until night.height step 2) for (x in 0 until night.width step 2) if (night.getPixel(x, y) == 0xFFFF453A.toInt()) lit++
        assertTrue("the red lamp is lit", lit > 0)
    }

    @Test fun drawsLaneArrowsOnOneStem() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val lanes = listOf(NavLane(true, listOf("left"), "left"), NavLane(false, listOf("straight"), null),
            NavLane(true, listOf("straight", "right"), "right"), NavLane(false, listOf("slight right", "sharp right"), null))
        val icon = requireNotNull(NavIcons.lanes(context, lanes)).icon!!.bitmap!!
        val big = Bitmap.createBitmap(icon.width * 4, icon.height * 4, Bitmap.Config.ARGB_8888)
        Canvas(big).apply { drawColor(0xFF1B4D3E.toInt()); drawBitmap(Bitmap.createScaledBitmap(icon, big.width, big.height, true), 0f, 0f, null) }
        save(big, "lanes-4x.png")
        assertTrue(colors(big) > 4)
    }

    @Test fun drawsMappedLightRedWhileStoppingAndSkipsCrossStreetSigns() {
        val bitmap = mapped()
        save(bitmap, "mapped-light.png")
        assertTrue("the mapped light shows red while openpilot stops for it", count(bitmap, 0xFFFF453A.toInt()) > 0)
        assertTrue("the cross street's stop sign is left out", count(bitmap, 0xFFC8181F.toInt()) == 0)
    }

    @Test fun drawsCloseBirdsEyeAndOverviewFrames() {
        val close = frame(dark = true, metersAhead = 60f, guiding = true)
        val overview = frame(dark = false, metersAhead = 800f, guiding = true)
        val idle = frame(dark = true, metersAhead = 90f, guiding = false)
        save(close, "close-night.png"); save(overview, "overview-day.png"); save(idle, "idle-night.png")
        assertTrue(colors(close) > 20)
        assertTrue(colors(overview) > 10)
    }
}
