package com.starpilot.auto.nav

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Distance
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.testing.TestCarContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.starpilot.auto.CarGalaxyApi
import com.starpilot.auto.GalaxyCarScreen
import com.starpilot.auto.ReviewMode
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale

/**
 * Renders every car screen to build/screenshots from the real templates the app builds, in Test Mode.
 * Android Auto's own chrome (rail, cards, buttons) is drawn here as a close approximation of the host.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class CarScreenshotTest {
    private companion object {
        const val W = 1280
        const val H = 720
        const val RAIL = 88
        const val CARD = 0xF2202124.toInt()
        const val CARD_DARK = 0xFF17181A.toInt()
        const val TEXT = Color.WHITE
        const val SUBTLE = 0xFFB3B6BC.toInt()
        const val ACCENT = 0xFF8AB4F8.toInt()
        const val GREEN = 0xFF81C995.toInt()
        const val CLOCK_MINUTES = 9 * 60 + 41
    }

    private lateinit var context: TestCarContext
    private lateinit var controller: NavController
    private val out = File("build/screenshots").apply { mkdirs() }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override fun getLifecycle(): Lifecycle = registry
    }

    @Before fun setUp() {
        ReviewMode.setActive(RuntimeEnvironment.getApplication(), true)
        context = TestCarContext.createCarContext(RuntimeEnvironment.getApplication())
        CarContext::class.java.getDeclaredField("mCarAppApiLevel").apply { isAccessible = true }.setInt(context, 7)
        controller = NavController(context, Owner().registry)
    }

    // ---------------------------------------------------------------- the simulated drive

    private var now = 0L
    private val demo = DemoDrive { now }

    private fun drive(guiding: Boolean): Pair<NavStatus, DriveScene> {
        var status = demo.request("/api/navigation/status", null)
        if (guiding) {
            val start = NavStatus.parse(status, now)
            val place = NavPlace("Ferry Building", MapMath.move(start.location!!.point, 60.0, 900.0), "1 Ferry Building")
            demo.request("/api/navigation/action", JSONObject().put("action", "select").put("revision", start.revision)
                .put("destination", place.toJson()))
            // Drive on until the next turn is close enough to show its lanes.
            for (second in 0 until 240) {
                now += 1_000
                status = demo.request("/api/navigation/status", null)
                val distance = status.optJSONObject("instruction")?.optDouble("distanceMeters") ?: 1e9
                if (distance in 90.0..260.0) break
            }
        } else now += 6_000
        controller.applyStatus(status)
        val scene = DriveScene.parse(demo.request("/api/drive/scene", null), now)
        controller.scene = scene
        return NavStatus.parse(status, now) to scene
    }

    private fun map(status: NavStatus, scene: DriveScene, dark: Boolean, metersAhead: Float, visible: Rect): Bitmap {
        val bitmap = Bitmap.createBitmap(W - RAIL, H, Bitmap.Config.ARGB_8888)
        val ego = status.location!!.point
        val roadsJson = demo.request(String.format(Locale.US,
            "/api/drive/roads?latitude=%.6f&longitude=%.6f&radius=800", ego.lat, ego.lon), null)
        val roads = RoadLine.parse(roadsJson)
        val route = (controller.status?.route ?: status.route).orEmpty()
        BirdsEyeRenderer().draw(Canvas(bitmap), bitmap.width, bitmap.height, MapFrame(
            ego = ego, bearing = status.location!!.bearing ?: 0.0, route = route, routeStart = controller.routeStart(ego),
            destination = status.destination?.point, scene = scene, metric = false, dark = dark, metersAhead = metersAhead,
            panX = 0f, panY = 0f, visible = visible, stable = visible, showHud = true, roads = roads,
            controls = RoadControl.parse(roadsJson)))
        return bitmap
    }

    // ---------------------------------------------------------------- host chrome

    private fun paint(color: Int, size: Float = 20f, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = size
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    private fun wrap(text: String, p: Paint, width: Float, maxLines: Int): List<String> {
        val lines = mutableListOf<String>()
        var line = ""
        for (word in text.split(' ')) {
            val next = if (line.isEmpty()) word else "$line $word"
            if (p.measureText(next) <= width) { line = next; continue }
            if (line.isNotEmpty()) lines += line
            line = word
            if (lines.size == maxLines) break
        }
        if (lines.size < maxLines && line.isNotEmpty()) lines += line
        if (lines.size == maxLines && lines.joinToString(" ").length < text.length) {
            var last = lines.last()
            while (last.isNotEmpty() && p.measureText("$last…") > width) last = last.dropLast(1)
            lines[lines.size - 1] = "$last…"
        }
        return lines
    }

    private fun icon(canvas: Canvas, icon: CarIcon?, rect: Rect, tint: Int? = TEXT) {
        val drawable = icon?.icon?.loadDrawable(context) ?: return
        drawable.bounds = rect
        if (tint != null && icon.icon?.type != android.graphics.drawable.Icon.TYPE_BITMAP) drawable.setTint(tint)
        drawable.draw(canvas)
    }

    private fun glyph(canvas: Canvas, type: Int, cx: Float, cy: Float, size: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TEXT; style = Paint.Style.STROKE; strokeWidth = size * 0.11f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        val s = size / 2
        when (type) {
            Action.TYPE_PAN -> {
                canvas.drawLine(cx - s, cy, cx + s, cy, p); canvas.drawLine(cx, cy - s, cx, cy + s, p)
                for ((dx, dy) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val tx = cx + dx * s; val ty = cy + dy * s
                    canvas.drawLine(tx, ty, tx - dx * s * 0.35f - dy * s * 0.3f, ty - dy * s * 0.35f - dx * s * 0.3f, p)
                    canvas.drawLine(tx, ty, tx - dx * s * 0.35f + dy * s * 0.3f, ty - dy * s * 0.35f + dx * s * 0.3f, p)
                }
            }
            Action.TYPE_BACK -> {
                canvas.drawLine(cx - s, cy, cx + s, cy, p)
                canvas.drawLine(cx - s, cy, cx - s * 0.3f, cy - s * 0.7f, p)
                canvas.drawLine(cx - s, cy, cx - s * 0.3f, cy + s * 0.7f, p)
            }
        }
    }

    private fun rail(canvas: Canvas) {
        canvas.drawRect(0f, 0f, RAIL.toFloat(), H.toFloat(), fill(0xFF000000.toInt()))
        val clock = paint(TEXT, 22f, true).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText("9:41", RAIL / 2f, 44f, clock)
        val colors = listOf(ACCENT, 0xFF3C4043.toInt(), 0xFF3C4043.toInt())
        colors.forEachIndexed { i, c ->
            canvas.drawCircle(RAIL / 2f, 120f + i * 76, 26f, fill(c))
        }
        canvas.drawCircle(RAIL / 2f, 120f, 10f, fill(0xFF202124.toInt()))
        canvas.drawCircle(RAIL / 2f, H - 56f, 26f, fill(0xFF3C4043.toInt()))
        val mic = fill(TEXT)
        canvas.drawRoundRect(RectF(RAIL / 2f - 6, H - 70f, RAIL / 2f + 6, H - 50f), 6f, 6f, mic)
    }

    private fun card(canvas: Canvas, rect: RectF, color: Int = CARD) = canvas.drawRoundRect(rect, 18f, 18f, fill(color))

    private fun distanceText(distance: Distance?): String {
        distance ?: return ""
        val unit = when (distance.displayUnit) {
            Distance.UNIT_FEET -> "ft"; Distance.UNIT_MILES, Distance.UNIT_MILES_P1 -> "mi"
            Distance.UNIT_KILOMETERS, Distance.UNIT_KILOMETERS_P1 -> "km"; Distance.UNIT_YARDS -> "yd"; else -> "m"
        }
        val value = distance.displayDistance
        val number = if (value >= 10 || value == Math.floor(value)) value.toInt().toString() else String.format(Locale.US, "%.1f", value)
        return "$number $unit"
    }

    private fun clock(minutes: Long): String {
        val m = ((minutes % 1440) + 1440) % 1440
        val h = (m / 60).toInt().let { if (it % 12 == 0) 12 else it % 12 }
        return String.format(Locale.US, "%d:%02d", h, m % 60)
    }

    private fun actionStrip(canvas: Canvas, strip: ActionStrip?, right: Float, top: Float) {
        strip ?: return
        var x = right
        for (action in strip.actions.reversed()) {
            val title = action.title?.toString()
            val label = paint(TEXT, 20f, true)
            val width = 64f + (if (title != null) label.measureText(title) + 8f else 0f)
            val rect = RectF(x - width, top, x, top + 56f)
            canvas.drawRoundRect(rect, 28f, 28f, fill(CARD))
            val iconRect = Rect((rect.left + 18).toInt(), (top + 14).toInt(), (rect.left + 46).toInt(), (top + 42).toInt())
            if (action.icon != null) icon(canvas, action.icon, iconRect) else glyph(canvas, action.type, iconRect.exactCenterX(), iconRect.exactCenterY(), 26f)
            if (title != null) canvas.drawText(title, rect.left + 54, top + 35, label)
            x -= width + 10
        }
    }

    private fun mapStrip(canvas: Canvas, strip: ActionStrip?, x: Float, bottom: Float) {
        strip ?: return
        var y = bottom
        for (action in strip.actions.reversed()) {
            canvas.drawCircle(x, y - 30, 30f, fill(CARD))
            val r = Rect((x - 14).toInt(), (y - 44).toInt(), (x + 14).toInt(), (y - 16).toInt())
            if (action.icon != null) icon(canvas, action.icon, r) else glyph(canvas, action.type, x, y - 30, 26f)
            y -= 72
        }
    }

    // ---------------------------------------------------------------- templates

    private fun navigation(template: NavigationTemplate, mapBitmap: Bitmap): Bitmap {
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawBitmap(mapBitmap, RAIL.toFloat(), 0f, null)
        rail(canvas)
        val left = RAIL + 16f
        val width = 400f
        when (val info = template.navigationInfo) {
            is RoutingInfo -> {
                val step = info.currentStep
                val lanes = step?.lanesImage
                val next = info.nextStep
                val cue = paint(TEXT, 26f, true)
                val cueLines = if (info.isLoading) listOf("Finding your route…") else wrap(step?.cue?.toString().orEmpty(), cue, width - 48, 2)
                var bottom = 16f + 110 + cueLines.size * 34 + 12
                card(canvas, RectF(left, 16f, left + width, bottom), 0xF2134E3A.toInt())
                if (!info.isLoading) {
                    icon(canvas, step?.maneuver?.icon, Rect((left + 20).toInt(), 30, (left + 104).toInt(), 114))
                    canvas.drawText(distanceText(info.currentDistance), left + 120, 88f, paint(TEXT, 44f, true))
                }
                cueLines.forEachIndexed { i, line -> canvas.drawText(line, left + 24, 150f + i * 34, cue) }
                if (lanes != null) {
                    val strip = RectF(left, bottom - 4, left + width, bottom + 64)
                    card(canvas, strip, 0xF20D3628.toInt())
                    val drawable = lanes.icon?.loadDrawable(context)
                    if (drawable != null) {
                        val h = 48f
                        val w = h * drawable.intrinsicWidth / drawable.intrinsicHeight.coerceAtLeast(1)
                        drawable.setBounds((strip.centerX() - w / 2).toInt(), (strip.top + 10).toInt(), (strip.centerX() + w / 2).toInt(), (strip.top + 10 + h).toInt())
                        drawable.draw(canvas)
                    }
                    bottom = strip.bottom
                }
                if (next != null) {
                    val row = RectF(left, bottom + 8, left + width, bottom + 60)
                    card(canvas, row)
                    canvas.drawText("Then", left + 20, row.top + 34, paint(SUBTLE, 20f))
                    icon(canvas, next.maneuver?.icon, Rect((left + 80).toInt(), (row.top + 10).toInt(), (left + 112).toInt(), (row.top + 42).toInt()))
                    canvas.drawText(wrap(next.cue?.toString().orEmpty(), paint(TEXT, 20f), width - 140, 1).firstOrNull().orEmpty(), left + 124, row.top + 34, paint(TEXT, 20f))
                }
            }
            is MessageInfo -> {
                val title = paint(TEXT, 28f, true)
                val body = paint(SUBTLE, 20f)
                val titleLines = wrap(info.title?.toString().orEmpty(), title, width - 48, 2)
                val bodyLines = wrap(info.text?.toString().orEmpty(), body, width - 48, 4)
                val bottom = 16f + 28 + titleLines.size * 36 + bodyLines.size * 28 + 24
                card(canvas, RectF(left, 16f, left + width, bottom))
                titleLines.forEachIndexed { i, line -> canvas.drawText(line, left + 24, 60f + i * 36, title) }
                bodyLines.forEachIndexed { i, line -> canvas.drawText(line, left + 24, 60f + titleLines.size * 36 + 6 + i * 28, body) }
            }
        }
        template.destinationTravelEstimate?.let { estimate ->
            val rect = RectF(left, H - 100f, left + width, H - 16f)
            card(canvas, rect)
            val minutes = (estimate.remainingTimeSeconds + 59) / 60
            canvas.drawText(clock(CLOCK_MINUTES + minutes), left + 24, rect.top + 50, paint(TEXT, 34f, true))
            canvas.drawText("arrival", left + 24 + paint(TEXT, 34f, true).measureText(clock(CLOCK_MINUTES + minutes)) + 10, rect.top + 50, paint(SUBTLE, 20f))
            val right = paint(GREEN, 24f, true).apply { textAlign = Paint.Align.RIGHT }
            canvas.drawText("$minutes min", rect.right - 24, rect.top + 36, right)
            canvas.drawText(distanceText(estimate.remainingDistance), rect.right - 24, rect.top + 66, paint(SUBTLE, 20f).apply { textAlign = Paint.Align.RIGHT })
        }
        actionStrip(canvas, template.actionStrip, W - 16f, 16f)
        mapStrip(canvas, template.mapActionStrip, W - 46f, H - 16f)
        return bitmap
    }

    private fun list(title: String, header: Action?, items: List<Any>, search: String? = null): Bitmap {
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF000000.toInt())
        rail(canvas)
        val left = RAIL + 24f
        val right = W - 24f
        if (header?.type == Action.TYPE_BACK) {
            canvas.drawCircle(left + 28, 52f, 28f, fill(0xFF202124.toInt()))
            glyph(canvas, Action.TYPE_BACK, left + 28, 52f, 24f)
        } else if (header?.type == Action.TYPE_APP_ICON) {
            canvas.drawCircle(left + 28, 52f, 24f, fill(ACCENT))
        }
        if (search != null) {
            val field = RectF(left + 72, 24f, right, 80f)
            canvas.drawRoundRect(field, 28f, 28f, fill(0xFF202124.toInt()))
            canvas.drawText(search, field.left + 28, 60f, paint(SUBTLE, 22f))
        } else canvas.drawText(title, left + 72, 62f, paint(TEXT, 30f, true))
        var y = 100f
        for (item in items.take(6)) {
            val row = item as? Row ?: continue
            val texts = row.texts.map { it.toString() }.filter { it.isNotBlank() }
            val titlePaint = paint(if (row.isEnabled) TEXT else 0xFF7F8288.toInt(), 23f, true)
            val textPaint = paint(if (row.isEnabled) SUBTLE else 0xFF6A6D72.toInt(), 18f)
            val textWidth = right - left - 48 - (if (row.toggle != null || row.isBrowsable || row.onClickDelegate != null) 90 else 0) - (if (row.image != null) 64 else 0)
            val lines = texts.flatMap { wrap(it, textPaint, textWidth, 2) }.take(2)
            val height = 52f + lines.size * 24
            card(canvas, RectF(left, y, right, y + height), 0xFF17181A.toInt())
            var textLeft = left + 24
            if (row.image != null) {
                icon(canvas, row.image, Rect((left + 20).toInt(), (y + height / 2 - 20).toInt(), (left + 60).toInt(), (y + height / 2 + 20).toInt()), ACCENT)
                textLeft += 56
            }
            canvas.drawText(wrap(row.title.toString(), titlePaint, textWidth, 1).firstOrNull().orEmpty(), textLeft, y + 36, titlePaint)
            lines.forEachIndexed { i, line -> canvas.drawText(line, textLeft, y + 62 + i * 24, textPaint) }
            val toggle = row.toggle
            if (toggle != null) {
                val cx = right - 60; val cy = y + height / 2
                val on = toggle.isChecked
                val alpha = if (toggle.isEnabled) 255 else 110
                canvas.drawRoundRect(RectF(cx - 30, cy - 16, cx + 30, cy + 16), 16f, 16f, fill(if (on) ACCENT else 0xFF5F6368.toInt()).apply { this.alpha = alpha })
                canvas.drawCircle(if (on) cx + 14 else cx - 14, cy, 12f, fill(if (on) 0xFF0B2A5C.toInt() else 0xFFE8EAED.toInt()).apply { this.alpha = alpha })
            } else if (row.isBrowsable || row.onClickDelegate != null) {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SUBTLE; style = Paint.Style.STROKE; strokeWidth = 3.5f; strokeCap = Paint.Cap.ROUND }
                val cx = right - 40; val cy = y + height / 2
                canvas.drawPath(Path().apply { moveTo(cx - 6, cy - 12); lineTo(cx + 6, cy); lineTo(cx - 6, cy + 12) }, p)
            }
            y += height + 10
        }
        return bitmap
    }

    private fun grid(title: String, header: Action?, items: List<Any>): Bitmap {
        val bitmap = list(title, header, emptyList())
        val canvas = Canvas(bitmap)
        val left = RAIL + 24f
        val cell = (W - left - 24 - 3 * 16) / 4
        items.filterIsInstance<androidx.car.app.model.GridItem>().take(8).forEachIndexed { i, item ->
            val x = left + (i % 4) * (cell + 16)
            val y = 100f + (i / 4) * 230
            card(canvas, RectF(x, y, x + cell, y + 214), CARD_DARK)
            icon(canvas, item.image, Rect((x + cell / 2 - 40).toInt(), (y + 22).toInt(), (x + cell / 2 + 40).toInt(), (y + 102).toInt()), null)
            val t = paint(TEXT, 22f, true).apply { textAlign = Paint.Align.CENTER }
            wrap(item.title?.toString().orEmpty(), t, cell - 24, 2).forEachIndexed { n, line -> canvas.drawText(line, x + cell / 2, y + 138 + n * 28, t) }
            val s = paint(SUBTLE, 18f).apply { textAlign = Paint.Align.CENTER }
            canvas.drawText(wrap(item.text?.toString().orEmpty(), s, cell - 24, 1).firstOrNull().orEmpty(), x + cell / 2, y + 196, s)
        }
        return bitmap
    }

    private fun render(screen: Screen): Bitmap = when (val template = screen.onGetTemplate()) {
        is ListTemplate -> list(template.header?.title?.toString() ?: template.title?.toString().orEmpty(),
            template.header?.startHeaderAction ?: template.headerAction, template.singleList?.items.orEmpty())
        is androidx.car.app.model.GridTemplate -> grid(template.header?.title?.toString() ?: template.title?.toString().orEmpty(),
            template.header?.startHeaderAction ?: template.headerAction, template.singleList?.items.orEmpty())
        is SearchTemplate -> list("", template.headerAction, template.itemList?.items.orEmpty(), template.searchHint ?: "Search")
        else -> error("Unexpected template " + template)
    }

    private fun settle(screen: Screen) {
        repeat(40) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        screen.onGetTemplate()
    }

    private fun save(bitmap: Bitmap, name: String) {
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // ---------------------------------------------------------------- screens

    @Test fun rendersEveryCarScreen() {
        val visible = Rect(16 + 400 + 16, 88, W - RAIL - 96, H)
        val (guiding, scene) = drive(guiding = true)
        val navScreen = NavScreen(context, controller)
        val template = navScreen.onGetTemplate() as NavigationTemplate
        assertTrue("guidance: " + (template.navigationInfo as? MessageInfo)?.title + " / " + guiding.status + " / " + guiding.instruction,
            template.navigationInfo is RoutingInfo)
        save(navigation(template, map(guiding, scene, dark = true, metersAhead = 75f, visible = visible)), "01-guidance-birds-eye")
        save(navigation(template, map(guiding, scene, dark = false, metersAhead = 700f, visible = visible)), "02-guidance-overview-day")

        save(render(SearchScreen(context, controller, null)), "04-where-to")

        val api = CarGalaxyApi(context)
        for ((page, name) in listOf("home" to "05-galaxy", "sections" to "06-galaxy-settings", "curve" to "07-settings-curve-speed",
                                    "slc" to "08-settings-speed-limit", "quick" to "09-quick-toggles", "monitor" to "10-device-health")) {
            val screen = GalaxyCarScreen(context, page, api, embedded = true)
            settle(screen)
            save(render(screen), name)
        }

        controller.clear()
        val idleStatus = demo.request("/api/navigation/status", null)
        now += 400_000
        controller.applyStatus(demo.request("/api/navigation/status", null).put("destination", JSONObject.NULL).put("instruction", JSONObject.NULL).put("status", "noDestination").put("route", org.json.JSONArray()))
        controller.scene = DriveScene.parse(demo.request("/api/drive/scene", null), now)
        val idle = NavStatus.parse(idleStatus, now)
        save(navigation(NavScreen(context, controller).onGetTemplate() as NavigationTemplate,
            map(idle.copyWithoutRoute(), controller.scene, dark = true, metersAhead = 90f, visible = visible)), "03-free-drive")
        assertTrue(File(out, "10-device-health.png").length() > 10_000)
    }

    private fun NavStatus.copyWithoutRoute(): NavStatus = NavStatus.parse(JSONObject().put("status", "noDestination")
        .put("enabled", true).put("hasKey", true).put("revision", revision)
        .put("location", JSONObject().put("latitude", location!!.point.lat).put("longitude", location!!.point.lon)
            .put("bearing", location!!.bearing ?: 0.0)), now)
}
