package com.starpilot.auto.nav

import androidx.car.app.model.ListTemplate
import androidx.car.app.model.SearchTemplate
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.testing.TestCarContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.starpilot.auto.GalaxyCarScreen
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Builds every car template the app shows; the builders enforce Android Auto's constraints in build(). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NavTemplatesTest {
    private lateinit var context: TestCarContext
    private lateinit var controller: NavController
    private lateinit var screen: NavScreen

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override fun getLifecycle(): Lifecycle = registry
    }

    @Before fun setUp() {
        context = TestCarContext.createCarContext(RuntimeEnvironment.getApplication())
        androidx.car.app.CarContext::class.java.getDeclaredField("mCarAppApiLevel").apply { isAccessible = true }.setInt(context, 7)
        controller = NavController(context, Owner().registry)
        screen = NavScreen(context, controller)
    }

    private fun status(extra: String) = JSONObject("""{"enabled":true,"hasKey":true,"revision":"r1","isMetric":false,
        "routeKey":"0123456789abcdef","route":[{"latitude":37.0,"longitude":-122.0},{"latitude":37.01,"longitude":-122.0}],
        "location":{"latitude":37.0,"longitude":-122.0,"bearing":0},
        "favorites":[{"name":"Home","latitude":37.1,"longitude":-122.1,"label":"Home"}],"recents":[],$extra}""")

    private val destination = """"destination":{"name":"Work","latitude":37.01,"longitude":-122.0,"address":"1 Main St"}"""
    private val guiding = """"status":"guiding",$destination,"instruction":{"text":"Turn left onto Main St","maneuverType":"turn",
        "maneuverModifier":"left","distanceMeters":180,"remainingDistanceMeters":1200,"remainingDurationSeconds":160,
        "lanes":[{"active":true,"directions":["left"],"activeDirection":"left"},{"active":false,"directions":["straight","right"]}]}"""

    private fun template() = screen.onGetTemplate() as NavigationTemplate

    @Test fun connectingAndIdleShowMessages() {
        assertTrue(template().navigationInfo is MessageInfo)
        controller.error = "Galaxy app did not respond."
        assertEquals("Try demo", template().actionStrip!!.actions[0].title.toString())
        controller.error = null
        controller.applyStatus(status(""""status":"noDestination","destination":null,"instruction":null"""))
        val idle = template()
        assertTrue(idle.navigationInfo is MessageInfo)
        assertEquals(3, idle.actionStrip!!.actions.size)
        assertEquals(4, idle.mapActionStrip!!.actions.size)
    }

    @Test fun guidingShowsRoutingInfoWithLanesAndEstimate() {
        controller.scene = DriveScene.parse(JSONObject("""{"live":true,"speed":13,"road":"Oak Ave","speedLimit":13.4,
            "engaged":{"active":true,"lat":true,"long":true},"lanes":[],"edges":[],"leads":[],"cars":[]}"""), 0)
        controller.applyStatus(status(guiding))
        val template = template()
        val routing = template.navigationInfo as RoutingInfo
        assertEquals(2, routing.currentStep!!.lanes.size)
        assertTrue(routing.currentStep!!.lanesImage != null)
        assertTrue(template.destinationTravelEstimate != null)
        assertEquals(4, template.actionStrip!!.actions.size)
    }

    @Test fun routingArrivedPausedAndSetupStatesBuild() {
        controller.applyStatus(status(""""status":"routing",$destination,"instruction":null"""))
        assertTrue((template().navigationInfo as RoutingInfo).isLoading)
        controller.applyStatus(status(""""status":"arrived",$destination,"instruction":{"text":"Arrived","maneuverType":"arrive",
            "distanceMeters":0,"remainingDistanceMeters":0,"remainingDurationSeconds":0,"lanes":[]}"""))
        template()
        controller.applyStatus(status(guiding))
        controller.stopForHost()
        assertTrue(template().navigationInfo is MessageInfo)
        controller.applyStatus(JSONObject(""""status":"disabled","enabled":false,"hasKey":false,"revision":"r2"}""".let { "{" + it }))
        assertTrue(template().navigationInfo is MessageInfo)
    }

    @Test fun everyManeuverBuilds() {
        val types = listOf("turn" to "uturn", "arrive" to "left", "roundabout" to "right", "exit roundabout" to null, "merge" to "left",
            "on ramp" to "slight right", "off ramp" to "left", "fork" to "right", "continue" to "slight left", "new name" to null,
            "depart" to null, "ferry" to null, "end of road" to "sharp right", "notification" to null, "mystery" to "sideways")
        for ((type, modifier) in types) {
            controller.step(NavInstruction("Go", type, modifier, 100.0, 1000.0, 100.0, emptyList()))
        }
    }

    @Test fun searchAndEmbeddedGalaxyScreensBuild() {
        controller.applyStatus(status(""""status":"noDestination","destination":null,"instruction":null"""))
        val search = SearchScreen(context, controller, null).onGetTemplate() as SearchTemplate
        assertEquals(1, search.itemList!!.items.size)
        val galaxy = GalaxyCarScreen(context, "home", controller.api, embedded = true).onGetTemplate()
        assertTrue(galaxy is ListTemplate)
    }
}
