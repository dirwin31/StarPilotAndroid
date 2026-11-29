package com.starpilot.galaxy

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.*
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/** Galaxy-styled bottom sheet for picking which comma to open on the current route (home network or Remote). */
class CommaSwitchSheet(private val activity: Activity, route: Route, subtitle: String) {
    data class Item(val key: String, val name: String, val detail: String, val current: Boolean)

    private val dp = activity.resources.displayMetrics.density
    private fun px(value: Number) = (value.toFloat() * dp).roundToInt()
    private val dialog = Dialog(activity)
    private val list = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; clipToOutline = true
        background = GradientDrawable().apply { cornerRadius = px(18).toFloat(); setColor(Palette.SPACE); setStroke(px(1), Palette.LINE) }
    }
    private val status = text(13f, Palette.MUTED).apply { visibility = View.GONE }
    private val actions = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var pick: (Item) -> Unit = {}
    private var dismissed: () -> Unit = {}

    /** The sheet itself, without the dialog window around it. */
    internal val view: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(20), px(22), px(20), px(20))
        background = GradientDrawable().apply {
            val r = px(28).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(Palette.SURFACE); setStroke(px(1), Palette.LINE)
        }
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(activity).apply { setImageResource(route.icon); imageTintList = ColorStateList.valueOf(Palette.CYAN) }, LinearLayout.LayoutParams(px(22), px(22)))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(22f, Palette.ON, Palette.condensed).apply { text = "Switch comma" })
                addView(text(13f, Palette.MUTED).apply { text = subtitle })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = px(12) })
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_chevron_down); imageTintList = ColorStateList.valueOf(Palette.ON)
                contentDescription = "Close"; isClickable = true; isFocusable = true
                setPadding(px(12), px(12), px(12), px(12))
                background = RippleDrawable(ColorStateList.valueOf(Palette.alpha(Palette.VIOLET, 70)),
                    GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.alpha(Palette.VIOLET, 45)) }, null)
                setOnClickListener { dismiss() }
            }, LinearLayout.LayoutParams(px(44), px(44)))
        })
        addView(list, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(18) })
        addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10); marginStart = px(4) })
        addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })
        setOnApplyWindowInsetsListener { v, insets ->
            val bars = systemBarInsets(insets)
            v.setPadding(px(20) + bars.left, px(22), px(20) + bars.right, px(20) + bars.bottom)
            insets
        }
    }

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(ScrollView(activity).apply { addView(view) })
        dialog.setOnDismissListener { dismissed() }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
    }

    fun onPick(run: (Item) -> Unit) = apply { pick = run }
    fun onDismiss(run: () -> Unit) = apply { dismissed = run }

    fun items(items: List<Item>) = apply {
        list.removeAllViews()
        items.forEachIndexed { index, item ->
            if (list.childCount > 0) list.addView(View(activity).apply { setBackgroundColor(Palette.LINE) },
                LinearLayout.LayoutParams(-1, px(1)).apply { marginStart = px(16) })
            list.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = px(64); setPadding(px(16), px(10), px(12), px(10))
                isClickable = true; isFocusable = true
                if (item.current) background = GradientDrawable().apply {
                    // Round only the edges on the list's own rounded outline.
                    val r = px(18).toFloat(); val top = if (index == 0) r else 0f; val bottom = if (index == items.lastIndex) r else 0f
                    cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
                    setColor(Palette.alpha(Palette.VIOLET, 28))
                }
                foreground = RippleDrawable(ColorStateList.valueOf(Palette.alpha(Palette.VIOLET, 60)), null, GradientDrawable().apply { setColor(Color.WHITE) })
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(16f, Palette.ON, Palette.medium).apply { text = item.name; setSingleLine(); ellipsize = TextUtils.TruncateAt.END })
                    addView(text(13f, if (item.current) Palette.CYAN else Palette.MUTED).apply {
                        text = if (item.current) "Connected · ${item.detail}" else item.detail; setSingleLine(); ellipsize = TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(2) })
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ImageView(activity).apply {
                    setImageResource(R.drawable.ic_check); imageTintList = ColorStateList.valueOf(Palette.VIOLET_SOFT)
                    visibility = if (item.current) View.VISIBLE else View.INVISIBLE
                }, LinearLayout.LayoutParams(px(22), px(22)).apply { marginStart = px(12) })
                contentDescription = if (item.current) "${item.name}, connected" else "${item.name}. ${item.detail}"
                setOnClickListener { dismiss(); if (!item.current) pick(item) }
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    /** A muted line under the list, such as "Searching this network…"; null hides it. */
    fun status(value: String?) = apply { status.text = value; status.visibility = if (value == null) View.GONE else View.VISIBLE }

    fun action(title: String, keepOpen: Boolean = false, run: () -> Unit) = apply {
        actions.addView(text(15f, Palette.VIOLET_SOFT, Palette.medium).apply {
            text = title; gravity = Gravity.CENTER_VERTICAL; minHeight = px(48); setPadding(px(4), 0, px(4), 0)
            isClickable = true; isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(Palette.alpha(Palette.VIOLET, 60)), null, GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = px(12).toFloat() })
            setOnClickListener { if (!keepOpen) dismiss(); run() }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    val showing get() = dialog.isShowing
    fun show() {
        if (activity.isFinishing || activity.isDestroyed) return
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    fun dismiss() { if (dialog.isShowing) dialog.dismiss() }

    private fun text(size: Float, color: Int, face: android.graphics.Typeface? = null) = TextView(activity).apply {
        textSize = size; setTextColor(color); face?.let { typeface = it }
    }

    companion object {
        /** True when anything answers HTTP at [base], signed in or not. Blocking; call off the main thread. */
        fun answers(open: (URL) -> java.net.URLConnection, base: String): Boolean = runCatching {
            val connection = open(URL(base.trimEnd('/') + "/api/auth/session")) as HttpURLConnection
            try {
                connection.connectTimeout = 2000; connection.readTimeout = 2000
                connection.instanceFollowRedirects = false
                connection.responseCode in 100..599
            } finally { connection.disconnect() }
        }.getOrDefault(false)

        /** The name set under Galaxy → comma name, or null. Blocking; call off the main thread. */
        fun deviceName(open: (URL) -> java.net.URLConnection, base: String, cookie: String?): String? = runCatching {
            val connection = open(URL(base.trimEnd('/') + "/api/galaxy/device-name")) as HttpURLConnection
            try {
                connection.connectTimeout = 2500; connection.readTimeout = 2500
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Accept", "application/json")
                if (!cookie.isNullOrBlank()) connection.setRequestProperty("Cookie", cookie)
                if (connection.responseCode != 200) return null
                val body = connection.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(512)
                    while (true) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n); if (out.size() > 2048) return null }
                    out.toString(Charsets.UTF_8.name())
                }
                org.json.JSONObject(body).optString("name").trim().takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= 40 }
            } finally { connection.disconnect() }
        }.getOrNull()
    }
}
