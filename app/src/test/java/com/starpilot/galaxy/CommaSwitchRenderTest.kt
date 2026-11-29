package com.starpilot.galaxy

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Renders the comma switcher to PNGs for review. Runs only when the RENDER_DIR environment variable is set. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CommaSwitchRenderTest {
    private val out = System.getenv("RENDER_DIR")
    private val activity by lazy { Robolectric.buildActivity(Activity::class.java).setup().get() }

    private fun phone(route: Route, label: String, sheet: CommaSwitchSheet?): View {
        val dp = activity.resources.displayMetrics.density
        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Palette.SPACE)
            addView(ConnectScreen.webBar(activity, route, label, {}) {})
            addView(TextView(activity).apply {
                text = "Galaxy"; textSize = 28f; setTextColor(Palette.MUTED); gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        return FrameLayout(activity).apply {
            setBackgroundColor(Palette.SPACE)
            addView(page, -1, -1)
            if (sheet != null) {
                addView(View(activity).apply { setBackgroundColor(Color.argb(150, 0, 0, 0)) }, -1, -1)
                (sheet.view.parent as? ViewGroup)?.removeView(sheet.view)
                addView(sheet.view, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            }
            setPadding(0, (24 * dp).toInt(), 0, 0)
        }
    }

    private fun save(view: View, name: String) {
        val metrics = activity.resources.displayMetrics
        val w = metrics.widthPixels; val h = (891 * metrics.density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(out!!).mkdirs()
        File(out, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun render() {
        assumeTrue(out != null)
        save(phone(Route.HOME_NETWORK, "Home network · Garage comma", null), "1-bar-home-network.png")
        save(phone(Route.HOME_NETWORK, "Home network · Garage comma", CommaSwitchSheet(activity, Route.HOME_NETWORK, "On this Wi-Fi network")
            .items(listOf(CommaSwitchSheet.Item("a", "Garage comma", "192.168.1.42", true)))
            .status("Searching this network for other commas…")
            .action("Search again", keepOpen = true) {}), "2-home-network-searching.png")
        save(phone(Route.HOME_NETWORK, "Home network · Garage comma", CommaSwitchSheet(activity, Route.HOME_NETWORK, "On HomeNet-5G")
            .items(listOf(
                CommaSwitchSheet.Item("a", "Garage comma", "192.168.1.42", true),
                CommaSwitchSheet.Item("b", "Bolt", "192.168.1.57", false),
                CommaSwitchSheet.Item("c", "StarPilot", "192.168.1.80", false)))
            .action("Search again", keepOpen = true) {}), "3-home-network-switch.png")
        save(phone(Route.TUNNEL, "Remote · Garage comma", CommaSwitchSheet(activity, Route.TUNNEL, "Remote · firestar.link")
            .items(listOf(
                CommaSwitchSheet.Item("a", "Garage comma", "Galaxy ID AbCd…", true),
                CommaSwitchSheet.Item("b", "Bolt", "Galaxy ID Zz98…", false)))
            .action("Add another comma") {}), "4-remote-switch.png")
        save(phone(Route.TUNNEL, "Remote · Garage comma", CommaSwitchSheet(activity, Route.TUNNEL, "Remote · firestar.link")
            .items(listOf(CommaSwitchSheet.Item("a", "Garage comma", "Galaxy ID AbCd…", true)))
            .status("Only one comma is saved. Add another comma's remote key to switch between them.")
            .action("Add another comma") {}), "5-remote-one-saved.png")
    }
}
