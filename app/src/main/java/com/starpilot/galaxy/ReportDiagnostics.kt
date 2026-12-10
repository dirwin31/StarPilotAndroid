package com.starpilot.galaxy

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.os.Build
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Read-only status collection. Never starts pairing, changes a connection, or reads credential contents into the report. */
object ReportDiagnostics {
    /**
     * The open Galaxy page's connection, or else a Bluetooth link phone GPS, sharing or Android Auto still holds, so a
     * report made while the app shows the connect screen still reaches comma.
     */
    fun reportApi(): SentryApi? = SentryPush.api ?: BleTransport.active?.takeIf { it.linkActive }?.let { transport ->
        SentryApi("ble://starpilot", "", bridge = { path, body ->
            val reply = transport.request(JSONObject().put("method", if (body == null) "GET" else "POST").put("path", path)
                .put("headers", JSONObject().put("Content-Type", "application/json"))
                .put("body", if (body == null) "" else java.util.Base64.getEncoder().encodeToString(body.toString().toByteArray())))
            check(reply.optInt("status") == 200) { "Galaxy HTTP ${reply.optInt("status")}" }
            JSONObject(String(java.util.Base64.getDecoder().decode(reply.optString("body"))))
        })
    }

    /** Heads the comma's connection log in a report, the same capture Galaxy's Logs & help > Phone App sends. */
    const val COMMA_LOG_TITLE = "Comma connection log"
    /** The most comma log a report carries: its start (addresses, interfaces) and its newest Bluetooth bridge events. */
    const val COMMA_LOG_CHARS = 48 * 1024
    private const val COMMA_LOG_HEAD_CHARS = 8 * 1024

    /**
     * Collects comma's connection capture (network interfaces, Bonjour and Bluetooth bridge events) over the open
     * connection, so one phone report carries both sides. Run off the UI thread; never fails the report.
     */
    fun commaConnectionLog(api: SentryApi? = reportApi()): String {
        val title = "$COMMA_LOG_TITLE (from StarPilot, as sent by Galaxy Logs & help > Phone App):"
        if (api == null) return "$title not collected; the app wasn't connected to StarPilot when the report was made."
        val capture = runCatching { api.request("/api/local-access/capture", readTimeoutMs = 10_000) }.getOrElse {
            DiagnosticLog.record("Report comma connection log unavailable: ${it.javaClass.simpleName}")
            return "$title unavailable (${it.javaClass.simpleName})."
        }
        val text = runCatching { unzipLog(capture.getString("zipBase64")) }.getOrNull() ?: capture.optString("text")
        if (text.isBlank()) return "$title empty."
        return "$title\n" + trimCommaLog(text.lines().joinToString("\n") { DiagnosticLog.redact(it) })
    }

    private fun unzipLog(base64: String): String? {
        java.util.zip.ZipInputStream(java.util.Base64.getDecoder().decode(base64).inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return null
                if (entry.name != "connection-logs.txt") continue
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = zip.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= 1024 * 1024)
                    output.write(buffer, 0, count)
                }
                return output.toString(Charsets.UTF_8.name())
            }
        }
    }

    /** Keeps the capture's start and its newest lines, where the Bluetooth bridge events are. */
    internal fun trimCommaLog(text: String): String {
        if (text.length <= COMMA_LOG_CHARS) return text
        val head = text.take(COMMA_LOG_HEAD_CHARS).substringBeforeLast('\n')
        val tail = text.takeLast(COMMA_LOG_CHARS - COMMA_LOG_HEAD_CHARS).substringAfter('\n')
        return "$head\n… (${(text.length - head.length - tail.length) / 1000}k characters of the middle left out) …\n$tail"
    }

    /** Run off the UI thread before freezing a new report; retries never call this. */
    fun refreshSoftware(api: SentryApi? = reportApi()) {
        val epoch = DiagnosticLog.epoch()
        val source = DiagnosticLog.activeConnection
        if (api == null) return
        runCatching { api.request("/api/software/status?history=0") }
            .onSuccess { DiagnosticLog.observeSoftware(it, source, epoch) }
            .onFailure { DiagnosticLog.record("Report software status unavailable: ${it.javaClass.simpleName}") }
    }

    /** Enumerate the installed manifest, including flavor and library permissions. */
    internal fun permissions(context: Context): Map<String, String> {
        val manager = context.packageManager
        val requested = runCatching {
            @Suppress("DEPRECATION")
            manager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        }.getOrElse { return mapOf("App permissions" to "Unavailable") }
        val result = linkedMapOf("App permissions" to "${requested.distinct().size} requested by this installed app")
        requested.distinct().sorted().forEach { name ->
            result["Permission $name"] = runCatching {
                if (name == Manifest.permission.REQUEST_INSTALL_PACKAGES) {
                    if (manager.canRequestPackageInstalls()) "Allowed (special access)" else "Not allowed (special access)"
                } else if (context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED) "Granted" else "Not granted"
            }.getOrDefault("Unavailable")
        }
        result["App notifications allowed"] = runCatching {
            context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled().toString()
        }.getOrDefault("Unavailable")
        return result
    }

    fun capture(context: Context, reference: String, now: Instant = Instant.now()): String {
        val prefs = context.getSharedPreferences("companion", Context.MODE_PRIVATE)
        val pairing = PairingStore(context)
        fun allowed(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        fun permission(permission: String) = if (allowed(permission)) "Granted" else "Not granted"
        val connectAllowed = Build.VERSION.SDK_INT < 31 || allowed(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
        val radio = if (!connectAllowed) "Unknown (Nearby devices permission missing)" else runCatching {
            when (adapter?.state) {
                null -> "Unavailable"
                BluetoothAdapter.STATE_ON -> "On"
                BluetoothAdapter.STATE_OFF -> "Off"
                BluetoothAdapter.STATE_TURNING_ON -> "Turning on"
                BluetoothAdapter.STATE_TURNING_OFF -> "Turning off"
                else -> "Unknown"
            }
        }.getOrDefault("Unknown")
        val music = pairing.musicAddress()
        val audio = pairing.audioAddress()
        val bond = if (!connectAllowed) "Unknown (Nearby devices permission missing)" else runCatching {
            val address = (music ?: audio)?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }
            if (address == null) "No audio device known" else when (adapter?.getRemoteDevice(address)?.bondState) {
                BluetoothDevice.BOND_BONDED -> "Bonded"
                BluetoothDevice.BOND_BONDING -> "Bonding"
                BluetoothDevice.BOND_NONE -> "Not bonded"
                else -> "Unknown"
            }
        }.getOrDefault("Unknown")
        val manager = Networks.manager(context)
        val internet = runCatching { manager.allNetworks.any {
            manager.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        } }.getOrDefault(false)
        val selected = prefs.getString("transport", "auto").takeIf { it in setOf("auto", "wifi", "remote", "bluetooth") } ?: "Unknown"
        val bleOpen = BleTransport.active?.linkActive == true
        val active = if (DiagnosticLog.activeConnection == "BLUETOOTH" && !bleOpen)
            "Disconnected (last page used Bluetooth)" else DiagnosticLog.activeConnection
        return DiagnosticLog.snapshot(linkedMapOf(
            "Report reference" to reference,
            "App version" to "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.DISTRIBUTION}",
            "Phone / OS" to "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "Android build" to Build.DISPLAY,
            "Android security patch" to Build.VERSION.SECURITY_PATCH,
            "Android build date (UTC)" to if (Build.TIME > 0) Instant.ofEpochMilli(Build.TIME).toString() else "Unknown",
            "Phone local date/time" to DateTimeFormatter.ISO_ZONED_DATE_TIME.format(now.atZone(ZoneId.systemDefault())),
            "Timezone" to ZoneId.systemDefault().id,
            "Selected connection" to selected,
            "Active connection" to active,
            "Current connection status" to if (active.startsWith("Disconnected")) active else DiagnosticLog.connectionStatus,
            "Last connection error" to DiagnosticLog.lastFailure,
            "Bluetooth radio" to radio,
            "Bluetooth scan permission" to permission(if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION),
            "Bluetooth connect permission" to if (Build.VERSION.SDK_INT >= 31) permission(Manifest.permission.BLUETOOTH_CONNECT) else "Not required on this Android version",
            "BLE authenticated session" to if (bleOpen) "Open" else "Not open",
            "Last Bluetooth phase" to DiagnosticLog.bluetoothPhase,
            "Galaxy pairing" to if (pairing.load() == null) "Not paired" else if (pairing.stale()) "Expired" else "Paired",
            "Tunnel setup" to if (TunnelStore(context).load() == null) "No key saved" else if (TunnelStore(context).verified()) "Key saved and previously verified" else "Key saved; verification pending",
            "Music setup saved" to if (music != null) "Yes" else if (audio == null) "No; app pairing not completed" else if (audio.isEmpty()) "Unavailable on paired comma" else "No; music setup still needed",
            "Android audio bond" to bond,
            "Last music setup result" to DiagnosticLog.musicStatus,
            "Media playback/output" to "Not observed; a Bluetooth bond does not confirm audio output",
            "Validated internet available" to internet.toString(),
            "Cached Galaxy screens available" to (GalaxyUpdates.store(context).readyRoot != null).toString(),
            "Phone GPS sharing enabled" to PhoneGpsService.enabled(prefs).toString(),
            "Location permission" to permission(Manifest.permission.ACCESS_FINE_LOCATION),
            "Sentry alerts enabled" to prefs.getBoolean("sentryPushEnabled", false).toString(),
            "Notifications permission" to if (Build.VERSION.SDK_INT >= 33) permission(Manifest.permission.POST_NOTIFICATIONS) else "Not required on this Android version",
            "Phone internet sharing (SOCKS) enabled" to prefs.getBoolean("enabled", false).toString(),
            "Android Auto bridge" to runCatching { link.firestar.companion.GalaxyBridgeService.status(context) }.getOrDefault("Unavailable"),
        ).apply { putAll(runCatching { DiagnosticMonitor.readings(context) }.getOrDefault(emptyMap())); putAll(permissions(context)) }, now)
    }
}
