package com.starpilot.galaxy

import android.annotation.SuppressLint
import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Sends each new phone GPS fix to comma as it arrives, over Bluetooth or Galaxy Wi-Fi. */
class PhoneGpsService : Service(), LocationListener {
    companion object {
        fun enabled(prefs: android.content.SharedPreferences) = prefs.getBoolean("phoneGps", false)
        // Receivers that support it report at 2 Hz; most phones still give 1 Hz.
        const val FIX_INTERVAL_MS = 500L
        private const val NO_FIX_MS = 45_000L
        private const val RESUME_EVERY_MS = 600_000L
        private val duty = PhoneGpsDuty()
        @Volatile private var running = false
        @Volatile private var resumeAskedAt = -RESUME_EVERY_MS
        /** StarPilot may be near; the receiver turns on for a while to find out. */
        fun wake() = duty.wake(SystemClock.elapsedRealtime())
        /** Android only gives location to sharing started from the open app, so ask for one tap. */
        fun askToResume(context: android.content.Context) {
            val now = SystemClock.elapsedRealtime()
            if (now - resumeAskedAt < RESUME_EVERY_MS) return
            resumeAskedAt = now
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(Notifications.GPS_RESUME_CHANNEL, "Resume phone GPS", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(context, 2, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            runCatching {
                manager.notify(Notifications.PHONE_GPS_RESUME, Notification.Builder(context, Notifications.GPS_RESUME_CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_mylocation).setContentTitle("Phone GPS sharing is paused")
                    .setContentText("Tap to share this phone's GPS with StarPilot").setContentIntent(open).setAutoCancel(true).build())
            }
        }
        /** Maps began navigating: wake the receiver, or ask for a tap when sharing is on but not running. */
        fun navigating(context: android.content.Context) {
            if (!enabled(context.getSharedPreferences("companion", android.content.Context.MODE_PRIVATE))) return
            if (running) wake() else askToResume(context)
        }
    }
    private val prefs by lazy { getSharedPreferences("companion", MODE_PRIVATE) }
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val stream = PhoneGpsStream()
    private val tickQueued = AtomicBoolean()
    private var legacyPayload = false
    @Volatile private var stopped = false
    private var sent = 0L
    private val sender by lazy { LocalCompanionSender(this, "phone GPS") }
    private var loggedVia = ""
    private var sentCount = 0
    private var failedCount = 0
    private var summaryAt = 0L
    private var status = ""
    private var listening = false
    private var listeningSince = 0L
    @Volatile private var fixAt = 0L
    private val nearby = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) { wake() }
    }
    private val network = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) { wake() }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(Notifications.GPS_CHANNEL, "Phone GPS", NotificationManager.IMPORTANCE_LOW))
        val first = notification("Waiting for GPS")
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(Notifications.PHONE_GPS, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(Notifications.PHONE_GPS, first)
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) throw SecurityException("Location permission")
            DiagnosticLog.record("GPS sharing started; phone GPS provider ${if (getSystemService(LocationManager::class.java).isProviderEnabled(LocationManager.GPS_PROVIDER)) "on" else "off"}")
            summaryAt = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            DiagnosticLog.failure("GPS sharing could not start: ${e.javaClass.simpleName}")
            // Android refuses location in the background after the permission is withdrawn.
            prefs.edit().putBoolean("phoneGps", false).apply(); stopped = true; stopSelf(); return
        }
        running = true
        wake()
        runCatching {
            val filter = android.content.IntentFilter(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(nearby, filter, RECEIVER_EXPORTED) else registerReceiver(nearby, filter)
        }
        runCatching { Networks.manager(this).registerDefaultNetworkCallback(network) }
        // Fixes are sent as they arrive; this tick switches the receiver, retries and refreshes the status.
        executor.scheduleWithFixedDelay({ runCatching { tick() } }, 1, 1, TimeUnit.SECONDS)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop" || !enabled(prefs)) {
            stopped = true
            prefs.edit().putBoolean("phoneGps", false).apply(); stopSelf(); return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).cancel(Notifications.PHONE_GPS_RESUME)
        wake()
        return START_STICKY
    }
    /** Worker only. The receiver runs only while StarPilot is near and driving. */
    @SuppressLint("MissingPermission") // A revoked permission throws SecurityException, caught below.
    private fun listen(on: Boolean) {
        val manager = getSystemService(LocationManager::class.java)
        if (on) {
            try {
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, FIX_INTERVAL_MS, 0f, this, Looper.getMainLooper())
            } catch (_: Exception) {
                prefs.edit().putBoolean("phoneGps", false).apply(); stopped = true; stopSelf(); return
            }
            listeningSince = SystemClock.elapsedRealtime()
        } else runCatching { manager.removeUpdates(this) }
        listening = on
    }
    override fun onLocationChanged(location: Location) {
        if (stopped) return
        if (fixAt == 0L) DiagnosticLog.record("GPS first fix, accuracy ${location.accuracy.toInt()} m")
        fixAt = SystemClock.elapsedRealtime()
        val fix = PhoneGps.Fix(location.latitude, location.longitude, location.accuracy, location.time,
            location.altitude.takeIf { location.hasAltitude() }, location.verticalAccuracyMeters.takeIf { location.hasVerticalAccuracy() },
            location.speed.takeIf { location.hasSpeed() }, location.speedAccuracyMetersPerSecond.takeIf { location.hasSpeedAccuracy() },
            location.bearing.takeIf { location.hasBearing() }, location.bearingAccuracyDegrees.takeIf { location.hasBearingAccuracy() })
        if (stream.offer(fix, location.elapsedRealtimeNanos, SystemClock.elapsedRealtimeNanos()) && tickQueued.compareAndSet(false, true))
            runCatching { executor.execute { tickQueued.set(false); tick() } }.onFailure { tickQueued.set(false) }
    }
    @Deprecated("Required before Android 10") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) { DiagnosticLog.record("GPS phone location provider $provider turned on") }
    override fun onProviderDisabled(provider: String) { DiagnosticLog.failure("GPS phone location provider $provider turned off") }

    private fun tick() {
        if (stopped) return
        if (duty.checkDue(SystemClock.elapsedRealtime(), BleTransport.active?.linkActive == true || Networks.commaLan(this) != null)) checkStatus()
        val now = SystemClock.elapsedRealtime()
        val wanted = duty.wanted(now)
        if (wanted != listening) listen(wanted)
        if (stopped) return
        if (!listening) return update("Waiting for StarPilot")
        if (now - listeningSince > NO_FIX_MS && fixAt < listeningSince) {
            // A service Android restarted on its own gets no location until the app is opened again.
            askToResume(this)
            return update("Open Galaxy to resume GPS sharing")
        }
        if (stream.sequence() == 0L) return update("Waiting for GPS")
        if (stream.payload(SystemClock.elapsedRealtimeNanos()) == null) return update("Waiting for a fresh GPS fix")
        if (stream.sequence() == sent) return
        try {
            var accepted = false
            var driving = true
            var via = ""
            sent = sender.post(PhoneGps.PATH, deadlineSeconds = 5, timingProbe = !legacyPayload,
                onResponse = { route, reply -> via = route; accepted = reply.optBoolean("accepted", true); driving = reply.optBoolean("driving", true) },
                latestBody = ::latestBody)
            duty.answered(SystemClock.elapsedRealtime(), driving)
            sentCount++
            if (via != loggedVia) { loggedVia = via; if (via.isNotEmpty()) DiagnosticLog.record("GPS sending to StarPilot over $via") }
            update(if (accepted) "Sharing GPS with StarPilot" else "Waiting for StarPilot or a fresh GPS fix")
        } catch (failure: Exception) {
            if (failure is CompanionHttpException && failure.status == 400 && !legacyPayload) {
                legacyPayload = true
                return tick()
            }
            failedCount++
            if (loggedVia.isNotEmpty() || failedCount == 1) DiagnosticLog.record("GPS send failed: ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(80)}")
            loggedVia = ""
            update("Waiting for StarPilot or a fresh GPS fix")
        } finally {
            if (now - summaryAt >= 5 * 60_000L) {
                DiagnosticLog.record("GPS last 5 min: sent $sentCount, failed $failedCount, route ${loggedVia.ifEmpty { "none" }}")
                summaryAt = now; sentCount = 0; failedCount = 0
            }
        }
    }
    /** Asks comma whether a drive is on without the GPS receiver; also reconnects Bluetooth after a drop. */
    private fun checkStatus() {
        val reply = try { sender.get(PhoneGps.PATH, deadlineSeconds = 5) } catch (_: Exception) { return duty.unanswered(SystemClock.elapsedRealtime()) }
        if (stopped) return
        val now = SystemClock.elapsedRealtime()
        if (reply.has("driving")) duty.answered(now, reply.optBoolean("driving", true)) else duty.statusUnsupported(now)
    }
    private fun latestBody(serverMonoTimeNs: Long?): Pair<Long, ByteArray> {
        check(!stopped)
        val (sequence, payload) = stream.payload(SystemClock.elapsedRealtimeNanos(), !legacyPayload, serverMonoTimeNs)
            ?: error("Waiting for fresh GPS")
        return sequence to JSONObject(payload).toString().toByteArray()
    }
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, PhoneGpsService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, Notifications.GPS_CHANNEL).setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Galaxy phone GPS").setContentText(text).setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
    }
    private fun update(text: String) {
        if (stopped || text == status) return
        status = text
        getSystemService(NotificationManager::class.java).notify(Notifications.PHONE_GPS, notification(text))
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        DiagnosticLog.record("GPS sharing stopped")
        stopped = true
        running = false
        runCatching { unregisterReceiver(nearby) }
        runCatching { Networks.manager(this).unregisterNetworkCallback(network) }
        getSystemService(LocationManager::class.java).removeUpdates(this)
        runCatching { executor.execute { sender.close() } }
        executor.shutdown()
        super.onDestroy()
    }
}
