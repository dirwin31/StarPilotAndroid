package com.starpilot.galaxy

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.TelephonyManager
import link.firestar.companion.GalaxyBridgeService
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Watches the app process, Bluetooth, networks, signal strength and power state, and writes what changes to
 * [DiagnosticLog]. Everything stays on the phone; it only leaves inside a report the user chooses to send.
 */
object DiagnosticMonitor {
    private const val SAMPLE_SECONDS = 20L
    private const val HEARTBEAT_MS = 5 * 60_000L
    private const val SIGNAL_STEP_DB = 6
    private const val SIGNAL_REPEAT_MS = 2 * 60_000L
    private var started = false
    @Volatile private var foreground = 0
    /** Whether any app screen is visible, for logs that need to know if Android may be holding background work back. */
    val appInForeground get() = foreground > 0
    private var lastHeartbeat = 0L
    private var lastCellLevel = -1
    private val lastSignal = HashMap<String, Pair<Int, Long>>()
    private val sampler by lazy { Executors.newSingleThreadScheduledExecutor { Thread(it, "GalaxyDiagnostics").apply { isDaemon = true } } }

    fun start(app: Application) {
        synchronized(this) { if (started) return; started = true }
        DiagnosticLog.attach(File(app.noBackupFilesDir, "diagnostics"))
        DiagnosticLog.record("APP process started: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.DISTRIBUTION}, " +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        runCatching { crashes() }
        runCatching { exits(app) }
        runCatching { lifecycle(app) }
        runCatching { receivers(app) }
        runCatching { networks(app) }
        sampler.scheduleWithFixedDelay({ runCatching { sample(app) } }, 5, SAMPLE_SECONDS, TimeUnit.SECONDS)
    }

    private fun crashes() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { describe(error).forEachIndexed { index, line -> DiagnosticLog.record(if (index == 0) "APP CRASH on thread ${thread.name}: $line" else "APP CRASH caused by $line") } }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Exception class, a short message and the top frames, one line per cause. */
    internal fun describe(error: Throwable): List<String> {
        val lines = mutableListOf<String>()
        var current: Throwable? = error
        while (current != null && lines.size < 3) {
            val frames = current.stackTrace.take(8).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            lines += "${current.javaClass.name}: ${current.message.orEmpty().take(120)} @ $frames"
            current = current.cause?.takeIf { it !== current }
        }
        return lines
    }

    /** Why Android ended this app's earlier runs (crash, ANR, low memory, swiped away, killed for battery...). */
    private fun exits(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val prefs = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
        val seen = prefs.getLong("lastExit", 0L)
        val exits = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 8)
            .filter { it.timestamp > seen }.sortedBy { it.timestamp }
        exits.forEach {
            DiagnosticLog.record("APP earlier run ended ${Instant.ofEpochMilli(it.timestamp)}: ${exitReason(it.reason)}, " +
                "importance=${it.importance}, status=${it.status}" + (it.description?.let { d -> ", " + d.take(160) } ?: ""))
        }
        exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("lastExit", it).apply() }
    }

    internal fun exitReason(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exited itself"
        ApplicationExitInfo.REASON_SIGNALED -> "killed by signal"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "not responding (ANR)"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission changed"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive resource use"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user force-stopped or cleared"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency died"
        ApplicationExitInfo.REASON_OTHER -> "other system reason"
        ApplicationExitInfo.REASON_FREEZER -> "frozen by Android"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "app disabled or changed"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "app updated"
        else -> "unknown ($reason)"
    }

    private fun lifecycle(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                DiagnosticLog.record("APP screen opened: ${activity.javaClass.simpleName}" + if (state != null) " (restored)" else "")
            }
            override fun onActivityStarted(activity: Activity) { if (foreground++ == 0) DiagnosticLog.record("APP moved to foreground") }
            override fun onActivityStopped(activity: Activity) {
                foreground = (foreground - 1).coerceAtLeast(0)
                if (foreground == 0 && !activity.isChangingConfigurations) DiagnosticLog.record("APP moved to background")
            }
            override fun onActivityDestroyed(activity: Activity) {
                if (!activity.isChangingConfigurations)
                    DiagnosticLog.record("APP screen closed: ${activity.javaClass.simpleName}" + if (activity.isFinishing) "" else " (by Android)")
            }
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        })
    }

    private fun receivers(context: Context) {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) { runCatching { onBroadcast(c, intent) } }
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) else context.registerReceiver(receiver, filter)
    }

    private fun onBroadcast(context: Context, intent: Intent) {
        val power = context.getSystemService(PowerManager::class.java)
        when (intent.action) {
            PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> return DiagnosticLog.record("POWER battery saver ${if (power.isPowerSaveMode) "on" else "off"}")
            PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> return DiagnosticLog.record("POWER Doze ${if (power.isDeviceIdleMode) "started" else "ended"}")
            BluetoothAdapter.ACTION_STATE_CHANGED -> return DiagnosticLog.record("BT phone Bluetooth ${adapterState(intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, -1))} -> " +
                adapterState(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)))
        }
        val who = which(context, device(intent)?.address)
        val message = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> "BT link up: $who"
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> "BT link down: $who"
            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> "BT bond with $who: ${bondState(intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1))} -> " +
                bondState(intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1))
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> "BT media audio with $who: ${profileState(intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1))} -> " +
                profileState(intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1))
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> "BT call audio with $who: ${profileState(intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1))} -> " +
                profileState(intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1))
            else -> return
        }
        DiagnosticLog.record(message)
    }

    private fun device(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    /** Names the device by its role only; addresses and names never enter the log. */
    private fun which(context: Context, address: String?): String {
        val value = address?.uppercase() ?: return "an unknown device"
        val pairing = PairingStore(context)
        return when (value) {
            pairing.deviceAddress()?.uppercase() -> "StarPilot (Galaxy Bluetooth)"
            pairing.musicAddress()?.uppercase(), pairing.audioAddress()?.uppercase() -> "StarPilot (audio)"
            else -> "another device"
        }
    }

    internal fun adapterState(state: Int) = when (state) {
        BluetoothAdapter.STATE_OFF -> "off"; BluetoothAdapter.STATE_TURNING_ON -> "turning on"
        BluetoothAdapter.STATE_ON -> "on"; BluetoothAdapter.STATE_TURNING_OFF -> "turning off"; else -> "unknown"
    }
    internal fun bondState(state: Int) = when (state) {
        BluetoothDevice.BOND_NONE -> "not bonded"; BluetoothDevice.BOND_BONDING -> "bonding"; BluetoothDevice.BOND_BONDED -> "bonded"; else -> "unknown"
    }
    internal fun profileState(state: Int) = when (state) {
        BluetoothProfile.STATE_DISCONNECTED -> "disconnected"; BluetoothProfile.STATE_CONNECTING -> "connecting"
        BluetoothProfile.STATE_CONNECTED -> "connected"; BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"; else -> "unknown"
    }

    private fun networks(context: Context) {
        val cm = Networks.manager(context)
        val seen = ConcurrentHashMap<Network, String>()
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { DiagnosticLog.record("NET default network available") }
            override fun onLost(network: Network) { DiagnosticLog.record("NET default network lost") }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val text = describe(caps)
                if (seen.put(network, "default $text") != "default $text") DiagnosticLog.record("NET default network: $text")
            }
        })
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        cm.registerNetworkCallback(wifi, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { DiagnosticLog.record("NET Wi-Fi joined") }
            override fun onLost(network: Network) {
                DiagnosticLog.record("NET Wi-Fi lost"); synchronized(this@DiagnosticMonitor) { lastSignal.remove("Wi-Fi") }
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val text = describe(caps)
                if (seen.put(network, "wifi $text") != "wifi $text") DiagnosticLog.record("NET Wi-Fi network: $text")
                if (Build.VERSION.SDK_INT >= 29) caps.signalStrength.takeIf { it in -126..-1 }?.let { signal("Wi-Fi", it, wifiDetail(context)) }
            }
        })
    }

    /** Transport and reachability only; bandwidth estimates change too often to log. */
    internal fun describe(caps: NetworkCapabilities): String {
        val transports = listOf(NetworkCapabilities.TRANSPORT_WIFI to "Wi-Fi", NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
            NetworkCapabilities.TRANSPORT_VPN to "VPN", NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet", NetworkCapabilities.TRANSPORT_BLUETOOTH to "Bluetooth")
            .filter { caps.hasTransport(it.first) }.joinToString("+") { it.second }.ifEmpty { "other" }
        val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return "$transports, " + when { validated -> "internet working"; internet -> "internet not verified"; else -> "no internet (local only)" } +
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) ", metered" else ""
    }

    /** Logs a reading when it moved by [SIGNAL_STEP_DB] or more, or every [SIGNAL_REPEAT_MS] while it holds. */
    fun signal(name: String, dbm: Int, detail: String = "") {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            val previous = lastSignal[name]
            if (previous != null && abs(previous.first - dbm) < SIGNAL_STEP_DB && now - previous.second < SIGNAL_REPEAT_MS) return
            lastSignal[name] = dbm to now
        }
        DiagnosticLog.record("SIGNAL $name $dbm dBm (${quality(name, dbm)})$detail")
    }

    internal fun quality(name: String, dbm: Int): String = if (name.startsWith("Bluetooth")) when {
        dbm >= -60 -> "strong"; dbm >= -75 -> "good"; dbm >= -85 -> "weak"; else -> "very weak"
    } else when {
        dbm >= -55 -> "excellent"; dbm >= -67 -> "good"; dbm >= -75 -> "fair"; dbm >= -82 -> "weak"; else -> "very weak"
    }

    @Suppress("DEPRECATION")
    private fun legacyWifiInfo(context: Context): WifiInfo? = context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo

    private fun wifiInfo(context: Context): Pair<Int, WifiInfo?>? {
        val cm = Networks.manager(context)
        val network = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true } ?: return null
        val caps = cm.getNetworkCapabilities(network)
        val info = (if (Build.VERSION.SDK_INT >= 31) caps?.transportInfo as? WifiInfo else null) ?: runCatching { legacyWifiInfo(context) }.getOrNull()
        val rssi = info?.rssi?.takeIf { it in -126..-1 }
            ?: (if (Build.VERSION.SDK_INT >= 29) caps?.signalStrength?.takeIf { it in -126..-1 } else null) ?: return null
        return rssi to info
    }

    private fun wifiDetail(context: Context): String {
        val info = runCatching { wifiInfo(context)?.second }.getOrNull() ?: return ""
        val band = when (info.frequency) { in 2400..2500 -> "2.4 GHz"; in 4900..5900 -> "5 GHz"; in 5925..7125 -> "6 GHz"; else -> null }
        return listOfNotNull(band, info.linkSpeed.takeIf { it > 0 }?.let { "link $it Mbps" }).joinToString(", ").let { if (it.isEmpty()) "" else ", $it" }
    }

    private fun cellLevel(context: Context): Int? =
        if (Build.VERSION.SDK_INT >= 28) runCatching { context.getSystemService(TelephonyManager::class.java)?.signalStrength?.level }.getOrNull() else null

    private fun sample(context: Context) {
        BleTransport.active?.takeIf { it.linkActive }?.readSignal()
        wifiInfo(context)?.let { (rssi, _) -> signal("Wi-Fi", rssi, wifiDetail(context)) }
        cellLevel(context)?.let { level ->
            if (level != lastCellLevel) { lastCellLevel = level; DiagnosticLog.record("SIGNAL cellular level $level/4") }
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastHeartbeat >= HEARTBEAT_MS) {
            lastHeartbeat = now
            val prefs = context.getSharedPreferences("companion", Context.MODE_PRIVATE)
            DiagnosticLog.record("STATE connection=${DiagnosticLog.activeConnection}; status=${DiagnosticLog.connectionStatus}; " +
                "BLE session=${if (BleTransport.active?.linkActive == true) "open" else "closed"}; phone internet=${onOff(prefs.getBoolean("enabled", false))}; " +
                "phone GPS=${onOff(PhoneGpsService.enabled(prefs))}; Sentry alerts=${onOff(prefs.getBoolean("sentryPushEnabled", false))}; " +
                "Android Auto=${runCatching { GalaxyBridgeService.status(context) }.getOrDefault("unknown")}; " +
                "transport=${prefs.getString("transport", "auto")}; " + power(context).entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
    }

    private fun onOff(value: Boolean) = if (value) "on" else "off"

    /** Background limits that explain most "it stopped working while the phone was locked" reports. */
    fun power(context: Context): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val power = context.getSystemService(PowerManager::class.java)
        result["battery saver"] = runCatching { onOff(power.isPowerSaveMode) }.getOrDefault("unknown")
        result["battery optimization"] = runCatching { if (power.isIgnoringBatteryOptimizations(context.packageName)) "exempt" else "optimized" }.getOrDefault("unknown")
        if (Build.VERSION.SDK_INT >= 28) {
            result["background restricted"] = runCatching { context.getSystemService(ActivityManager::class.java).isBackgroundRestricted.toString() }.getOrDefault("unknown")
            result["standby bucket"] = runCatching {
                when (val bucket = context.getSystemService(UsageStatsManager::class.java).appStandbyBucket) {
                    UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "active"; UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "working set"
                    UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "frequent"; UsageStatsManager.STANDBY_BUCKET_RARE -> "rare"
                    45 -> "restricted"; else -> bucket.toString()
                }
            }.getOrDefault("unknown")
        }
        return result
    }

    /** Current readings for the report header. */
    fun readings(context: Context): Map<String, String> {
        val wifi = runCatching { wifiInfo(context)?.first }.getOrNull()
        val ble = BleTransport.active?.takeIf { it.linkActive }?.lastRssi
        return linkedMapOf(
            "Wi-Fi signal" to (wifi?.let { "$it dBm (${quality("Wi-Fi", it)})" + wifiDetail(context) } ?: "No Wi-Fi"),
            "Galaxy Bluetooth signal" to (ble?.let { "$it dBm (${quality("Bluetooth", it)})" } ?: "No open Bluetooth session"),
            "Cellular signal" to (cellLevel(context)?.let { "level $it/4" } ?: "Unknown"),
        ) + power(context).mapKeys { "Power: ${it.key}" }
    }
}
