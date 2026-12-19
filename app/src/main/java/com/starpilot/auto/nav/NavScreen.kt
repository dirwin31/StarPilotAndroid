package com.starpilot.auto.nav

import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.starpilot.auto.GalaxyCarScreen
import com.starpilot.auto.R
import kotlin.math.roundToInt

/** The root car screen: StarPilot navigation over the bird's-eye map. */
internal class NavScreen(context: CarContext, private val controller: NavController) : Screen(context) {
    private val map = MapSurface(context, controller)

    init {
        context.getCarService(AppManager::class.java).setSurfaceCallback(map)
        controller.addListener { invalidate() }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                map.running = true
                controller.requestMissingPermissions()
            }
            override fun onStop(owner: LifecycleOwner) { map.running = false }
            override fun onDestroy(owner: LifecycleOwner) {
                map.running = false
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
            }
        })
    }

    private fun icon(resource: Int) = CarIcon.Builder(IconCompat.createWithResource(carContext, resource)).build()

    private fun action(resource: Int, title: String? = null, onClick: () -> Unit): Action {
        val builder = Action.Builder().setIcon(icon(resource)).setOnClickListener(onClick)
        if (title != null) builder.setTitle(title)
        return builder.build()
    }

    fun openSearch(query: String? = null) {
        screenManager.push(SearchScreen(carContext, controller, query))
    }

    override fun onGetTemplate(): Template {
        val status = controller.status
        val hasRoute = status?.destination != null
        val strip = ActionStrip.Builder()
        when {
            hasRoute && controller.hostStopped -> strip.addAction(action(R.drawable.ic_nav_resume, "Resume") { controller.resumeGuidance() })
            hasRoute -> strip.addAction(action(R.drawable.ic_nav_stop, "End") { controller.clear() })
        }
        if (status == null && controller.error != null && !controller.api.isTestMode) {
            // No StarPilot reachable (a reviewer, or the phone away from the car): offer the simulated drive directly.
            strip.addAction(action(R.drawable.ic_nav_resume, "Try demo") { controller.startTestDrive() })
        } else {
            strip.addAction(action(R.drawable.ic_nav_search, if (hasRoute) null else "Where to?") { openSearch() })
        }
        strip.addAction(action(if (controller.muted) R.drawable.ic_nav_volume_off else R.drawable.ic_nav_volume_on) { controller.toggleMute() })
        strip.addAction(action(R.drawable.ic_car_toggles, if (hasRoute) null else "Galaxy") {
            screenManager.push(GalaxyCarScreen(carContext, "home", controller.api, embedded = true))
        })
        val mapStrip = ActionStrip.Builder()
        if (carContext.carAppApiLevel >= 2) mapStrip.addAction(Action.PAN)
        mapStrip
            .addAction(action(R.drawable.ic_nav_zoom_in) { map.zoom(1) })
            .addAction(action(R.drawable.ic_nav_zoom_out) { map.zoom(-1) })
            .addAction(action(R.drawable.ic_nav_recenter) {
                map.recenter()
                CarToast.makeText(carContext, "Following your car", CarToast.LENGTH_SHORT).show()
            })
        val builder = NavigationTemplate.Builder()
            .setActionStrip(strip.build())
            .setMapActionStrip(mapStrip.build())
            .setBackgroundColor(CarColor.createCustom(0xFF1B3A6B.toInt(), 0xFF1B3A6B.toInt()))
        if (carContext.carAppApiLevel >= 2) builder.setPanModeListener { inPan -> if (!inPan) map.draw() }
        when {
            status == null -> builder.setNavigationInfo(message(
                if (controller.error == null) "Connecting to StarPilot…" else "Galaxy connection",
                controller.error?.let { it.take(160) + " · Tap Try demo for a simulated drive" }))
            hasRoute && controller.hostStopped -> builder.setNavigationInfo(message("Guidance paused",
                "Another app is giving directions. Tap Resume to switch back to StarPilot."))
            status.guiding -> {
                val instruction = status.instruction!!
                builder.setNavigationInfo(RoutingInfo.Builder()
                    .setCurrentStep(controller.step(instruction), controller.distance(instruction.distanceMeters, status.isMetric))
                    .build())
                controller.destinationEstimate(status)?.let { builder.setDestinationTravelEstimate(it) }
            }
            status.routing -> builder.setNavigationInfo(RoutingInfo.Builder().setLoading(true).build())
            status.status == "arrived" -> builder.setNavigationInfo(message("Arrived", status.destination?.name))
            !status.enabled -> builder.setNavigationInfo(message("StarPilot navigation is off", "Turn it on in Galaxy on your phone when parked."))
            !status.hasKey -> builder.setNavigationInfo(message("Add a map key", "Add a Mapbox key in Galaxy on your phone when parked."))
            status.status == "error" || status.status == "unavailable" -> builder.setNavigationInfo(message("Route unavailable", "StarPilot could not find a route. Try another destination."))
            else -> builder.setNavigationInfo(message(controller.scene.road ?: "Where to?", idleText()))
        }
        return builder.build()
    }

    private fun idleText(): String {
        val scene = controller.scene
        if (!scene.live) return if (controller.api.isTestMode) "Test Mode · simulated drive" else "Tap Where to? to start a StarPilot route"
        val metric = controller.status?.isMetric ?: false
        val factor = if (metric) 3.6f else 2.23694f
        val parts = mutableListOf<String>()
        parts += when {
            scene.latActive && scene.longActive -> "openpilot driving"
            scene.latActive -> "openpilot steering"
            scene.engaged -> "openpilot engaged"
            else -> "openpilot ready"
        }
        scene.speedLimit?.let { parts += "limit ${(it * factor).roundToInt()} ${if (metric) "km/h" else "mph"}" }
        scene.leads.firstOrNull()?.let { parts += "lead ${it.d.roundToInt()} m" }
        return parts.joinToString(" · ")
    }

    private fun message(title: String, text: String?): MessageInfo {
        val builder = MessageInfo.Builder(title)
        if (!text.isNullOrBlank()) builder.setText(text)
        return builder.build()
    }
}
