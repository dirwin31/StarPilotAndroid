package com.starpilot.auto.nav

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer

/** Draws the bird's-eye map onto the Android Auto surface and handles pan and zoom gestures. */
internal class MapSurface(private val carContext: CarContext, private val controller: NavController) : SurfaceCallback {
    companion object {
        val ZOOMS = floatArrayOf(30f, 55f, 90f, 160f, 350f, 800f, 2000f, 5000f)
    }

    private val main = Handler(Looper.getMainLooper())
    private val renderer = BirdsEyeRenderer()
    private var container: SurfaceContainer? = null
    private var visible = Rect()
    private var stable = Rect()
    private var panX = 0f
    private var panY = 0f
    /** Null while following automatically, else the driver's chosen meters ahead. */
    private var manualZoom: Float? = null
    var running = false
        set(value) {
            field = value
            main.removeCallbacks(tick)
            if (value) main.post(tick)
        }

    val following: Boolean get() = manualZoom == null && panX == 0f && panY == 0f

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            draw()
            val moving = controller.scene.live && controller.scene.speed > 0.3f || controller.api.simulate || controller.api.isTestMode
            main.postDelayed(this, if (moving) 50L else 250L)
        }
    }

    private fun autoZoom(): Float {
        val scene = controller.scene
        if (!scene.live) return if (controller.status?.destination != null) 800f else 350f
        // Look further ahead at speed, and widen out as a turn approaches so it is visible on the map.
        val ahead = (35f + scene.speed * 2.4f).coerceIn(40f, 140f)
        val turn = controller.status?.instruction?.distanceMeters?.toFloat()
        return if (turn != null && turn.isFinite() && turn in ahead..(ahead * 2.5f)) turn * 1.15f else ahead
    }

    fun zoom(steps: Int) {
        val current = manualZoom ?: autoZoom()
        val index = ZOOMS.indexOfFirst { it >= current }.let { if (it < 0) ZOOMS.lastIndex else it }
        manualZoom = ZOOMS[(index - steps).coerceIn(0, ZOOMS.lastIndex)]
        draw()
    }

    fun recenter() {
        manualZoom = null
        panX = 0f
        panY = 0f
        draw()
    }

    fun draw() {
        val target = container ?: return
        val surface = target.surface ?: return
        if (!surface.isValid) return
        val now = SystemClock.elapsedRealtime()
        val position = controller.predictedPosition(now)
        val ego = position?.first
        ego?.let { controller.maybeLoadRoads(it, now) }
        val frame = MapFrame(
            ego = ego,
            bearing = position?.second ?: 0.0,
            route = controller.route,
            routeStart = ego?.let { controller.routeStart(it) } ?: 0,
            destination = controller.status?.destination?.point,
            scene = controller.scene,
            metric = controller.status?.isMetric ?: false,
            dark = carContext.isDarkMode,
            metersAhead = manualZoom ?: autoZoom(),
            panX = panX,
            panY = panY,
            visible = visible,
            stable = stable,
            showHud = true,
            roads = controller.roads,
            controls = controller.roadControls
        )
        val canvas = try { surface.lockHardwareCanvas() } catch (_: IllegalArgumentException) { return } catch (_: IllegalStateException) { return }
        try {
            renderer.draw(canvas, target.width, target.height, frame)
        } finally {
            runCatching { surface.unlockCanvasAndPost(canvas) }
        }
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        container = surfaceContainer
        draw()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        if (container === surfaceContainer) container = null
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) { visible = Rect(visibleArea); draw() }
    override fun onStableAreaChanged(stableArea: Rect) { stable = Rect(stableArea); draw() }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        panX -= distanceX
        panY -= distanceY
        draw()
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (scaleFactor <= 0f || !scaleFactor.isFinite()) return
        // Double-tap zoom arrives as a fixed factor of 2.
        manualZoom = ((manualZoom ?: autoZoom()) / scaleFactor).coerceIn(ZOOMS.first(), ZOOMS.last())
        draw()
    }
}
