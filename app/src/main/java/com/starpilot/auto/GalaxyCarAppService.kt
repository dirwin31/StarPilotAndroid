package com.starpilot.auto

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.ScreenManager
import android.content.res.Configuration
import com.starpilot.auto.nav.GeoIntent
import com.starpilot.auto.nav.NavController
import com.starpilot.auto.nav.NavRequest
import com.starpilot.auto.nav.NavScreen
import com.starpilot.auto.nav.SearchScreen
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.constraints.ConstraintManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Tab
import androidx.car.app.model.TabContents
import androidx.car.app.model.TabTemplate
import androidx.car.app.model.Toggle
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Android Auto shows a small, template-only view of the connected Galaxy device.
 * Galaxy remains the authority for availability and vehicle state at both preview and save.
 */
class GalaxyCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(this).addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample).build()
        }
    override fun onCreateSession(): Session = object : Session() {
        private var controller: NavController? = null
        private var root: NavScreen? = null

        override fun onCreateScreen(intent: Intent): Screen {
            val nav = NavController(carContext, lifecycle)
            val screen = NavScreen(carContext, nav)
            controller = nav
            root = screen
            val request = navigationRequest(intent) ?: return screen
            return when (request) {
                is NavRequest.Place -> { nav.select(request.place) { error -> error?.let { toast(it) } }; screen }
                is NavRequest.Query -> {
                    // Deep link: the map stays underneath so Back returns to it.
                    carContext.getCarService(ScreenManager::class.java).push(screen)
                    SearchScreen(carContext, nav, request.text)
                }
            }
        }

        override fun onNewIntent(intent: Intent) {
            val nav = controller ?: return
            when (val request = navigationRequest(intent)) {
                is NavRequest.Place -> {
                    carContext.getCarService(ScreenManager::class.java).popToRoot()
                    nav.select(request.place) { error -> error?.let { toast(it) } }
                }
                is NavRequest.Query -> {
                    carContext.getCarService(ScreenManager::class.java).popToRoot()
                    root?.openSearch(request.text)
                }
                null -> Unit
            }
        }

        override fun onCarConfigurationChanged(newConfiguration: Configuration) {
            root?.invalidate()
        }

        private fun toast(message: String) = CarToast.makeText(carContext, message.take(120), CarToast.LENGTH_LONG).show()

        private fun navigationRequest(intent: Intent): NavRequest? =
            if (intent.action == CarContext.ACTION_NAVIGATE) GeoIntent.parse(intent.dataString) else null
    }
}

internal class GalaxyCarScreen(
    context: CarContext,
    private val page: String,
    private val api: CarGalaxyApi,
    /** Opened from the navigation map: plain lists with Back instead of the tabbed home. */
    private val embedded: Boolean = false
) : Screen(context) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var snapshot: JSONObject? = null
    private var error: String? = null
    private var driving: JSONObject? = null
    private var drivingError: String? = null
    private var model: JSONObject? = null
    private var loading = false
    private var generation = 0
    private var settingsPage = 0
    private var activeTab = if (!embedded && context.carAppApiLevel >= 6 && QuickToggles.load(context).isNotEmpty()) "quick" else "home"
    private var quick: List<QuickTile>? = null
    private var quickError: String? = null
    private var quickLoading = false
    private var quickBusy: String? = null
    private var navigation: JSONObject? = null
    private var navigationLoading = false
    private var navigationError: String? = null
    private var savingToggle: Int? = null
    private val liveTelemetry = page == "home"
    private val poll = object : Runnable {
        override fun run() {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            if (page == "home" && activeTab == "toggles") {
                main.postDelayed(this, 30_000L)
                return
            }
            if (page == "home" && activeTab == "quick") loadQuick()
            else if (!loading) refresh()
            main.postDelayed(this, 30_000L)
        }
    }

    init {
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (showsQuick()) loadQuick()
                    if (liveTelemetry) main.postDelayed(poll, 30_000L)
                    else if (page != "home" && snapshot != null) refresh()
                }
                Lifecycle.Event.ON_STOP -> main.removeCallbacks(poll)
                Lifecycle.Event.ON_DESTROY -> {
                    main.removeCallbacks(poll)
                    generation++
                    worker.shutdownNow()
                }
                else -> Unit
            }
        })
        refresh()
    }

    override fun onGetTemplate(): Template {
        if (page == "home") return homeTemplate()
        if (page == "quick") return quickTemplate(true)
        val data = snapshot
        if (data == null && error != null) {
            val issue = ItemList.Builder().addItem(connectionRow())
            if (!api.isTestMode && !api.hasCompanionConnection) issue.addItem(testModeRow())
            return ListTemplate.Builder().setTitle("Galaxy").setHeaderAction(Action.BACK)
                .setSingleList(issue.build()).build()
        }
        val list = ItemList.Builder()
        if (page == "sections") {
            addSections(list, data)
        } else if (page.startsWith("section:")) {
            val pages = findSection(data, page.removePrefix("section:"))?.optJSONArray("pages")
            if (pages != null) for (index in 0 until pages.length()) {
                val destination = pages.optJSONObject(index) ?: continue
                val id = destination.optString("id")
                if (id.isNotBlank()) list.addItem(row(destination.optString("title", id), "Open controls") { open(id) })
            }
        } else if (page == "monitor") {
            addStatistics(list, data)
        } else {
            val rows = data?.optJSONArray("rows")
            val visible = (0 until (rows?.length() ?: 0)).filter { index ->
                val item = rows?.optJSONObject(index)
                val choices = item?.optJSONArray("choices")
                item?.optString("page")?.isNotBlank() == true && item.optBoolean("carVisible", true) ||
                    (choices?.length() == 2 && setOf(choices.optString(0), choices.optString(1)) == setOf("On", "Off"))
            }
            val maxPage = if (visible.isEmpty()) 0 else (visible.size - 1) / 4
            settingsPage = settingsPage.coerceIn(0, maxPage)
            if (settingsPage > 0) list.addItem(row("Previous", "Earlier controls") { settingsPage--; invalidate() })
            if (rows != null) for (position in (settingsPage * 4) until minOf(visible.size, (settingsPage + 1) * 4)) {
                val i = visible[position]
                val item = rows.optJSONObject(i) ?: continue
                val label = item.optString("label", "Setting")
                val child = item.optString("page")
                val value = item.optString("value")
                if (child.isNotEmpty()) {
                    val available = item.optBoolean("available", true)
                    val description = item.optString("reason").take(300)
                    val childRow = Row.Builder().setTitle(label)
                        .addText(if (available) description.ifBlank { "Open settings" } else "Unavailable")
                    if (!available && description.isNotBlank()) childRow.addText(description)
                    if (available) childRow.setOnClickListener { open(child) }
                    else if (carContext.carAppApiLevel >= 5) childRow.setEnabled(false)
                    list.addItem(childRow.build())
                } else {
                    val choices = item.optJSONArray("choices")
                    val options = if (choices == null) emptyList() else (0 until choices.length()).map { choices.optString(it) }
                    val available = item.optBoolean("available")
                    val action = item.optBoolean("action")
                    val binary = value in setOf("On", "Off") && options.size == 2 && options.toSet() == setOf("On", "Off")
                    val enabled = carSwitchAllowed(options, available, action, value)
                    val description = item.optString("reason").take(300)
                    val status = when {
                        !available -> "Disabled"
                        !action -> "Read only"
                        !binary -> "Unavailable"
                        else -> ""
                    }
                    val settingRow = Row.Builder().setTitle(label)
                    val detail = listOf(status, description).filter(String::isNotBlank).joinToString(" · ")
                    if (detail.isNotBlank()) settingRow.addText(detail)
                    if (binary && (enabled || carContext.carAppApiLevel >= 5)) {
                        val toggle = Toggle.Builder { checked ->
                            if (!enabled || savingToggle != null) return@Builder
                            val view = data.optString("view")
                            if (view.isBlank()) return@Builder
                            if (item.optBoolean("confirm")) {
                                screenManager.push(GalaxyCarConfirmationScreen(
                                    carContext, api, page, view, i, label, if (checked) "On" else "Off"
                                ) { refresh() })
                            } else saveToggle(view, i, checked)
                        }.setChecked(value == "On")
                        if (carContext.carAppApiLevel >= 5) toggle.setEnabled(enabled && savingToggle == null)
                        settingRow.setToggle(toggle.build())
                    } else if (carContext.carAppApiLevel >= 5) settingRow.setEnabled(false)
                    list.addItem(settingRow.build())
                }
            }
            if (settingsPage < maxPage) list.addItem(row("Next", "More controls") { settingsPage++; invalidate() })
        }
        if (list.build().items.isEmpty()) {
            list.addItem(Row.Builder().setTitle(if (loading) "Loading…" else "No toggles on this page").build())
        }
        return ListTemplate.Builder().setTitle(if (page == "sections") "Toggles" else if (page.startsWith("section:")) findSection(data, page.removePrefix("section:"))?.optString("title") ?: "Toggles" else if (page == "monitor") "Device Health" else data?.optString("title", "Controls") ?: "Controls")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }

    private fun homeTemplate(): Template {
        if (activeTab == "quick" && carContext.carAppApiLevel >= 6 && !embedded) return tabs(quickTemplate(false))
        val list = ItemList.Builder()
        if (embedded) {
            // Android Auto shows six rows while driving, so the settings come before the trip summary.
            list.addItem(row("Toggles", "Galaxy settings by category") { open("sections") })
            list.addItem(row("Quick toggles", "Your favourite switches") { open("quick") })
            list.addItem(row("Device Health", "Model and device status") { open("monitor") })
        }
        when (activeTab) {
            "home" -> addOverview(list)
            "monitor" -> if (snapshot == null) addConnectionActions(list) else addStatistics(list, snapshot)
            else -> when {
                snapshot == null -> addConnectionActions(list)
                navigationError != null -> list.addItem(connectionRow("Controls unavailable") { loadNavigation() })
                else -> addSections(list, navigation)
            }
        }
        if (api.isTestMode) list.addItem(row("Exit Test Mode", "Try the Galaxy app connection") { switchMode(false) })
        if (carContext.carAppApiLevel < 6 || embedded) {
            if (!embedded) {
                list.addItem(row("Quick toggles", "Your favourite switches") { open("quick") })
                list.addItem(row("Device Health", "Model and device status") { open("monitor") })
                list.addItem(row("Toggles", "Galaxy settings by category") { open("sections") })
            }
            return ListTemplate.Builder().setTitle("Galaxy").setHeaderAction(if (embedded) Action.BACK else Action.APP_ICON)
                .setSingleList(list.build()).build()
        }
        return tabs(ListTemplate.Builder().setSingleList(list.build()).build())
    }

    private fun tabs(content: Template): Template {
        val tabs = listOf(
            Triple("quick", "Quick", R.drawable.ic_car_quick),
            Triple("home", "Home", R.drawable.ic_car_overview),
            Triple("monitor", "Device Health", R.drawable.ic_car_temperatures),
            Triple("toggles", "Toggles", R.drawable.ic_car_toggles)
        )
        val builder = TabTemplate.Builder(object : TabTemplate.TabCallback {
            override fun onTabSelected(tabContentId: String) {
                if (activeTab == tabContentId) return
                activeTab = tabContentId
                invalidate()
                if (activeTab == "toggles" && snapshot != null) loadNavigation()
                if (activeTab == "quick") loadQuick()
            }
        }).setHeaderAction(Action.APP_ICON).setActiveTabContentId(activeTab)
            .setTabContents(TabContents.Builder(content).build())
        tabs.forEach { (id, title, icon) ->
            builder.addTab(Tab.Builder().setContentId(id).setTitle(title)
                .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, icon)).build()).build())
        }
        return builder.build()
    }

    private fun addOverview(list: ItemList.Builder) {
        list.addItem(connectionRow())
        if (snapshot == null) {
            if (!api.isTestMode && error != null && !api.hasCompanionConnection) list.addItem(testModeRow())
            return
        }
        val stats = driving
        if (stats == null) {
            list.addItem(Row.Builder().setTitle("Recent device activity")
                .addText(if (drivingError == null) "Loading…" else "Trip data unavailable").build())
            return
        }
        val metric = stats.optBoolean("isMetric", true)
        val last = stats.optJSONObject("lastDrive")
        list.addItem(Row.Builder().setTitle("Last trip summary")
            .addText(if (last == null) "No saved drives yet" else
                "${distance(last.optDouble("distanceMeters", Double.NaN), metric)} · " +
                    "${duration(last.optDouble("durationSeconds", Double.NaN))} · " +
                    "${displayedReading(last.optDouble("engagedPercent", Double.NaN), "%")} engaged").build())
        val totals = stats.optJSONObject("totals")
        list.addItem(Row.Builder().setTitle("Synced logs")
            .addText("${distance(totals?.optDouble("distanceMeters", Double.NaN), metric)} · " +
                "${totals?.optInt("drives") ?: 0} drives · ${duration(totals?.optDouble("engagedSeconds", Double.NaN))} engaged").build())
        val week = stats.optJSONObject("week")
        list.addItem(Row.Builder().setTitle("This week")
            .addText("${distance(week?.optDouble("distanceMeters", Double.NaN), metric)} · " +
                "${duration(week?.optDouble("durationSeconds", Double.NaN))} · " +
                "${displayedReading(week?.optDouble("engagedPercent", Double.NaN), "%")} engaged").build())
    }

    private fun showsQuick() = page == "quick" || page == "home" && activeTab == "quick"

    private fun quickTemplate(standalone: Boolean): Template {
        val pins = QuickToggles.load(carContext)
        val tiles = quick
        if (pins.isEmpty() || tiles == null && quickError != null) {
            val list = ItemList.Builder()
            if (pins.isEmpty()) list.addItem(Row.Builder().setTitle("No quick toggles yet")
                .addText("Choose them in the Galaxy: AA phone app when parked").build())
            else list.addItem(connectionRow(quickError) { loadQuick() })
            if (!api.isTestMode && !api.hasCompanionConnection) list.addItem(testModeRow())
            val template = ListTemplate.Builder().setSingleList(list.build())
            if (standalone) template.setTitle("Quick toggles").setHeaderAction(Action.BACK)
            return template.build()
        }
        val grid = GridTemplate.Builder()
        if (standalone) grid.setTitle("Quick toggles").setHeaderAction(Action.BACK)
        if (tiles == null) return grid.setLoading(true).build()
        val items = ItemList.Builder()
        tiles.take(quickLimit()).forEach { tile ->
            val (title, rest) = QuickToggles.splitLabel(tile.pin.label)
            val item = GridItem.Builder().setTitle(title)
            if (quickBusy == tile.pin.key) item.setLoading(true)
            else {
                val icon = when {
                    !tile.enabled -> R.drawable.ic_quick_unavailable
                    tile.value == "On" -> R.drawable.ic_quick_on
                    else -> R.drawable.ic_quick_off
                }
                item.setText(rest ?: if (tile.enabled) tile.value.orEmpty() else "Unavailable")
                    .setImage(CarIcon.Builder(IconCompat.createWithResource(carContext, icon)).build(), GridItem.IMAGE_TYPE_LARGE)
                    .setOnClickListener { flipQuick(tile) }
            }
            items.addItem(item.build())
        }
        return grid.setSingleList(items.build()).build()
    }

    private fun quickLimit(): Int = if (carContext.carAppApiLevel >= 2) runCatching {
        carContext.getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_GRID)
    }.getOrDefault(QuickToggles.MAX_PINS).coerceIn(1, QuickToggles.MAX_PINS) else QuickToggles.MAX_PINS

    private fun loadQuick() {
        if (quickLoading) return
        val pins = QuickToggles.load(carContext)
        if (pins.isEmpty()) {
            val changed = quick != emptyList<QuickTile>() || quickError != null
            quick = emptyList()
            quickError = null
            if (changed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) invalidate()
            return
        }
        quickLoading = true
        worker.execute {
            var failure: Throwable? = null
            val pages = pins.map { it.page }.distinct().associateWith { id ->
                runCatching { api.get(settingsPath(id)) }.onFailure { failure = it }.getOrNull()
            }
            val tiles = pins.map { pin ->
                pages[pin.page]?.let { QuickToggles.tile(pin, it) }
                    ?: QuickTile(pin, null, null, false, false, failure?.message ?: "Galaxy is unavailable")
            }
            main.post {
                if (lifecycle.currentState == Lifecycle.State.DESTROYED) return@post
                quickLoading = false
                val before = quick to quickError
                // Once tiles are showing, keep the grid and show per-tile reasons instead of swapping templates.
                if (pages.values.all { it == null } && quick == null) {
                    quickError = failure?.message ?: "Galaxy is unavailable"
                } else {
                    quick = tiles
                    quickError = null
                }
                if (showsQuick() && before != (quick to quickError)) invalidate()
            }
        }
    }

    private fun flipQuick(tile: QuickTile) {
        if (quickBusy != null) return
        if (!tile.enabled) {
            CarToast.makeText(carContext, tile.reason, CarToast.LENGTH_LONG).show()
            loadQuick()
            return
        }
        quickBusy = tile.pin.key
        invalidate()
        worker.execute {
            // Re-read the page so the view token and row index are current, and the change goes from what comma has now.
            val result = runCatching {
                val fresh = api.get(settingsPath(tile.pin.page))
                val now = QuickToggles.tile(tile.pin, fresh)
                val index = now.index
                check(now.enabled && index != null) { now.reason }
                val view = fresh.optString("view")
                check(view.isNotBlank()) { "Galaxy could not open this setting" }
                val target = if (now.value == "On") "Off" else "On"
                if (now.confirm) target to Triple(view, index, target)
                else {
                    api.confirm(api.preview(view, index, target).getString("intent"), tile.pin.page)
                    target to null
                }
            }
            main.post {
                if (lifecycle.currentState == Lifecycle.State.DESTROYED) return@post
                quickBusy = null
                result.onSuccess { (target, confirm) ->
                    // Show the saved value straight away; the reload below confirms it with comma.
                    if (confirm == null) quick = quick?.map { if (it.pin.key == tile.pin.key) it.copy(value = target) else it }
                    if (confirm != null) screenManager.push(GalaxyCarConfirmationScreen(
                        carContext, api, tile.pin.page, confirm.first, confirm.second, tile.pin.label, confirm.third
                    ) { loadQuick() })
                }.onFailure {
                    CarToast.makeText(carContext, it.message ?: "Galaxy could not save the change", CarToast.LENGTH_LONG).show()
                }
                invalidate()
                loadQuick()
            }
        }
    }

    private fun settingsPath(id: String) = "/api/settings/pages/" + URLEncoder.encode(id, "UTF-8")

    private fun distance(meters: Double?, metric: Boolean) =
        displayedReading(meters?.div(if (metric) 1000.0 else 1609.344), if (metric) "km" else "mi")

    private fun duration(seconds: Double?): String {
        if (seconds == null || !seconds.isFinite()) return "Unavailable"
        val minutes = (seconds / 60).toInt()
        return if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "${minutes}m"
    }

    private fun addStatistics(list: ItemList.Builder, data: JSONObject?) {
        val memory = data?.optJSONObject("memory")
        val vitals = data?.optJSONObject("vitals")
        list.addItem(Row.Builder().setTitle("Device load")
            .addText("CPU ${displayedReading(data?.optDouble("cpuPercent", Double.NaN), "%")} · RAM ${displayedReading(memory?.optDouble("percent", Double.NaN), "%")}").build())
        list.addItem(Row.Builder().setTitle("Current model").addText(modelName()).build())
        list.addItem(Row.Builder().setTitle("Operating temperature")
            .addText(displayedReading(vitals?.optDouble("cpuTempC", Double.NaN), "°C")).build())
    }

    private fun modelName(): String {
        val data = model ?: return "Unavailable"
        val id = data.optString("loadedId")
        val health = data.optString("health")
        if (id.isBlank() || id == "null") return when (health) {
            "loading" -> "Loading…"
            "unavailable" -> "No running model"
            else -> "Identity unavailable"
        }
        val catalog = data.optJSONArray("catalog")
        val name = (0 until (catalog?.length() ?: 0)).firstNotNullOfOrNull { i ->
            catalog?.optJSONObject(i)?.takeIf { it.optString("id") == id }?.optString("name")
        } ?: id
        return if (health == "active") name else "$name · $health"
    }

    private fun findSection(data: JSONObject?, id: String): JSONObject? {
        val sections = data?.optJSONArray("sections") ?: return null
        return (0 until sections.length()).firstNotNullOfOrNull { index ->
            sections.optJSONObject(index)?.takeIf { it.optString("id") == id }
        }
    }

    private fun addSections(list: ItemList.Builder, data: JSONObject?) {
        val sections = data?.optJSONArray("sections")
        if (sections != null) {
            for (index in 0 until sections.length()) {
                val section = sections.optJSONObject(index) ?: continue
                val pages = section.optJSONArray("pages") ?: continue
                val id = section.optString("id")
                if (id.isBlank() || pages.length() == 0) continue
                val destination = if (pages.length() == 1) pages.optJSONObject(0)?.optString("id").orEmpty() else "section:$id"
                if (destination.isNotBlank()) list.addItem(row(section.optString("title", id), "${pages.length()} control groups") { open(destination) })
            }
            return
        }
        val rows = data?.optJSONArray("rows")
        if (rows != null) for (index in 0 until rows.length()) {
            val item = rows.optJSONObject(index) ?: continue
            val id = item.optString("page")
            if (id.isNotBlank() && item.optBoolean("carVisible", true))
                list.addItem(row(item.optString("label", id), "Open controls") { open(id) })
        }
        if (data == null) list.addItem(Row.Builder().setTitle("Loading controls…").build())
    }

    private fun loadNavigation() {
        if (snapshot == null || navigation != null || navigationLoading) return
        navigationLoading = true
        navigationError = null
        if (activeTab == "toggles") invalidate()
        worker.execute {
            val result = runCatching { api.get("/api/settings/pages/hub") }
            main.post {
                if (lifecycle.currentState == Lifecycle.State.DESTROYED) return@post
                navigationLoading = false
                result.onSuccess { navigation = it; navigationError = null }
                    .onFailure { navigationError = it.message ?: "Settings are unavailable" }
                if (activeTab == "toggles") invalidate()
            }
        }
    }

    private fun connectionRow(
        message: String? = null,
        retry: () -> Unit = { refresh(true) }
    ): Row {
        val detail = when {
            api.isTestMode -> "Sample data · No device connection"
            loading -> "Connecting…"
            message != null -> "$message · Tap to retry"
            error?.contains("Set up this Galaxy app", ignoreCase = true) == true ->
                "Set up this Galaxy app on phone when parked · Retry"
            error?.contains("Sign in", ignoreCase = true) == true -> "Sign in on your phone when parked"
            error != null -> "Unable to connect · Tap to retry"
            else -> "${api.lastTransport} · Tap to refresh"
        }
        return Row.Builder().setTitle(if (api.isTestMode) "Test Mode" else "Galaxy connection")
            .addText(detail).setOnClickListener(retry).build()
    }

    private fun addConnectionActions(list: ItemList.Builder) {
        list.addItem(connectionRow())
        if (!api.isTestMode && error != null && !api.hasCompanionConnection) list.addItem(testModeRow())
    }

    private fun testModeRow(): Row = row("Test Mode", "Explore sample controls without Galaxy or hardware") {
        switchMode(true)
    }

    private fun switchMode(enabled: Boolean) {
        ReviewMode.setActive(carContext, enabled)
        generation++
        loading = false
        snapshot = null
        error = null
        driving = null
        drivingError = null
        model = null
        navigation = null
        navigationError = null
        navigationLoading = false
        savingToggle = null
        refresh(true)
    }

    private fun row(title: String, subtitle: String, click: () -> Unit) =
        Row.Builder().setTitle(title).addText(subtitle).setOnClickListener(click).build()

    private fun displayedReading(number: Double?, unit: String): String =
        if (number == null || !number.isFinite()) "Unavailable" else
            if (unit.isEmpty()) number.toInt().toString() else
                (if (unit == "%" || unit == "°C") "%.1f%s" else "%.1f %s").format(number, unit)

    private fun open(name: String) {
        // Preserve the section for Back; older hosts also have a separate Controls screen.
        val maxDepth = if (embedded) 4 else if (carContext.carAppApiLevel < 6) 4 else 3
        if (screenManager.stackSize >= maxDepth) screenManager.pop()
        screenManager.push(GalaxyCarScreen(carContext, name, api, embedded))
    }

    private fun visibleHomeReadings(): String = when (activeTab) {
        "home" -> "$error|$drivingError|${api.lastTransport}|${driving?.optJSONObject("lastDrive")}|${driving?.optJSONObject("totals")}|${driving?.optJSONObject("week")}" 
        "monitor" -> "$error|${model?.optString("loadedId")}|${model?.optString("health")}|${snapshot?.optDouble("cpuPercent")}|${snapshot?.optJSONObject("memory")}|${snapshot?.optJSONObject("vitals")}|${snapshot?.optJSONArray("cores")}"
        else -> "toggles"
    }

    private fun saveToggle(view: String, index: Int, checked: Boolean) {
        if (savingToggle != null) return
        savingToggle = index
        worker.execute {
            val result = runCatching {
                val preview = api.preview(view, index, if (checked) "On" else "Off")
                api.confirm(preview.getString("intent"), page)
            }
            main.post {
                if (lifecycle.currentState == Lifecycle.State.DESTROYED) return@post
                savingToggle = null
                result.exceptionOrNull()?.let { failure ->
                    CarToast.makeText(carContext, failure.message ?: "Galaxy could not save the change", CarToast.LENGTH_LONG).show()
                }
                refresh()
            }
        }
    }

    private fun refresh(showProgress: Boolean = false) {
        if (page == "quick") {
            loadQuick()
            return
        }
        if (loading) return
        loading = true
        if (showProgress) invalidate()
        val request = ++generation
        val before = if (page == "home") visibleHomeReadings() else ""
        worker.execute {
            val result = runCatching {
                api.get(if (page == "home" || page == "monitor") "/api/system/monitor" else "/api/settings/pages/" +
                    URLEncoder.encode(if (page == "sections" || page.startsWith("section:")) "hub" else page, "UTF-8"))
            }
            main.post {
                if (request != generation) return@post
                loading = false
                result.onSuccess { snapshot = it; error = null }
                    .onFailure {
                        snapshot = null
                        error = it.message ?: "Galaxy is unavailable"
                        model = null
                        driving = null
                        navigation = null
                        navigationError = null
                    }
                if (result.isSuccess && page == "home" && activeTab == "toggles") loadNavigation()
                if (showProgress || page != "home" || activeTab == "toggles" || before != visibleHomeReadings()) invalidate()
                if (result.isSuccess && (page == "home" || page == "monitor")) worker.execute {
                    val modelResult = runCatching { api.get("/api/models/status") }
                    main.post {
                        if (request != generation) return@post
                        model = modelResult.getOrNull()
                        if (page == "monitor" || activeTab == "monitor") invalidate()
                    }
                    if (page == "home") {
                        val drives = runCatching {
                            api.get("/api/drives/stats?timezone=" + URLEncoder.encode(java.util.TimeZone.getDefault().id, "UTF-8"))
                        }
                        main.post {
                            if (request != generation) return@post
                            driving = drives.getOrNull()
                            drivingError = drives.exceptionOrNull()?.message
                            if (activeTab == "home") invalidate()
                        }
                    }
                }
            }
        }
    }

}

internal fun carSwitchAllowed(choices: List<String>, available: Boolean, action: Boolean, value: String): Boolean =
    available && action && value in setOf("On", "Off") && choices.size == 2 && choices.toSet() == setOf("On", "Off")

private class GalaxyCarConfirmationScreen(
    context: CarContext,
    private val api: CarGalaxyApi,
    private val page: String,
    private val view: String,
    private val row: Int,
    private val label: String,
    private val selection: String,
    private val onSaved: () -> Unit
) : Screen(context) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var intent: String? = null
    private var question = "Checking this change with Galaxy…"
    private var failure: String? = null
    private var saving = false
    private var active = true

    init {
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                active = false
                worker.shutdownNow()
            }
        })
        loadPreview()
    }

    override fun onGetTemplate(): Template {
        val builder = MessageTemplate.Builder(failure ?: if (saving) "Saving…" else question)
            .setTitle(label).setHeaderAction(Action.BACK)
        if (failure != null) {
            builder.addAction(Action.Builder().setTitle("Retry").setOnClickListener { loadPreview() }.build())
        } else if (intent != null && !saving) {
            builder.addAction(Action.Builder().setTitle("Cancel").setOnClickListener { screenManager.pop() }.build())
            builder.addAction(Action.Builder().setTitle("Save").setOnClickListener { save() }.build())
        }
        return builder.build()
    }

    private fun loadPreview() {
        if (saving) return
        intent = null
        failure = null
        question = "Checking this change with Galaxy…"
        worker.execute {
            val result = runCatching { api.preview(view, row, selection) }
            main.post {
                if (!active) return@post
                result.onSuccess {
                    intent = it.getString("intent")
                    question = it.optString("question", "Save this preference?")
                }.onFailure { failure = it.message ?: "Galaxy could not check this change." }
                invalidate()
            }
        }
    }

    private fun save() {
        val pending = intent ?: return
        if (saving) return
        saving = true
        invalidate()
        worker.execute {
            val result = runCatching { api.confirm(pending, page) }
            main.post {
                if (!active) return@post
                saving = false
                result.onSuccess {
                    onSaved()
                    screenManager.pop()
                }.onFailure {
                    failure = it.message ?: "Galaxy could not save this change."
                    intent = null
                    invalidate()
                }
            }
        }
    }
}

internal class CarGalaxyApi(private val context: Context) {
    companion object {
        const val PARKED_ONLY = "Settings change how openpilot drives. Change them when parked."
        fun isNavigationPath(path: String) = path.startsWith("/api/navigation/") || path == "/api/drive/scene"
    }
    val isTestMode: Boolean get() = ReviewMode.isActive(context)
    /** Android Auto's test drive (NF-7): navigation and the scene come from the simulated drive. */
    @Volatile var simulate: Boolean = false
    val hasCompanionConnection: Boolean get() = bridge.isConnected
    private val bridge = GalaxyBridgeClient(context)
    private val demo by lazy { CarReviewDemo(context) }
    @Volatile var lastTransport: String = "Not connected yet"
        private set
    fun get(path: String) = request(path, null)
    fun post(path: String, payload: JSONObject) = request(path, payload)
    fun preview(view: String, row: Int, selection: String): JSONObject {
        requireParked()
        return post("/api/settings/preview", JSONObject().put("view", view).put("row", row).put("value", selection))
    }

    fun confirm(intent: String, page: String) {
        requireParked()
        check(post("/api/settings/confirm", JSONObject().put("intent", intent).put("confirmed", true).put("page", page))
            .optBoolean("saved")) { "Galaxy did not confirm the change." }
    }

    fun get(path: String, timeoutSeconds: Long) = request(path, null, timeoutSeconds)

    /** Settings change how openpilot drives, so they change only with the car in Park or switched off; unknown counts as driving. */
    private fun requireParked() {
        val scene = request("/api/drive/scene", null, 10)
        check(!scene.optBoolean("live") || scene.optString("gear") == "park") { PARKED_ONLY }
    }

    /** Demo answers are serialized by CarReviewDemo; the bridge client is safe to call from several workers. */
    private fun request(path: String, payload: JSONObject?, timeoutSeconds: Long = 100): JSONObject {
        val navigation = isNavigationPath(path)
        if (ReviewMode.isActive(context) || (simulate && navigation)) {
            lastTransport = if (simulate && !ReviewMode.isActive(context)) "Test drive" else "Offline demo"
            return demo.request(path, payload)
        }
        return bridge.request(path, payload, if (navigation) GalaxyBridgeClient.NAVIGATION_VERSION else 1, timeoutSeconds)
            .also { lastTransport = bridge.lastTransport }
    }

    fun close() = bridge.close()
}
