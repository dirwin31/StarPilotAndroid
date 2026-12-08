package com.starpilot.galaxy

import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import org.json.JSONObject

/**
 * Recent app events, kept in memory and, once [attach]ed, in two rotating files in the app's no-backup storage so they
 * survive the app being closed or killed. Nothing leaves the phone unless the user sends a report. Bounded at the source
 * so a report stays well under the relay's upload limit. Holds no tokens; callers must not record secrets.
 */
object DiagnosticLog {
    const val MAX_EVENTS = 2000
    const val MAX_EVENT_CHARS = 500
    /** Each log file rotates at this size, so at most twice this is kept on the phone. */
    const val FILE_BYTES = 512 * 1024
    /** The most log a report carries; the newest lines win. */
    const val REPORT_LOG_BYTES = 256 * 1024
    private val events = ArrayDeque<String>()
    private var last = ""
    private var repeats = 0
    private var repeatAt: Instant? = null
    private var directory: File? = null
    private var output: FileOutputStream? = null
    private var outputBytes = 0L
    @Volatile var activeConnection = "Not connected"
    @Volatile var lastFailure = "None recorded"
    @Volatile var connectionStatus = "Not connected"
    @Volatile var musicStatus = "No music setup attempted this session"
    @Volatile var bluetoothPhase = "No Bluetooth attempt this session"
    private val routes = linkedMapOf<String, String>()
    private var connectionEpoch = 0
    private var software = emptyMap<String, String>()
    private var softwareEpoch = -1

    @Synchronized fun beginConnection(): Int {
        activeConnection = "Not connected"
        connectionStatus = "Selecting connection"
        return ++connectionEpoch
    }
    @Synchronized fun epoch(): Int = connectionEpoch
    @Synchronized fun routeStatus(route: String, state: String, detail: String) {
        routes[route] = "$state: ${redact(detail).take(200)}"
        if (state == "TRYING" || state == "FAILED" && activeConnection == "Not connected")
            connectionStatus = "$route $state: ${redact(detail).take(200)}"
        record("$route $state: $detail")
        if (state == "FAILED") lastFailure = redact("$route: $detail").take(MAX_EVENT_CHARS)
    }

    /** Keep only documented software identity fields, never the full device response. */
    @Synchronized fun observeSoftware(status: JSONObject, source: String, epoch: Int, now: Instant = Instant.now()) {
        if (epoch != connectionEpoch || status.optInt("schemaVersion") != 1) return
        val installed = status.optJSONObject("installed") ?: return
        fun field(name: String): String? = (installed.opt(name) as? String)?.trim()
            ?.takeIf { it.length in 1..128 && it.matches(Regex("[A-Za-z0-9._+() /-]+")) }
        val version = field("displayVersion") ?: field("version") ?: "Unknown"
        val branch = field("branch") ?: "Unknown"
        val commit = (installed.opt("commit") as? String)?.takeIf { it.matches(Regex("[a-fA-F0-9]{7,40}")) } ?: "Unknown"
        if (version == "Unknown" && branch == "Unknown" && commit == "Unknown") return
        software = linkedMapOf("Comma version" to version, "Comma branch" to branch, "Comma commit" to commit,
            "Comma software observed (UTC)" to now.toString(), "Comma software source" to source)
        softwareEpoch = epoch
        record("Comma software identity received successfully ($source)", now)
    }

    /** Defence in depth: callers log connection outcomes, never request bodies or credentials. */
    fun redact(value: String, redactAddresses: Boolean = true): String = value
        .replace(Regex("(?i)\\bBearer\\s+\\S+"), "Bearer [redacted]")
        .replace(Regex("(?i)([\\\"]?(?:access_token|refresh_token|password|token|secret|cookie|authorization|app[_ -]?key)[\\\"]?\\s*[:=]\\s*)[\\\"]?[^\\s,;\\\"}]+"), "$1[redacted]")
        .replace(Regex("(?i)\\b(?:https?|starpilot-remote|starpilot-discord)://\\S+"), "[URL redacted]")
        .let { if (redactAddresses) it.replace(Regex("\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\b"), "[IP redacted]") else it }
        .replace(Regex("(?i)\\b[0-9a-f]{2}(?::[0-9a-f]{2}){5}\\b"), "[address redacted]")
        .replace(Regex("\\b[A-Za-z0-9_-]{43,}\\b"), "[credential redacted]")

    /** Keep events on disk from now on. Safe to call more than once. */
    @Synchronized fun attach(dir: File) {
        if (directory == dir) return
        runCatching { dir.mkdirs() }
        directory = dir
        output?.let { runCatching { it.close() } }; output = null
    }

    /** Tests only: stop writing to disk. */
    @Synchronized internal fun detach() { runCatching { output?.close() }; output = null; directory = null }

    private fun append(line: String) {
        events.addLast(line)
        while (events.size > MAX_EVENTS) events.removeFirst()
        val dir = directory ?: return
        runCatching {
            val current = File(dir, "current.log")
            val stream = output ?: FileOutputStream(current, true).also { output = it; outputBytes = current.length() }
            val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
            stream.write(bytes); outputBytes += bytes.size
            if (outputBytes > FILE_BYTES) {
                runCatching { stream.close() }; output = null; outputBytes = 0
                current.renameTo(File(dir, "previous.log"))
            }
        }.onFailure { runCatching { output?.close() }; output = null }
    }

    /** A flapping link shows as one line and a count, rather than one silent line. */
    private fun flushRepeats() {
        if (repeats > 0) append("$repeatAt (previous event repeated $repeats more time" + (if (repeats == 1) ")" else "s)"))
        repeats = 0; repeatAt = null
    }

    /** The newest persisted lines, oldest first, at most [budget] characters; null when nothing is kept on disk. */
    private fun persisted(budget: Int): List<String>? {
        val dir = directory ?: return null
        val text = listOf("previous.log", "current.log").joinToString("") { name ->
            runCatching { File(dir, name).takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
        }
        if (text.isEmpty()) return null
        val tail = if (text.length <= budget) text else text.substring(text.length - budget).substringAfter('\n')
        return tail.split('\n').filter { it.isNotBlank() }
    }

    @Synchronized fun record(message: String, now: Instant = Instant.now()) {
        val clean = redact(message).replace(Regex("[\\r\\n\\u0000-\\u001f]+"), " ").trim().take(MAX_EVENT_CHARS)
        if (clean.isEmpty()) return
        if (clean == last) { repeats++; repeatAt = now; return }
        flushRepeats()
        last = clean
        append("$now $clean")
    }

    @Synchronized fun clear() {
        events.clear(); last = ""; repeats = 0; repeatAt = null; routes.clear(); software = emptyMap(); softwareEpoch = -1
        directory?.let { dir -> runCatching { output?.close() }; output = null; outputBytes = 0
            listOf("previous.log", "current.log").forEach { runCatching { File(dir, it).delete() } } }
        activeConnection = "Not connected"; connectionStatus = "Not connected"; lastFailure = "None recorded"
        musicStatus = "No music setup attempted this session"
        bluetoothPhase = "No Bluetooth attempt this session"
        connectionEpoch++
    }

    fun failure(message: String) {
        lastFailure = redact(message).take(MAX_EVENT_CHARS)
        record("Failure: $lastFailure")
    }

    /** Capture once for submission. The submitted report and every retry retain this exact snapshot. */
    @Synchronized fun snapshot(header: Map<String, String>, now: Instant = Instant.now()): String {
        val lines = mutableListOf("StarPilot Android report submission", "Captured (UTC): $now")
        val metadata = linkedMapOf("Comma version" to "Unknown", "Comma branch" to "Unknown", "Comma commit" to "Unknown")
        metadata.putAll(header)
        metadata.putAll(software)
        metadata["Comma software freshness"] = when {
            software.isEmpty() -> "Not available in this app session"
            softwareEpoch == connectionEpoch -> "Observed during this connection attempt; see observation time"
            else -> "Last observed on an earlier connection; may be a different comma"
        }
        metadata.forEach { (key, value) -> lines.add("$key: ${redact(value, key !in setOf("App", "App version", "Android build", "Comma version", "Comma branch")).replace(Regex("[\\r\\n]+"), " ").take(200)}") }
        lines.add("Route results this session:")
        routes.forEach { (route, result) -> lines.add("$route: $result") }
        lines.add("Capture policy: saved snapshot; retries preserve this snapshot.")
        flushRepeats()
        val kept = persisted(REPORT_LOG_BYTES)
        lines.add(if (kept != null) "Log source: saved on this phone across app restarts (newest " + REPORT_LOG_BYTES / 1024 + " KB)" else "Log source: this app session only")
        lines.add("Recent events:")
        lines.addAll(kept ?: events)
        return lines.joinToString("\n")
    }
}
