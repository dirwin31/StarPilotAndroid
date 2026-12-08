package com.starpilot.auto

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.URLEncoder
import java.util.concurrent.Executors

/** Phone-only picker for the car's quick toggles. Choosing is setup, so it never happens on the car screen. */
class QuickTogglePickerActivity : Activity() {
    private companion object { const val MAX_PAGES = 80 }

    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var api: CarGalaxyApi
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private val pins = mutableListOf<QuickPin>()
    private var active = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        api = CarGalaxyApi(applicationContext)
        pins += QuickToggles.load(this)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(36), dp(24), dp(32))
        }
        list.addView(label(getString(R.string.quick_heading), 25f, 0xFFF3F2F8.toInt()))
        list.addView(label(getString(R.string.quick_picker_intro, QuickToggles.MAX_PINS), 14f, 0xFF9D9BB8.toInt()).apply {
            setPadding(0, dp(8), 0, dp(8))
        })
        status = label(getString(R.string.quick_loading), 14f, 0xFFB9B7CA.toInt()).apply { setPadding(0, dp(12), 0, dp(12)) }
        list.addView(status)
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xFF070712.toInt())
            addView(list)
        })
        discover()
    }

    override fun onDestroy() {
        active = false
        worker.shutdownNow()
        runCatching { api.close() }
        super.onDestroy()
    }

    /** Walks the settings pages Galaxy links from the hub and collects the switches that can be pinned. */
    private fun discover() {
        worker.execute {
            val groups = mutableListOf<Pair<String, List<QuickPin>>>()
            val result = runCatching {
                val queue = ArrayDeque(QuickToggles.linkedPages(api.get("/api/settings/pages/hub")))
                val seen = mutableSetOf("hub")
                while (queue.isNotEmpty() && seen.size <= MAX_PAGES && active) {
                    val (id, title) = queue.removeFirst()
                    if (!seen.add(id)) continue
                    runOnUiThread { if (active) status.text = getString(R.string.quick_loading_page, title) }
                    val page = runCatching { api.get("/api/settings/pages/" + URLEncoder.encode(id, "UTF-8")) }.getOrNull() ?: continue
                    val pageTitle = page.optString("title").ifBlank { title }
                    val found = QuickToggles.pinnable(page).map { QuickPin(id, it.second, pageTitle) }
                    if (found.isNotEmpty()) groups += pageTitle to found
                    queue.addAll(QuickToggles.linkedPages(page))
                }
            }
            runOnUiThread {
                if (!active) return@runOnUiThread
                result.onFailure {
                    status.text = it.message ?: getString(R.string.review_unavailable_detail)
                    return@runOnUiThread
                }
                status.text = if (groups.isEmpty()) getString(R.string.quick_none_found) else ""
                val known = groups.flatMap { it.second }.map { it.key }.toSet()
                val missing = pins.filter { it.key !in known }
                if (missing.isNotEmpty()) groups += getString(R.string.quick_missing) to missing
                groups.forEach { (title, items) -> addGroup(title, items) }
            }
        }
    }

    private fun addGroup(title: String, items: List<QuickPin>) {
        list.addView(label(title, 17f, 0xFFF3F2F8.toInt()).apply { setPadding(0, dp(20), 0, dp(4)) })
        items.forEach { pin ->
            list.addView(CheckBox(this).apply {
                text = pin.label
                textSize = 15f
                setTextColor(0xFFE4E2F0.toInt())
                minHeight = dp(48)
                isChecked = pins.any { it.key == pin.key }
                setOnCheckedChangeListener { box, checked ->
                    if (checked && pins.none { it.key == pin.key }) {
                        if (pins.size >= QuickToggles.MAX_PINS) {
                            box.isChecked = false
                            Toast.makeText(this@QuickTogglePickerActivity,
                                getString(R.string.quick_limit, QuickToggles.MAX_PINS), Toast.LENGTH_SHORT).show()
                            return@setOnCheckedChangeListener
                        }
                        pins += pin
                    } else if (!checked) pins.removeAll { it.key == pin.key }
                    QuickToggles.save(this@QuickTogglePickerActivity, pins)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun label(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
