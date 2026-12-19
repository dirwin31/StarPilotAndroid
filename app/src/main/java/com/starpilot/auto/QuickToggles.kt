package com.starpilot.auto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Favourite On/Off settings shown as one-tap tiles in Android Auto.
 * A pin is the settings page plus the row label; comma's row indexes and view tokens are
 * looked up fresh on every read and save, because tokens expire and rows can move.
 */
internal data class QuickPin(val page: String, val label: String, val pageTitle: String) {
    val key: String get() = "$page\n$label"
}

/** One pinned setting as the car shows it right now. */
internal data class QuickTile(
    val pin: QuickPin,
    val index: Int?,
    val value: String?,
    val enabled: Boolean,
    val confirm: Boolean,
    val reason: String
)

internal object QuickToggles {
    const val MAX_PINS = 6
    private const val PREFERENCES = "quick_toggles"

    private fun storeKey(context: Context) = if (ReviewMode.isActive(context)) "demo_pins" else "pins"

    /** Test Mode starts with the sample controls pinned so the Quick tab works without any phone setup. */
    private val demoDefaults = listOf(
        QuickPin("curve", "Curve Speed Controller", "Curve Speed Controller"),
        QuickPin("slc", "Speed Limit Controller", "Speed Limit Controller"),
        QuickPin("aol", "Enable Always On Lateral", "Always On Lateral"),
        QuickPin("sounds", "Green Light Alert", "Sounds & Alerts")
    )

    fun load(context: Context): List<QuickPin> {
        val raw = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(storeKey(context), null)
        return if (raw == null && ReviewMode.isActive(context)) demoDefaults else decode(raw)
    }

    fun save(context: Context, pins: List<QuickPin>) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(storeKey(context), encode(pins)).apply()
    }

    fun encode(pins: List<QuickPin>): String = JSONArray().apply {
        pins.distinctBy { it.key }.take(MAX_PINS).forEach {
            put(JSONObject().put("page", it.page).put("label", it.label).put("pageTitle", it.pageTitle))
        }
    }.toString()

    fun decode(raw: String?): List<QuickPin> {
        val array = runCatching { JSONArray(raw ?: return emptyList()) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val page = item.optString("page")
            val label = item.optString("label")
            if (page.isBlank() || label.isBlank()) null
            else QuickPin(page, label, item.optString("pageTitle", page))
        }.distinctBy { it.key }.take(MAX_PINS)
    }

    private fun choices(row: JSONObject): List<String> {
        val array = row.optJSONArray("choices") ?: return emptyList()
        return (0 until array.length()).map { array.optString(it) }
    }

    private fun isSwitch(row: JSONObject): Boolean =
        row.optString("page").isEmpty() && row.optBoolean("action") &&
            choices(row).let { it.size == 2 && it.toSet() == setOf("On", "Off") }

    /** Rows of a settings page that can be pinned: On/Off switches whose label is unique on the page. */
    fun pinnable(page: JSONObject): List<Pair<Int, String>> {
        val rows = page.optJSONArray("rows") ?: return emptyList()
        val labels = (0 until rows.length()).map { rows.optJSONObject(it)?.optString("label").orEmpty() }
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val label = labels[i]
            if (label.isBlank() || labels.count { it == label } != 1 || !isSwitch(row)) null else i to label
        }
    }

    /** Index of the pinned row on a freshly read page, or null when it is gone or no longer unique. */
    fun locate(page: JSONObject, label: String): Int? = pinnable(page).firstOrNull { it.second == label }?.first

    fun tile(pin: QuickPin, page: JSONObject): QuickTile {
        val index = locate(page, pin.label)
            ?: return QuickTile(pin, null, null, false, false, "Not found on this device")
        val row = page.getJSONArray("rows").getJSONObject(index)
        val value = row.optString("value").takeIf { it == "On" || it == "Off" }
        val enabled = value != null && carSwitchAllowed(choices(row), row.optBoolean("available"), row.optBoolean("action"), value)
        val reason = if (enabled) "" else row.optString("reason").take(120).ifBlank { "Unavailable right now" }
        return QuickTile(pin, index, value, enabled, row.optBoolean("confirm"), reason)
    }

    /**
     * Grid tiles show one title line and one text line. Long names are split at a word break so the
     * whole name shows across both lines; the tile icon then carries the On/Off state.
     */
    fun splitLabel(label: String, lineChars: Int = 13): Pair<String, String?> {
        if (label.length <= lineChars) return label to null
        val words = label.split(' ').filter { it.isNotEmpty() }
        var first = ""
        var used = 0
        for (word in words) {
            val next = if (first.isEmpty()) word else "$first $word"
            if (next.length > lineChars && first.isNotEmpty()) break
            first = next
            used++
        }
        if (used >= words.size) return label to null
        return first to words.drop(used).joinToString(" ")
    }

    /** Settings pages a page links to, from hub sections or rows that open another page. */
    fun linkedPages(page: JSONObject): List<Pair<String, String>> {
        val found = mutableListOf<Pair<String, String>>()
        page.optJSONArray("sections")?.let { sections ->
            for (s in 0 until sections.length()) {
                val pages = sections.optJSONObject(s)?.optJSONArray("pages") ?: continue
                for (p in 0 until pages.length()) {
                    val destination = pages.optJSONObject(p) ?: continue
                    val id = destination.optString("id")
                    if (id.isNotBlank()) found += id to destination.optString("title", id)
                }
            }
        }
        page.optJSONArray("rows")?.let { rows ->
            for (r in 0 until rows.length()) {
                val row = rows.optJSONObject(r) ?: continue
                val id = row.optString("page")
                if (id.isNotBlank() && row.optBoolean("carVisible", true)) found += id to row.optString("label", id)
            }
        }
        return found.distinctBy { it.first }
    }
}
