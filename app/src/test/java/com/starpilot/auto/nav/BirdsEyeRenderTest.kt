package com.starpilot.auto.nav

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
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

    private fun save(bitmap: Bitmap, name: String) {
        val dir = File("build/birdseye").apply { mkdirs() }
        File(dir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun colors(bitmap: Bitmap): Int {
        val seen = HashSet<Int>()
        for (y in 0 until bitmap.height step 8) for (x in 0 until bitmap.width step 8) seen += bitmap.getPixel(x, y)
        return seen.size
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
