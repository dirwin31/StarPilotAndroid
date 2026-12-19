package com.starpilot.auto.nav

import androidx.car.app.model.Distance
import androidx.car.app.navigation.model.LaneDirection
import androidx.car.app.navigation.model.Maneuver
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavLogicTest {
    @Test fun maneuversMapToAndroidAutoTypes() {
        assertEquals(Maneuver.TYPE_TURN_NORMAL_LEFT, Maneuvers.type("turn", "left"))
        assertEquals(Maneuver.TYPE_TURN_SHARP_RIGHT, Maneuvers.type("turn", "sharp right"))
        assertEquals(Maneuver.TYPE_U_TURN_LEFT, Maneuvers.type("turn", "uturn"))
        assertEquals(Maneuver.TYPE_KEEP_RIGHT, Maneuvers.type("continue", "slight right"))
        assertEquals(Maneuver.TYPE_STRAIGHT, Maneuvers.type("continue", null))
        assertEquals(Maneuver.TYPE_NAME_CHANGE, Maneuvers.type("new name", "straight"))
        assertEquals(Maneuver.TYPE_DESTINATION_RIGHT, Maneuvers.type("arrive", "right"))
        assertEquals(Maneuver.TYPE_DESTINATION, Maneuvers.type("arrive", null))
        assertEquals(Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT, Maneuvers.type("off ramp", "sharp right"))
        assertEquals(Maneuver.TYPE_ON_RAMP_SLIGHT_LEFT, Maneuvers.type("on ramp", "slight left"))
        assertEquals(Maneuver.TYPE_FORK_LEFT, Maneuvers.type("fork", "slight left"))
        assertEquals(Maneuver.TYPE_MERGE_SIDE_UNSPECIFIED, Maneuvers.type("merge", null))
        // Roundabouts never need an exit number, which would make Maneuver.build() throw.
        assertEquals(Maneuver.TYPE_ROUNDABOUT_ENTER_CCW, Maneuvers.type("roundabout", "right"))
        assertEquals(Maneuver.TYPE_UNKNOWN, Maneuvers.type(null, null))
        assertEquals(LaneDirection.SHAPE_SLIGHT_RIGHT, Maneuvers.laneShape("slight right"))
        assertEquals(LaneDirection.SHAPE_UNKNOWN, Maneuvers.laneShape("sideways"))
    }

    @Test fun distancesRoundTheWayDriversReadThem() {
        assertEquals(40.0 to Distance.UNIT_FEET, Maneuvers.distance(12.0, false))
        assertEquals(250.0 to Distance.UNIT_FEET, Maneuvers.distance(76.0, false))
        assertEquals(0.5 to Distance.UNIT_MILES_P1, Maneuvers.distance(800.0, false))
        assertEquals(12.0 to Distance.UNIT_MILES, Maneuvers.distance(19_500.0, false))
        assertEquals(80.0 to Distance.UNIT_METERS, Maneuvers.distance(78.0, true))
        assertEquals(450.0 to Distance.UNIT_METERS, Maneuvers.distance(440.0, true))
        assertEquals(2.4 to Distance.UNIT_KILOMETERS_P1, Maneuvers.distance(2_380.0, true))
        assertEquals(0.0 to Distance.UNIT_METERS, Maneuvers.distance(Double.NaN, true))
        assertEquals("0.5 miles", Maneuvers.spokenDistance(800.0, false))
        assertEquals("1 mile", Maneuvers.spokenDistance(1_609.0, false))
    }

    @Test fun geoIntentsFromOtherApps() {
        val pin = GeoIntent.parse("geo:37.5,-122.25?q=37.5,-122.25(Coffee Shop)") as NavRequest.Place
        assertEquals("Coffee Shop", pin.place.name)
        assertEquals(37.5, pin.place.point.lat, 1e-9)
        assertEquals(NavRequest.Query("1 Main St, Springfield"), GeoIntent.parse("geo:0,0?q=1%20Main%20St%2C%20Springfield"))
        val bare = GeoIntent.parse("geo:40.0,-75.0") as NavRequest.Place
        assertEquals("Dropped pin", bare.place.name)
        assertEquals(NavRequest.Query("Airport"), GeoIntent.parse("google.navigation:q=Airport"))
        assertNull(GeoIntent.parse("geo:0,0"))
        assertNull(GeoIntent.parse("geo:95,10"))
        assertNull(GeoIntent.parse("https://example.com"))
        assertNull(GeoIntent.parse(null))
    }

    @Test fun navigationStatusParsesGuidanceAndKeepsRouteWhenUnchanged() {
        val json = JSONObject("""{"status":"guiding","enabled":true,"hasKey":true,"revision":"r1","isMetric":false,
            "destination":{"id":"abc","name":"Work","latitude":37.1,"longitude":-122.2},
            "instruction":{"text":"Turn left onto Main St","maneuverType":"turn","maneuverModifier":"left","distanceMeters":120.5,
              "remainingDistanceMeters":4000,"remainingDurationSeconds":420,
              "lanes":[{"active":true,"directions":["left"],"activeDirection":"left"},{"active":false,"directions":["straight"]}]},
            "route":[{"latitude":37.0,"longitude":-122.0},{"latitude":37.1,"longitude":-122.2},{"latitude":"x","longitude":1}],
            "routeKey":"0123456789abcdef","location":{"latitude":37.0,"longitude":-122.0,"bearing":90.0,"validForMs":2500},
            "favorites":[{"name":"Home","latitude":1.0,"longitude":2.0,"label":"Home"},{"name":"","latitude":1,"longitude":2}],"recents":[]}""")
        val status = NavStatus.parse(json, 1_000)
        assertTrue(status.guiding)
        assertEquals("left", status.instruction!!.modifier)
        assertEquals(2, status.instruction!!.lanes.size)
        assertEquals(2, status.route!!.size)
        assertEquals("0123456789abcdef", status.routeKey)
        assertEquals(90.0, status.location!!.bearing!!, 1e-9)
        assertEquals(listOf("Home"), status.favorites.map { it.name })
        json.remove("route"); json.put("routeUnchanged", true)
        assertNull(NavStatus.parse(json, 1_000).route)
        val idle = NavStatus.parse(JSONObject("""{"status":"noDestination","enabled":true,"hasKey":true,"revision":"r2","destination":null,"instruction":null}"""), 0)
        assertFalse(idle.guiding)
        assertNull(idle.destination)
    }

    @Test fun sceneParsesGeometryAndRejectsBadValues() {
        val scene = DriveScene.parse(JSONObject("""{"version":1,"live":true,"speed":20.5,"yawRate":0.01,
            "cruise":{"enabled":true,"set":29.0},"engaged":{"enabled":true,"active":true,"lat":true,"long":false},
            "blinker":{"left":true,"right":false},"blindspot":{"left":false,"right":true},"speedLimit":24.6,"advisory":null,"road":"Main St",
            "alert":{"text1":"TAKE CONTROL","text2":"","status":"critical"},
            "lanes":[{"x":[0,10,20],"y":[-1.8,-1.8,-1.7],"p":0.9},{"x":[0],"y":[1.8],"p":0.9}],
            "edges":[{"x":[0,50],"y":[-5,-5],"std":0.4}],"path":{"x":[0,30],"y":[0,0.2]},
            "leads":[{"d":30,"y":0.1,"v":20,"vRel":-1,"source":"radar"},{"d":-3,"y":0,"source":"radar"}],
            "cars":[{"id":4,"d":12,"y":3.6,"vRel":0.5}]}"""), 5)
        assertTrue(scene.live)
        assertEquals(1, scene.lanes.size)
        assertEquals(0.9f, scene.lanes[0].weight, 1e-6f)
        assertNotNull(scene.path)
        assertEquals(1, scene.leads.size)
        assertEquals(24.6f, scene.speedLimit!!, 1e-4f)
        assertNull(scene.advisory)
        assertTrue(scene.latActive && !scene.longActive && scene.blinkerLeft && scene.blindRight)
        assertEquals("critical", scene.alert!!.status)
        assertFalse(DriveScene.parse(JSONObject("""{"version":1,"live":false}"""), 0).live)
    }

    @Test fun mapMathProjectsIntoTheCarFrame() {
        val origin = GeoPoint(37.0, -122.0)
        val north = MapMath.move(origin, 0.0, 100.0)
        val east = MapMath.move(origin, 90.0, 100.0)
        assertEquals(100.0, MapMath.distance(origin, north), 0.01)
        assertEquals(90.0, MapMath.bearing(origin, east), 0.01)
        val local = MapMath.toLocal(origin, east)
        val car = MapMath.carFrame(local[0], local[1], 90.0)
        assertEquals(100.0, car[0], 0.01)   // dead ahead when heading east
        assertEquals(0.0, car[1], 0.01)
        val right = MapMath.carFrame(local[0], local[1], 0.0)
        assertEquals(100.0, right[1], 0.01) // to the right when heading north
        assertEquals(-20.0, MapMath.delta(10.0, 350.0), 1e-9)
        val route = listOf(origin, MapMath.move(origin, 90.0, 50.0), east, MapMath.move(origin, 90.0, 150.0))
        assertEquals(2, MapMath.nearestIndex(route, MapMath.move(origin, 90.0, 95.0)))
    }

    @Test fun demoDriveNavigatesToAChosenPlaceAndArrives() {
        var now = 0L
        val demo = DemoDrive { now }
        val idle = NavStatus.parse(demo.request("/api/navigation/status", null), now)
        assertEquals("noDestination", idle.status)
        assertNotNull(idle.location)
        val scene = DriveScene.parse(demo.request("/api/drive/scene", null), now)
        assertTrue(scene.live && scene.lanes.size == 4 && scene.leads.isNotEmpty())
        val results = NavPlace.list(demo.request("/api/navigation/search", JSONObject().put("query", "coffee")).optJSONArray("results"))
        assertEquals(3, results.size)
        val started = NavStatus.parse(demo.request("/api/navigation/action", JSONObject().put("action", "select")
            .put("revision", idle.revision).put("destination", results[0].toJson())), now)
        assertTrue(started.guiding)
        assertTrue(started.route!!.size >= 2)
        val unchanged = NavStatus.parse(demo.request("/api/navigation/status?routeKey=${started.routeKey}", null), now)
        assertNull(unchanged.route)
        now += 30L * 60 * 1000
        assertEquals("arrived", NavStatus.parse(demo.request("/api/navigation/status", null), now).status)
        now += 20_000
        assertEquals("noDestination", NavStatus.parse(demo.request("/api/navigation/status", null), now).status)
    }
}
