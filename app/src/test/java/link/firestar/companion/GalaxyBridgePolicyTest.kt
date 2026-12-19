package link.firestar.companion

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalaxyBridgePolicyTest {
    @Test fun carScreenActionsAreAllowed() {
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/system/monitor"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/models/status"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/drives/stats?timezone=America%2FNew_York"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/settings/pages/hub"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/settings/pages/conditional/foo"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/settings/pages/conditional%2Fexperimental"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/settings/pages/conditional%2fchill"))
        assertTrue(GalaxyBridgePolicy.allowed("POST", "/api/settings/preview"))
        assertTrue(GalaxyBridgePolicy.allowed("POST", "/api/settings/confirm"))
    }

    @Test fun unrelatedAndEncodedPathsAreDenied() {
        assertFalse(GalaxyBridgePolicy.allowed("POST", "/api/system/monitor"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/settings/confirm"))
        assertFalse(GalaxyBridgePolicy.allowed("POST", "/api/device/restart"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/settings/pages/../secrets"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/settings/pages/%2e%2e/secrets"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/settings/pages/conditional%252Fexperimental"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/settings/pages/conditional%2F..%2Fsecrets"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/drives/stats?timezone=America%2F..%2Fetc"))
    }

    @Test fun navigationAndSceneReadsAreAllowed() {
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/drive/scene"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/navigation/status"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/navigation/status?routeKey=0123456789abcdef"))
        assertTrue(GalaxyBridgePolicy.allowed("POST", "/api/navigation/search"))
        assertTrue(GalaxyBridgePolicy.allowed("POST", "/api/navigation/action"))
        assertTrue(GalaxyBridgePolicy.allowed("GET", "/api/drive/roads?latitude=37.779300&longitude=-122.419300&radius=1500"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/drive/roads?latitude=37.7&longitude=-122.4&radius=1500&x=1"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/drive/roads?latitude=abc&longitude=-122.4&radius=1500"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/drive/roads"))
        assertFalse(GalaxyBridgePolicy.allowed("POST", "/api/drive/scene"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/navigation/status?routeKey=XYZ"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/navigation/status?routeKey=0123456789abcdef&x=1"))
        assertFalse(GalaxyBridgePolicy.allowed("POST", "/api/navigation/phone-trip"))
        assertFalse(GalaxyBridgePolicy.allowed("POST", "/api/navigation/offline"))
        assertFalse(GalaxyBridgePolicy.allowed("GET", "/api/navigation/map/tiles/1/1/1.png"))
    }

    @Test fun navigationWritesRequireKnownShapes() {
        assertTrue(GalaxyBridgePolicy.validSearch(setOf("query"), "Coffee"))
        assertFalse(GalaxyBridgePolicy.validSearch(setOf("query"), "a"))
        assertFalse(GalaxyBridgePolicy.validSearch(setOf("query", "searchId"), "Coffee"))
        assertFalse(GalaxyBridgePolicy.validSearch(setOf("query"), 42))
        assertTrue(GalaxyBridgePolicy.validDestination(setOf("name", "latitude", "longitude", "address"), "Home", 37.7, -122.4))
        assertFalse(GalaxyBridgePolicy.validDestination(setOf("name", "latitude", "longitude", "token"), "Home", 37.7, -122.4))
        assertFalse(GalaxyBridgePolicy.validDestination(setOf("name", "latitude", "longitude"), "Home", 137.7, -122.4))
        assertFalse(GalaxyBridgePolicy.validDestination(setOf("name", "latitude", "longitude"), "", 37.7, -122.4))
        assertFalse(GalaxyBridgePolicy.validDestination(setOf("name", "latitude", "longitude"), "Home", "37.7", -122.4))
    }

    @Test fun carWritesRequireKnownFieldsAndSimpleValues() {
        assertTrue(GalaxyBridgePolicy.validPreview(setOf("view", "row", "value"), "display", 2, "On"))
        assertFalse(GalaxyBridgePolicy.validPreview(setOf("view", "row", "value"), "display", 2, "100"))
        assertTrue(GalaxyBridgePolicy.validConfirm(setOf("intent", "confirmed", "page"), "token", true, "display"))
        assertFalse(GalaxyBridgePolicy.validConfirm(setOf("intent", "confirmed"), "token", true, "display"))
        assertFalse(GalaxyBridgePolicy.validConfirm(setOf("intent", "confirmed", "page"), "token", false, "display"))
    }
}
