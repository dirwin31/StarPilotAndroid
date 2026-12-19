package com.starpilot.auto

import com.starpilot.auto.nav.DriveScene
import com.starpilot.auto.nav.MapMath
import com.starpilot.auto.nav.NavPlace
import com.starpilot.auto.nav.NavStatus
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Settings change openpilot's driving, so the car screen changes them only while parked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsWhileDrivingTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var api: CarGalaxyApi

    @Before fun setUp() {
        ReviewMode.setActive(context, true)
        api = CarGalaxyApi(context)
    }

    @After fun tearDown() = ReviewMode.setActive(context, false)

    private fun firstSwitch(): Pair<String, Int> {
        val page = api.get("/api/settings/pages/aol")
        return page.getString("view") to QuickToggles.pinnable(page).first().first
    }

    @Test fun changesWhileParkedButNotOnceTheDemoDrives() {
        val (view, row) = firstSwitch()
        assertTrue(api.preview(view, row, "On").getString("intent").isNotBlank())

        val status = NavStatus.parse(api.get("/api/navigation/status"), 0)
        val place = NavPlace("Market", MapMath.move(status.location!!.point, 60.0, 900.0))
        api.post("/api/navigation/action", JSONObject().put("action", "select").put("revision", status.revision)
            .put("destination", place.toJson()))
        val failure = runCatching { api.preview(view, row, "On") }.exceptionOrNull()
        assertEquals(CarGalaxyApi.PARKED_ONLY, failure?.message)
        val confirm = runCatching { api.confirm("any", "aol") }.exceptionOrNull()
        assertEquals(CarGalaxyApi.PARKED_ONLY, confirm?.message)
    }

    @Test fun releaseBuildsLeaveDetectedObjectsOut() {
        val json = JSONObject("""{"live":true,"objects":[{"kind":"person","d":12,"y":3}]}""")
        assertEquals(1, DriveScene.parse(json, 0, detected = true).objects.size)
        assertTrue(DriveScene.parse(json, 0, detected = false).objects.isEmpty())
    }
}
