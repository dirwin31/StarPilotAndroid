package com.starpilot.galaxy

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
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Sends this phone's GPS to comma about once a second, over Bluetooth or Galaxy Wi-Fi. */
class PhoneGpsService : Service(), LocationListener {
    companion object {
        fun enabled(prefs: android.content.SharedPreferences) = prefs.getBoolean("phoneGps", false)
    }
    private val prefs by lazy { getSharedPreferences("companion", MODE_PRIVATE) }
    private val executor = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var latest: Location? = null
    @Volatile private var stopped = false
    private var sent = 0L
    private var cookie = ""
    private var cookieOrigin = ""
    private var bluetoothDelay = PhoneGps.BLUETOOTH_RETRY_MIN_MS
    private var nextBluetoothAt = 0L
    private var lanRetryAt = 0L
    private var own: BleTransport? = null
    private var status = ""
    private var via = ""
    private var loggedVia = ""
    private var sentCount = 0
    private var failedCount = 0
    private var summaryAt = 0L

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(Notifications.GPS_CHANNEL, "Phone GPS", NotificationManager.IMPORTANCE_LOW))
        val first = notification("Waiting for GPS")
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(Notifications.PHONE_GPS, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(Notifications.PHONE_GPS, first)
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) throw SecurityException("Location permission")
            getSystemService(LocationManager::class.java).requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            DiagnosticLog.record("GPS sharing started; phone GPS provider ${if (getSystemService(LocationManager::class.java).isProviderEnabled(LocationManager.GPS_PROVIDER)) "on" else "off"}")
            summaryAt = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            DiagnosticLog.failure("GPS sharing could not start: ${e.javaClass.simpleName}")
            // Android refuses location in the background after the permission is withdrawn.
            prefs.edit().putBoolean("phoneGps", false).apply(); stopped = true; stopSelf(); return
        }
        executor.scheduleWithFixedDelay({ tick() }, 1, 1, TimeUnit.SECONDS)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop" || !enabled(prefs)) {
            prefs.edit().putBoolean("phoneGps", false).apply(); stopSelf(); return START_NOT_STICKY
        }
        return START_STICKY
    }
    override fun onLocationChanged(location: Location) {
        if (latest == null) DiagnosticLog.record("GPS first fix, accuracy ${location.accuracy.toInt()} m")
        latest = location
    }
    @Deprecated("Required before Android 10") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) { DiagnosticLog.record("GPS phone location provider $provider turned on") }
    override fun onProviderDisabled(provider: String) { DiagnosticLog.failure("GPS phone location provider $provider turned off") }

    private fun tick() {
        if (stopped) return
        val location = latest ?: return update("Waiting for GPS")
        if (location.elapsedRealtimeNanos == sent) return
        try {
            sent = send()
            sentCount++
            if (via != loggedVia) { loggedVia = via; DiagnosticLog.record("GPS sending to StarPilot over $via") }
            update("Sharing GPS with StarPilot")
        } catch (e: Exception) {
            failedCount++
            if (loggedVia.isNotEmpty() || failedCount == 1) DiagnosticLog.record("GPS send failed: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(80)}")
            loggedVia = ""
            update("Waiting for StarPilot or a fresh GPS fix")
        }
        val now = SystemClock.elapsedRealtime()
        if (now - summaryAt >= 5 * 60_000L) {
            DiagnosticLog.record("GPS last 5 min: sent $sentCount, failed $failedCount, accuracy ${latest?.accuracy?.toInt() ?: -1} m, route ${loggedVia.ifEmpty { "none" }}")
            summaryAt = now; sentCount = 0; failedCount = 0
        }
    }
    // Build from the newest measurement after waiting for a connection/transport lock.
    private fun latestBody(): Pair<Long, ByteArray> {
        check(!stopped)
        val location = latest ?: error("Waiting for GPS")
        val age = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000
        val payload = PhoneGps.payload(PhoneGps.Fix(location.latitude, location.longitude, location.accuracy, location.time,
            location.altitude.takeIf { location.hasAltitude() }, location.verticalAccuracyMeters.takeIf { location.hasVerticalAccuracy() },
            location.speed.takeIf { location.hasSpeed() }, location.speedAccuracyMetersPerSecond.takeIf { location.hasSpeedAccuracy() },
            location.bearing.takeIf { location.hasBearing() }, location.bearingAccuracyDegrees.takeIf { location.hasBearingAccuracy() }), age)
            ?: error("Waiting for fresh GPS")
        return location.elapsedRealtimeNanos to JSONObject(payload).toString().toByteArray()
    }
    private fun send(): Long {
        val ble = BleTransport.active?.takeIf { it.open }
        if (ble != null) resetBluetoothBackoff() else lan()?.let { via = "local network"; return it }
        try {
            val transport = ble ?: bluetooth() ?: error("StarPilot unavailable")
            via = if (transport === own) "Bluetooth (GPS-owned link)" else "Bluetooth (shared link, opened by ${transport.purpose})"
            // request() uses the same monitor; no other request can queue between
            // dating the latest fix and starting its Bluetooth transmission.
            return synchronized(transport) {
                val (stamp, body) = latestBody()
                val response = transport.request(JSONObject().put("method", "POST").put("path", PhoneGps.PATH)
                    .put("headers", JSONObject().put("content-type", "application/json")).put("body", Base64.getEncoder().encodeToString(body)))
                require(response.getInt("status") == 200)
                stamp
            }
        } catch (error: Exception) {
            // A failed Bluetooth delivery must not block an available local link.
            lan()?.let { via = "local network"; return it }
            throw error
        }
    }
    /** Galaxy Wi-Fi or the home network comma was last found on. A failed link waits before it is tried again. */
    private fun lan(): Long? {
        val now = SystemClock.elapsedRealtime()
        if (now < lanRetryAt) return null
        val (network, origin) = Networks.commaLan(this) ?: return null
        return try { post(network, origin).also { resetBluetoothBackoff() } } catch (e: IOException) {
            DiagnosticLog.record("GPS local network send failed (${e.javaClass.simpleName}); retrying it in ${PhoneGps.LAN_RETRY_MS / 1000}s")
            lanRetryAt = now + PhoneGps.LAN_RETRY_MS; null
        }
    }
    private fun resetBluetoothBackoff() { bluetoothDelay = PhoneGps.BLUETOOTH_RETRY_MIN_MS; nextBluetoothAt = 0L }
    /** Opens Bluetooth only when no other part of the app holds or is opening the connection; failures back off up to 1 min. */
    private fun bluetooth(): BleTransport? {
        if (BleTransport.active != null || BleTransport.busy || SystemClock.elapsedRealtime() < nextBluetoothAt) return null
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null
        if (getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.isEnabled != true) return null
        val pairing = PairingStore(this)
        val key = pairing.load() ?: return null
        val address = pairing.deviceAddress() ?: return null
        DiagnosticLog.record("Phone GPS: opening Bluetooth to send location")
        val transport = BleTransport(this, key).apply { purpose = "phone GPS" }
        return try {
            transport.connect(address, PhoneGps.BLUETOOTH_CONNECT_SECONDS); own = transport; resetBluetoothBackoff(); transport
        } catch (_: Exception) {
            transport.close()
            nextBluetoothAt = SystemClock.elapsedRealtime() + bluetoothDelay
            DiagnosticLog.record("Phone GPS: Bluetooth unavailable; next try in ${bluetoothDelay / 1000}s")
            bluetoothDelay = PhoneGps.nextBluetoothRetry(bluetoothDelay)
            null
        }
    }
    private fun post(network: android.net.Network, origin: String): Long {
        if (origin != cookieOrigin) { cookie = ""; cookieOrigin = origin }
        for (attempt in 0..1) {
            if (cookie.isEmpty()) cookie = open(network, origin, "/api/auth/session").run {
                try { getHeaderField("Set-Cookie")?.substringBefore(';') ?: "" } finally { disconnect() }
            }
            val connection = open(network, origin, PhoneGps.PATH)
            try {
                connection.requestMethod = "POST"; connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val (stamp, body) = latestBody()
                connection.outputStream.use { it.write(body) }
                if (connection.responseCode == 200) return stamp
                if (connection.responseCode != 401) error("Galaxy rejected the location")
            } finally { connection.disconnect() }
            cookie = ""
        }
        error("Galaxy session unavailable")
    }
    private fun open(network: android.net.Network, origin: String, path: String) = (network.openConnection(URL(origin + path)) as HttpURLConnection).apply {
        connectTimeout = 2000; readTimeout = 2000; instanceFollowRedirects = false
        setRequestProperty("Origin", origin)
        if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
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
        executor.shutdownNow()
        getSystemService(LocationManager::class.java).removeUpdates(this)
        own?.close()
        super.onDestroy()
    }
}
