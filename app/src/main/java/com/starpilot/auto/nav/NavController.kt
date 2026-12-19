package com.starpilot.auto.nav

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.model.Alert
import androidx.car.app.model.CarText
import androidx.car.app.model.Distance
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.Destination
import androidx.car.app.navigation.model.Lane
import androidx.car.app.navigation.model.LaneDirection
import androidx.car.app.navigation.model.Maneuver
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import androidx.car.app.notification.CarAppExtender
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.starpilot.auto.CarGalaxyApi
import com.starpilot.auto.R
import org.json.JSONObject
import java.time.ZonedDateTime
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Owns everything the navigation screens show: polls StarPilot's navigation status and driving scene through
 * Galaxy, tracks the car's position, and reports guidance to Android Auto (trip metadata for the cluster,
 * navigation notifications and spoken prompts). All state is read and written on the main thread.
 */
internal class NavController(private val carContext: CarContext, lifecycle: Lifecycle) : DefaultLifecycleObserver {
    companion object {
        private const val CHANNEL = "navigation"
        private const val NOTIFICATION_ID = 41
        private const val ALERT_ID = 7
        private const val PREFS = "navigation"
        private val ALERT_STATUSES = setOf("userPrompt", "critical")
    }

    val api = CarGalaxyApi(carContext)
    private val main = Handler(Looper.getMainLooper())
    private val statusWorker = Executors.newSingleThreadExecutor()
    private val sceneWorker = Executors.newSingleThreadExecutor()
    private val actionWorker = Executors.newSingleThreadExecutor()
    private val roadsWorker = Executors.newSingleThreadExecutor()
    private val prefs = carContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val navigationManager = carContext.getCarService(NavigationManager::class.java)

    var status: NavStatus? = null
        private set
    var route: List<GeoPoint> = emptyList()
        private set
    var scene: DriveScene = DriveScene.OFFLINE
        internal set
    var error: String? = null
        internal set
    /** Android Auto asked us to stop because another app started navigating (NF-5). */
    var hostStopped = false
        private set
    var muted = prefs.getBoolean("muted", false)
        private set
    /** Stored road lines around the car (vector basemap); empty when the device has none. */
    var roads: List<RoadLine> = emptyList()
        private set
    private var roadsOrigin: GeoPoint? = null
    private var roadsAt = 0L
    private var roadsBusy = false
    private var roadsBlockedUntil = 0L
    private var navigating = false
    private var started = false
    private var destroyed = false
    private var statusBusy = false
    private var sceneBusy = false
    private var sceneFailures = 0
    private var routeKey: String? = null
    private var routeHint = 0
    private var phoneFix: Fix? = null
    private var phoneSpeed = 0f
    private var smoothedBearing: Double? = null
    private var lastFrameMillis = 0L
    private var templateKey = ""
    private var notifiedKey = ""
    private var alertKey: String? = null
    private val spoken = HashSet<String>()
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var focusRequest: AudioFocusRequest? = null
    private val listeners = ArrayList<() -> Unit>()

    private val statusLoop = Runnable { pollStatus() }
    private val sceneLoop = Runnable { pollScene() }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (location.hasAccuracy() && location.accuracy > 60f) return
            phoneFix = Fix(GeoPoint(location.latitude, location.longitude),
                location.bearing.toDouble().takeIf { location.hasBearing() && location.hasSpeed() && location.speed > 1.5f },
                SystemClock.elapsedRealtime(), "Phone")
            phoneSpeed = if (location.hasSpeed()) location.speed else 0f
        }
        @Deprecated("Required on older Android versions")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    init {
        navigationManager.setNavigationManagerCallback(object : NavigationManagerCallback {
            override fun onStopNavigation() = main.post { stopForHost() }.let { }
            override fun onAutoDriveEnabled() = main.post { startTestDrive() }.let { }
        })
        lifecycle.addObserver(this)
    }

    fun addListener(listener: () -> Unit) { listeners += listener }
    private fun changed() = listeners.toList().forEach { it() }

    override fun onStart(owner: LifecycleOwner) {
        started = true
        startPhoneLocation()
        main.removeCallbacks(statusLoop); main.post(statusLoop)
        main.removeCallbacks(sceneLoop); main.post(sceneLoop)
    }

    override fun onStop(owner: LifecycleOwner) {
        // Guidance keeps running while another app is on screen; only the scene polling pauses.
        started = false
    }

    override fun onDestroy(owner: LifecycleOwner) {
        destroyed = true
        started = false
        main.removeCallbacks(statusLoop)
        main.removeCallbacks(sceneLoop)
        stopPhoneLocation()
        if (navigating) runCatching { navigationManager.navigationEnded() }
        navigating = false
        runCatching { navigationManager.clearNavigationManagerCallback() }
        cancelNotification()
        tts?.shutdown()
        tts = null
        statusWorker.shutdownNow(); sceneWorker.shutdownNow(); actionWorker.shutdownNow(); roadsWorker.shutdownNow()
        api.close()
    }

    // ---------------------------------------------------------------- polling

    private fun pollStatus() {
        if (destroyed || statusBusy) return
        statusBusy = true
        val key = routeKey
        val path = "/api/navigation/status" + (key?.let { "?routeKey=$it" } ?: "")
        statusWorker.execute {
            val result = runCatching { api.get(path, 20) }
            main.post {
                statusBusy = false
                if (destroyed) return@post
                result.onSuccess { applyStatus(it) }.onFailure { failure ->
                    error = failure.message ?: "Galaxy is unavailable"
                    refreshTemplate()
                }
                val delay = when {
                    result.isFailure -> 5_000L
                    status?.guiding == true || status?.routing == true -> 1_000L
                    else -> 3_000L
                }
                main.removeCallbacks(statusLoop)
                main.postDelayed(statusLoop, delay)
            }
        }
    }

    internal fun applyStatus(json: JSONObject) {
        val next = NavStatus.parse(json, SystemClock.elapsedRealtime())
        if (next.route != null) {
            route = next.route
            routeHint = 0
        }
        if (next.destination == null) route = emptyList()
        routeKey = if (next.route != null || route.isNotEmpty() || next.destination == null) next.routeKey else null
        val previous = status
        status = next
        error = null
        if (previous?.instruction?.text != next.instruction?.text || previous?.instruction?.type != next.instruction?.type) spoken.clear()
        if (next.destination == null) hostStopped = false
        updateGuidance()
        refreshTemplate()
    }

    private fun pollScene() {
        if (destroyed || sceneBusy) return
        if (!started) { main.postDelayed(sceneLoop, 1_000); return }
        sceneBusy = true
        sceneWorker.execute {
            val result = runCatching { api.get("/api/drive/scene", 6) }
            main.post {
                sceneBusy = false
                if (destroyed) return@post
                result.onSuccess {
                    scene = DriveScene.parse(it, SystemClock.elapsedRealtime())
                    sceneFailures = 0
                    showDriverAlert()
                }.onFailure {
                    scene = DriveScene.OFFLINE
                    sceneFailures++
                }
                val transport = api.lastTransport
                val delay = when {
                    result.isFailure -> if (sceneFailures > 3) 10_000L else 2_000L
                    !scene.live -> 2_000L
                    transport.contains("Bluetooth") -> 1_000L
                    transport.contains("Remote") -> 600L
                    else -> 200L
                }
                main.removeCallbacks(sceneLoop)
                main.postDelayed(sceneLoop, delay)
            }
        }
    }

    fun refreshNow() {
        main.removeCallbacks(statusLoop); main.post(statusLoop)
    }

    // ---------------------------------------------------------------- guidance

    private fun updateGuidance() {
        val s = status ?: return
        val active = (s.guiding || s.routing) && !hostStopped
        if (active && !navigating) {
            runCatching { navigationManager.navigationStarted() }.onSuccess { navigating = true }
        }
        if (navigating && (!active || s.destination == null)) {
            runCatching { navigationManager.navigationEnded() }
            navigating = false
            cancelNotification()
            stopSpeaking()
        }
        if (!navigating) return
        runCatching { navigationManager.updateTrip(trip(s)) }
        if (s.guiding) {
            notifyGuidance(s)
            speak(s)
        }
    }

    fun distance(meters: Double, metric: Boolean): Distance {
        val (value, unit) = Maneuvers.distance(meters, metric)
        return Distance.create(value, unit)
    }

    fun step(instruction: NavInstruction): Step {
        val maneuver = Maneuver.Builder(Maneuvers.type(instruction.type, instruction.modifier))
            .setIcon(NavIcons.maneuver(instruction.type, instruction.modifier)).build()
        val step = Step.Builder(instruction.text.ifBlank { "Continue" }).setManeuver(maneuver)
        val lanes = instruction.lanes.filter { it.directions.isNotEmpty() }
        val image = NavIcons.lanes(lanes)
        if (lanes.isNotEmpty() && image != null) {
            lanes.forEach { lane ->
                val builder = Lane.Builder()
                lane.directions.forEach { direction ->
                    val recommended = lane.active && (lane.activeDirection == null || lane.activeDirection == direction)
                    builder.addDirection(LaneDirection.create(Maneuvers.laneShape(direction), recommended))
                }
                step.addLane(builder.build())
            }
            step.setLanesImage(image)
        }
        scene.road?.let { step.setRoad(it) }
        return step.build()
    }

    fun destinationEstimate(s: NavStatus): TravelEstimate? {
        val instruction = s.instruction ?: return null
        val remaining = instruction.remainingDistanceMeters.takeIf { it.isFinite() } ?: return null
        val seconds = instruction.remainingDurationSeconds.takeIf { it.isFinite() }?.roundToInt()?.toLong() ?: return null
        return TravelEstimate.Builder(distance(remaining, s.isMetric), ZonedDateTime.now().plusSeconds(seconds))
            .setRemainingTimeSeconds(seconds.coerceAtLeast(0)).build()
    }

    private fun trip(s: NavStatus): Trip {
        val builder = Trip.Builder()
        val instruction = s.instruction
        if (!s.guiding || instruction == null) return builder.setLoading(true).build()
        val toTurn = instruction.distanceMeters.takeIf { it.isFinite() } ?: 0.0
        val speed = (if (scene.live) scene.speed else phoneSpeed).coerceAtLeast(8f)
        builder.addStep(step(instruction), TravelEstimate.Builder(distance(toTurn, s.isMetric),
            ZonedDateTime.now().plusSeconds((toTurn / speed).roundToInt().toLong()))
            .setRemainingTimeSeconds((toTurn / speed).roundToInt().toLong()).build())
        val estimate = destinationEstimate(s)
        val dest = s.destination
        if (dest != null && estimate != null) {
            builder.addDestination(Destination.Builder().setName(dest.name).apply { dest.address?.let { setAddress(it) } }.build(), estimate)
        }
        scene.road?.let { builder.setCurrentRoad(it) }
        return builder.build()
    }

    private fun ensureChannel() {
        val manager = carContext.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Turn-by-turn directions", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Upcoming turns while StarPilot is navigating"
                setSound(null, null)
            })
        }
    }

    private fun notifyGuidance(s: NavStatus) {
        val instruction = s.instruction ?: return
        val (value, unit) = Maneuvers.distance(instruction.distanceMeters, s.isMetric)
        val key = "${instruction.text}|$value|$unit"
        if (key == notifiedKey) return
        if (Build.VERSION.SDK_INT >= 33 &&
            carContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = NotificationManagerCompat.from(carContext)
        if (!manager.areNotificationsEnabled()) return
        ensureChannel()
        notifiedKey = key
        val distanceText = Maneuvers.spokenDistance(instruction.distanceMeters, s.isMetric)
        val notification = NotificationCompat.Builder(carContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_nav)
            .setContentTitle(distanceText)
            .setContentText(instruction.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .extend(CarAppExtender.Builder()
                .setContentTitle(distanceText)
                .setContentText(instruction.text)
                .setSmallIcon(R.drawable.ic_stat_nav)
                .setImportance(NotificationManager.IMPORTANCE_HIGH)
                .build())
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            notifiedKey = ""
        }
    }

    private fun cancelNotification() {
        notifiedKey = ""
        NotificationManagerCompat.from(carContext).cancel(NOTIFICATION_ID)
    }

    // ---------------------------------------------------------------- voice

    fun toggleMute() {
        muted = !muted
        prefs.edit().putBoolean("muted", muted).apply()
        if (muted) stopSpeaking()
        refreshTemplate(force = true)
    }

    private fun speak(s: NavStatus) {
        if (muted) return
        val instruction = s.instruction ?: return
        val distance = instruction.distanceMeters.takeIf { it.isFinite() } ?: return
        val speed = (if (scene.live) scene.speed else phoneSpeed).toDouble()
        val thresholds = Maneuvers.promptThresholds(speed)
        val crossed = thresholds.lastOrNull { distance <= it } ?: return
        val key = "${instruction.type}|${instruction.text}|$crossed"
        if (!spoken.add(key)) return
        // Skip the far prompt when we are already past the near one, e.g. right after a reroute.
        thresholds.filter { it > crossed }.forEach { spoken.add("${instruction.type}|${instruction.text}|$it") }
        val text = if (crossed == thresholds.last() || instruction.type == "arrive" && distance < 50) instruction.text
            else "In ${Maneuvers.spokenDistance(distance, s.isMetric)}, ${instruction.text.replaceFirstChar { it.lowercase(Locale.getDefault()) }}"
        say(text)
    }

    private fun say(text: String) {
        val engine = tts ?: TextToSpeech(carContext.applicationContext) { code ->
            main.post {
                ttsReady = code == TextToSpeech.SUCCESS
                if (ttsReady) say(text)
            }
        }.also { created ->
            tts = created
            created.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { main.post { abandonFocus() } }
                @Deprecated("Required by older Android versions")
                override fun onError(utteranceId: String?) { main.post { abandonFocus() } }
            })
            return
        }
        if (!ttsReady) return
        val audio = carContext.getSystemService(AudioManager::class.java) ?: return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        focusRequest = request
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nav-" + SystemClock.elapsedRealtime())
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        carContext.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(request)
    }

    private fun stopSpeaking() {
        tts?.stop()
        abandonFocus()
    }

    // ---------------------------------------------------------------- alerts

    /** openpilot's take-over prompts as Android Auto alerts, once each, while it is driving. */
    private fun showDriverAlert() {
        val alert = scene.alert?.takeIf { it.status in ALERT_STATUSES }
        val key = alert?.let { "${it.text1}|${it.text2}" }
        if (key == alertKey) return
        alertKey = key
        if (alert == null || carContext.carAppApiLevel < 5) return
        runCatching {
            val builder = Alert.Builder(ALERT_ID, CarText.create(alert.text1.ifBlank { alert.text2 }), 8_000)
            if (alert.text1.isNotBlank() && alert.text2.isNotBlank()) builder.setSubtitle(CarText.create(alert.text2))
            carContext.getCarService(AppManager::class.java).showAlert(builder.build())
        }
    }

    // ---------------------------------------------------------------- host callbacks

    internal fun stopForHost() {
        hostStopped = true
        if (navigating) runCatching { navigationManager.navigationEnded() }
        navigating = false
        cancelNotification()
        stopSpeaking()
        refreshTemplate(force = true)
    }

    fun resumeGuidance() {
        hostStopped = false
        updateGuidance()
        refreshTemplate(force = true)
    }

    fun startTestDrive() {
        api.simulate = true
        route = emptyList(); routeKey = null; status = null
        CarToast.makeText(carContext, "Test drive: simulated StarPilot drive", CarToast.LENGTH_LONG).show()
        actionWorker.execute {
            val result = runCatching {
                val current = NavStatus.parse(api.get("/api/navigation/status", 10), SystemClock.elapsedRealtime())
                val target = current.favorites.firstOrNull() ?: return@runCatching current
                api.post("/api/navigation/action", JSONObject().put("action", "select").put("revision", current.revision)
                    .put("destination", target.toJson()))
            }
            main.post { if (!destroyed) refreshNow() }
            result.exceptionOrNull()
        }
    }

    // ---------------------------------------------------------------- actions

    fun select(place: NavPlace, done: (String?) -> Unit) {
        hostStopped = false
        actionWorker.execute {
            val result = runCatching {
                fun attempt(): JSONObject {
                    val revision = NavStatus.parse(api.get("/api/navigation/status", 15), SystemClock.elapsedRealtime()).revision
                    return api.post("/api/navigation/action", JSONObject().put("action", "select").put("revision", revision)
                        .put("destination", place.toJson()))
                }
                try { attempt() } catch (failure: java.io.IOException) {
                    if (failure.message?.contains("changed", ignoreCase = true) == true) attempt() else throw failure
                }
            }
            main.post {
                if (destroyed) return@post
                result.onSuccess { routeKey = null; applyStatus(it) }
                done(result.exceptionOrNull()?.message?.ifBlank { null } ?: if (result.isFailure) "StarPilot could not start this route" else null)
                refreshNow()
            }
        }
    }

    fun clear() {
        val revision = status?.revision ?: return
        actionWorker.execute {
            val result = runCatching { api.post("/api/navigation/action", JSONObject().put("action", "clear").put("revision", revision)) }
            main.post {
                if (destroyed) return@post
                result.onSuccess { applyStatus(it) }.onFailure {
                    CarToast.makeText(carContext, it.message ?: "StarPilot could not end the route", CarToast.LENGTH_LONG).show()
                }
                refreshNow()
            }
        }
    }

    fun search(query: String, done: (List<NavPlace>?, String?) -> Unit) {
        actionWorker.execute {
            val result = runCatching { NavPlace.list(api.post("/api/navigation/search", JSONObject().put("query", query)).optJSONArray("results")) }
            main.post { if (!destroyed) done(result.getOrNull(), result.exceptionOrNull()?.message ?: if (result.isFailure) "Search is unavailable" else null) }
        }
    }

    // ---------------------------------------------------------------- position

    /** Once per install, ask on the phone for location and notifications if they were never granted (NF-3 needs notifications). */
    fun requestMissingPermissions() {
        if (prefs.getBoolean("askedPermissions", false)) return
        val wanted = buildList {
            add(android.Manifest.permission.ACCESS_FINE_LOCATION)
            if (android.os.Build.VERSION.SDK_INT >= 33) add(android.Manifest.permission.POST_NOTIFICATIONS)
        }.filter { carContext.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) return
        prefs.edit().putBoolean("askedPermissions", true).apply()
        CarToast.makeText(carContext, "When parked, check your phone to allow location and notifications", CarToast.LENGTH_LONG).show()
        runCatching {
            carContext.requestPermissions(wanted) { granted, _ ->
                if (granted.isNotEmpty()) { stopPhoneLocation(); if (started) startPhoneLocation() }
            }
        }
    }

    private fun startPhoneLocation() {
        val manager = carContext.getSystemService(LocationManager::class.java) ?: return
        if (carContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        try {
            if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER))
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, locationListener, Looper.getMainLooper())
        } catch (_: SecurityException) {
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun stopPhoneLocation() {
        carContext.getSystemService(LocationManager::class.java)?.removeUpdates(locationListener)
    }

    /** The car's position for this frame: freshest fix, dead-reckoned forward with the current speed. */
    fun predictedPosition(now: Long): Pair<GeoPoint, Double>? {
        val demo = api.simulate || api.isTestMode
        val phone = phoneFix?.takeIf { !demo && now - it.atMillis < 3_000 }
        val device = status?.location?.takeIf { now - it.atMillis < 5_000 }
        val fix = phone ?: device ?: phoneFix ?: status?.location ?: return null
        val target = fix.bearing ?: phoneFix?.bearing ?: smoothedBearing ?: 0.0
        val frameDt = ((now - lastFrameMillis).coerceIn(0, 500)) / 1000.0
        lastFrameMillis = now
        val previous = smoothedBearing
        smoothedBearing = if (previous == null) target else {
            val yaw = if (scene.live) -Math.toDegrees(scene.yawRate.toDouble()) * frameDt else 0.0
            MapMath.normalize(previous + yaw + MapMath.delta(previous + yaw, target) * 0.2)
        }
        val speed = (if (scene.live) scene.speed else if (phone != null) phoneSpeed else 0f).toDouble()
        val dt = ((now - fix.atMillis).coerceIn(0, 2_000)) / 1000.0
        return MapMath.move(fix.point, smoothedBearing ?: target, speed * dt) to (smoothedBearing ?: target)
    }

    /** Called each frame with the car's position; refetches road lines after moving a few hundred metres. */
    fun maybeLoadRoads(ego: GeoPoint, now: Long) {
        if (roadsBusy || destroyed || now < roadsBlockedUntil) return
        // Road lines are tens of kilobytes; over Bluetooth that would crowd out guidance, so skip them there.
        if (api.lastTransport.contains("Bluetooth")) return
        val origin = roadsOrigin
        if (origin != null && MapMath.distance(origin, ego) < 300 && now - roadsAt < 120_000) return
        roadsBusy = true
        val path = String.format(Locale.US, "/api/drive/roads?latitude=%.6f&longitude=%.6f&radius=%d", ego.lat, ego.lon, 800)
        roadsWorker.execute {
            val result = runCatching { RoadLine.parse(api.get(path, 15)) }
            main.post {
                roadsBusy = false
                if (destroyed) return@post
                roadsAt = SystemClock.elapsedRealtime()
                result.onSuccess { roads = it; roadsOrigin = ego }
                    .onFailure { roadsBlockedUntil = roadsAt + if (it.message?.contains("Update Galaxy") == true) 300_000 else 30_000 }
            }
        }
    }

    fun routeStart(ego: GeoPoint): Int {
        if (route.size < 2) return 0
        routeHint = MapMath.nearestIndex(route, ego, routeHint)
        return (routeHint - 1).coerceAtLeast(0)
    }

    // ---------------------------------------------------------------- template refresh

    private fun refreshTemplate(force: Boolean = false) {
        val s = status
        val i = s?.instruction
        val distance = i?.let { Maneuvers.distance(it.distanceMeters, s.isMetric) }
        val key = listOf(s?.status, s?.enabled, s?.hasKey, s?.destination?.name, i?.text, i?.type, i?.modifier, distance,
            i?.remainingDurationSeconds?.let { (it / 60).roundToInt() }, i?.lanes?.size, error?.take(40), hostStopped, muted,
            scene.road, api.simulate).joinToString("|")
        if (!force && key == templateKey) return
        templateKey = key
        changed()
    }
}
