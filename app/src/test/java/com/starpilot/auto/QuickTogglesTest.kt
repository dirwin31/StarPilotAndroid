package com.starpilot.auto

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickTogglesTest {
    private fun row(label: String, value: String = "On", available: Boolean = true, action: Boolean = true,
                    choices: List<String> = listOf("On", "Off"), page: String? = null, confirm: Boolean = false) =
        JSONObject().put("label", label).put("value", value).put("available", available).put("action", action)
            .put("choices", JSONArray(choices)).put("confirm", confirm).apply { if (page != null) put("page", page) }

    private fun page(vararg rows: JSONObject) = JSONObject().put("view", "v1").put("title", "Driving").put("rows", JSONArray(rows.toList()))

    @Test fun onlyUniqueSwitchesArePinnable() {
        val p = page(
            row("Experimental mode"),
            row("Preset", choices = listOf("Aggressive", "Standard", "Relaxed")),
            row("Preset"), row("Preset", value = "Off"),
            row("Read only", action = false),
            row("Lateral", page = "lateral"),
            row("Sentry", value = "Off", available = false)
        )
        assertEquals(listOf(0 to "Experimental mode", 6 to "Sentry"), QuickToggles.pinnable(p))
    }

    @Test fun locateFollowsRowsThatMoved() {
        val pin = QuickPin("driving", "Sentry", "Driving")
        assertEquals(2, QuickToggles.locate(page(row("A"), row("B"), row("Sentry")), pin.label))
        assertNull(QuickToggles.locate(page(row("A")), pin.label))
        assertNull(QuickToggles.locate(page(row("Sentry"), row("Sentry")), pin.label))
    }

    @Test fun tileReportsStateAndReason() {
        val pin = QuickPin("driving", "Sentry", "Driving")
        val on = QuickToggles.tile(pin, page(row("Sentry", confirm = true)))
        assertTrue(on.enabled); assertEquals("On", on.value); assertTrue(on.confirm); assertEquals(0, on.index)
        val off = QuickToggles.tile(pin, page(row("Sentry", available = false).put("reason", "Needs parked")))
        assertFalse(off.enabled); assertEquals("Needs parked", off.reason)
        assertEquals("Not found on this device", QuickToggles.tile(pin, page()).reason)
    }

    @Test fun pinsRoundTripCappedAndDeduplicated() {
        val pins = (1..8).map { QuickPin("p", "L$it", "P") } + QuickPin("p", "L1", "P")
        val decoded = QuickToggles.decode(QuickToggles.encode(pins))
        assertEquals(QuickToggles.MAX_PINS, decoded.size)
        assertEquals("L1", decoded.first().label)
        assertEquals(emptyList<QuickPin>(), QuickToggles.decode("not json"))
        assertEquals(emptyList<QuickPin>(), QuickToggles.decode(null))
    }

    @Test fun longNamesSplitAcrossTwoLines() {
        assertEquals("Sentry" to null, QuickToggles.splitLabel("Sentry"))
        assertEquals("Enable Always" to "On Lateral", QuickToggles.splitLabel("Enable Always On Lateral"))
        assertEquals("Allow lane" to "changes", QuickToggles.splitLabel("Allow lane changes"))
        assertEquals("Automatic" to "Lane Changes", QuickToggles.splitLabel("Automatic Lane Changes"))
        assertEquals("Supercalifragilistic" to null, QuickToggles.splitLabel("Supercalifragilistic"))
    }

    @Test fun linkedPagesReadsHubSectionsAndChildRows() {
        val hub = JSONObject().put("sections", JSONArray().put(JSONObject().put("id", "s")
            .put("pages", JSONArray().put(JSONObject().put("id", "driving").put("title", "Driving")))))
        assertEquals(listOf("driving" to "Driving"), QuickToggles.linkedPages(hub))
        val p = page(row("Lateral", page = "lateral"), row("Hidden", page = "hidden").put("carVisible", false), row("X"))
        assertEquals(listOf("lateral" to "Lateral"), QuickToggles.linkedPages(p))
    }
}
