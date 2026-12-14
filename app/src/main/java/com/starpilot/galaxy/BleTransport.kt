package com.starpilot.galaxy

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** comma refused GATT access: it has no paired phones, or not this one. */
class GattDenied(status: Int) : IOException("Bluetooth access denied ($status)")
/** The link works but comma never answered the authenticated check: it no longer knows this phone's key. */
class PairingNotRecognized(message: String) : IOException(message)
private class ResponseTimeout : IOException("Bluetooth response timed out. Check the result before retrying a change.")

/** Serialized GATT operations; a failed mutation is never replayed. Call from a worker thread. */
@SuppressLint("MissingPermission")
/** [hello] ({"name", "replaces"}) is sent once with the first request so comma can label this phone and drop its old key. */
class BleTransport(context: Context, private val key: ByteArray?, private val hello: JSONObject? = null) : Closeable {
    /** Reports what the connection is doing, so a slow pairing shows where it waits. */
    @Volatile var onPhase: (String) -> Unit = {}
    /** Who opened this link (app screen, phone GPS, sharing, Android Auto), so the log tells overlapping links apart. */
    @Volatile var purpose = "app"
    /** Last link strength read from comma, in dBm. */
    @Volatile var lastRssi: Int? = null
        private set
    @Volatile private var rssiLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var openedAt = 0L
    private fun phase(message: String) {
        DiagnosticLog.bluetoothPhase = message
        DiagnosticLog.record("BLE[$purpose]: $message")
        onPhase(message)
    }
    private val context: Context = context.applicationContext
    companion object {
        /** Serializes connection creation across the phone UI and the car bridge. */
        val connectionLock = Any()
        fun uuid(part: String): UUID = UUID.fromString("bd49000$part-6dc1-4de7-a7d0-6cdb441f7650")
        // comma keeps one session per phone, so every sender shares the newest connection.
        @SuppressLint("StaticFieldLeak") @Volatile var active: BleTransport? = null
            private set
        private val connecting = java.util.concurrent.atomic.AtomicInteger()
        val busy get() = connecting.get() > 0
        /** The authenticated link another part of the app already holds, once any connection in progress has finished. */
        fun reusable(): BleTransport? = synchronized(connectionLock) { active?.takeIf { it.linkActive } }
    }
    val open get() = !closed && session.isNotEmpty()
    /** Diagnostics distinguish an authenticated session from a link Android has already disconnected. */
    val linkActive get() = open && linkConnected
    @Volatile private var linkConnected = false
    private data class Event(val kind: String, val status: Int, val data: ByteArray = byteArrayOf())
    private val events = LinkedBlockingQueue<Event>()
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var closed = false
    private var session = ""
    private var challenge = ByteArray(0)
    private var counter = 0L
    private var packetSize = 20
    private var mtuNegotiated = false
    /** Responses arrive as notifications, saving one GATT read per packet. */
    @Volatile private var notifications = false
    /** Notification packets; an empty entry means the link went down. */
    private val notified = LinkedBlockingQueue<ByteArray>()
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            linkConnected = !closed && status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED
            DiagnosticLog.record("BLE[$purpose] GATT connection state=$state status=$status expectedClose=$closed" +
                if (openedAt > 0 && state == BluetoothProfile.STATE_DISCONNECTED) " after ${(android.os.SystemClock.elapsedRealtime() - openedAt) / 1000}s open" else "")
            if (!closed && (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED))
                DiagnosticLog.failure("BLE link disconnected: state=$state GATT status=$status")
            if (state == BluetoothProfile.STATE_DISCONNECTED) notified.offer(byteArrayOf())
            events.offer(Event(if (state == BluetoothProfile.STATE_CONNECTED) "connect" else "disconnect", status))
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            DiagnosticLog.record("BLE MTU=$mtu GATT status=$status")
            events.offer(Event("mtu", status, ByteBuffer.allocate(4).putInt(mtu).array()))
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            DiagnosticLog.record("BLE service discovery GATT status=$status")
            events.offer(Event("services", status))
        }
        @Deprecated("Pre Android 13 callback") override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) events.offer(Event("read", status, c.value ?: byteArrayOf()))
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            events.offer(Event("read", status, value.copyOf()))
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { events.offer(Event("write", status)) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { events.offer(Event("descriptor", status)) }
        @Deprecated("Pre Android 13 callback") override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && c.uuid == uuid("5")) c.value?.takeIf { it.isNotEmpty() }?.let { notified.offer(it.copyOf()) }
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == uuid("5") && value.isNotEmpty()) notified.offer(value.copyOf())
        }
        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) { lastRssi = rssi; DiagnosticMonitor.signal("Bluetooth (Galaxy link)", rssi) }
            rssiLatch?.countDown()
        }
    }
    private fun await(kind: String, seconds: Long = 12): ByteArray {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val event = events.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: run {
                DiagnosticLog.failure("BLE timeout waiting for $kind (${seconds}s)")
                throw IOException("Bluetooth timed out. Reconnect before retrying; a change may already have applied.")
            }
            // Android 14+ negotiates the MTU on its own as soon as the link is up, so it can land before service discovery finishes.
            if (!closed && event.kind == "mtu" && kind != "mtu") { applyMtu(event); continue }
            // Reconnecting while the previous link is still up, Android reports the connection twice.
            if (!closed && event.kind == "connect" && kind != "connect" && event.status == BluetoothGatt.GATT_SUCCESS) continue
            // A notification subscription that answered after its wait timed out.
            if (!closed && event.kind == "descriptor" && kind != "descriptor") continue
            if (!closed && event.kind == kind && event.status in setOf(5, 8, 15)) {
                DiagnosticLog.failure("BLE $kind access denied: GATT status=${event.status}")
                throw GattDenied(event.status)
            }
            if (closed || event.kind != kind || event.status != BluetoothGatt.GATT_SUCCESS) {
                DiagnosticLog.failure("BLE[$purpose] waiting for $kind: received=${event.kind} GATT status=${event.status} closed=$closed")
                throw IOException("Bluetooth disconnected (${event.kind}, status ${event.status}). Check the result before retrying a change.")
            }
            return event.data
        }
    }
    private fun applyMtu(event: Event) {
        if (event.status != BluetoothGatt.GATT_SUCCESS) return
        packetSize = (ByteBuffer.wrap(event.data).int - 3).coerceIn(20, 512)
        mtuNegotiated = true
    }
    private fun characteristic(part: String) = gatt?.getService(uuid("1"))?.getCharacteristic(uuid(part)) ?: throw IOException("Galaxy Bluetooth service unavailable")
    private fun read(part: String): ByteArray {
        if (gatt?.readCharacteristic(characteristic(part)) != true) throw IOException("Bluetooth read unavailable")
        return await("read")
    }
    private fun write(value: ByteArray) {
        val g = gatt ?: throw IOException("Bluetooth disconnected")
        val c = characteristic("2")
        val sent = if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            else { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = value; g.writeCharacteristic(c) }
        if (!sent) throw IOException("Bluetooth write unavailable")
        await("write")
    }
    /** Subscribes to comma's response notifications; false when this bridge or phone can't, so reads are used instead. */
    private fun subscribe(): Boolean {
        val g = gatt ?: return false
        val c = g.getService(uuid("1"))?.getCharacteristic(uuid("5")) ?: return false
        if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0) return false
        val cccd = c.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) ?: return false
        if (!g.setCharacteristicNotification(c, true)) return false
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        @Suppress("DEPRECATION")
        val sent = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, enable) == BluetoothStatusCodes.SUCCESS
            else { cccd.value = enable; g.writeDescriptor(cccd) }
        if (!sent) return false
        await("descriptor")
        return true
    }
    /**
     * Returns the authenticated device address so the next connection can skip scanning. [connectSeconds] bounds the
     * direct connect to a remembered device; Android throttles it in the background, Doze and battery saver.
     */
    @Synchronized fun connect(preferredAddress: String? = null, connectSeconds: Long = 8): String {
        return synchronized(connectionLock) {
            check(!closed)
            connecting.incrementAndGet()
            try { connectOnce(preferredAddress, connectSeconds) } finally { connecting.decrementAndGet() }
        }
    }
    private fun connectOnce(preferredAddress: String?, connectSeconds: Long): String {
        DiagnosticLog.record("BLE[$purpose] connect: rememberedDevice=${preferredAddress != null}")
        val device = try { linkUp(preferredAddress, connectSeconds) } catch (e: GattDenied) {
            throw PairingNotRecognized("StarPilot has no paired phone matching this one")
        }
        try {
            // Authenticate before exposing cached controls. Do not trust the advertised device name.
            val health = JSONObject().put("method", "GET").put("path", "/_bridge/health").apply { hello?.let { put("phone", it) } }
            phase("Authenticating the saved app pairing…")
            val response = try { request(health, 20) } catch (e: ResponseTimeout) {
                throw PairingNotRecognized("StarPilot didn't recognize this phone's pairing")
            }
            if (response.getInt("status") != 200) {
                DiagnosticLog.failure("BLE authentication HTTP ${response.optInt("status")}")
                throw IOException("Galaxy Bluetooth authentication failed")
            }
            phase("App pairing authenticated")
            val pushes = runCatching {
                JSONObject(String(java.util.Base64.getDecoder().decode(response.optString("body")), Charsets.UTF_8)).optBoolean("notificationStream")
            }.getOrDefault(false)
            notifications = pushes && try { subscribe() } catch (e: IOException) {
                if (closed || !linkConnected) throw e
                DiagnosticLog.record("BLE[$purpose] notification subscription failed: ${e.javaClass.simpleName}")
                false
            }
            DiagnosticLog.record("BLE[$purpose] responses arrive by ${if (notifications) "notification" else "read stream"}; bridge offers notifications=$pushes")
            openedAt = android.os.SystemClock.elapsedRealtime()
            readSignal()
            val previous = active
            active = this
            if (previous != null && previous !== this) {
                DiagnosticLog.record("BLE[$purpose] replaces the open ${previous.purpose} link; comma keeps one session per phone")
                previous.close()
            }
            PendingShare.deliver(context)
            return device.address
        } catch (e: Exception) { close(); throw e }
    }
    /** Scans, connects and reads the session challenge; nothing is authenticated yet. */
    private fun linkUp(preferredAddress: String?, connectSeconds: Long = 8): BluetoothDevice {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw IOException("Bluetooth is unavailable")
        if (!adapter.isEnabled) throw IOException("Enable Bluetooth on your phone and StarPilot")
        val remembered = preferredAddress?.let { runCatching { adapter.getRemoteDevice(it) }.getOrNull() }
        val device = remembered ?: run {
            phase("Looking for StarPilot over Bluetooth…")
            val scanner = adapter.bluetoothLeScanner ?: throw IOException("Bluetooth scanner unavailable")
            val found = LinkedBlockingQueue<BluetoothDevice>()
            val scan = object : ScanCallback() {
                override fun onScanResult(type: Int, result: ScanResult) { found.offer(result.device) }
                override fun onScanFailed(code: Int) {
                    DiagnosticLog.failure("BLE scan failed: Android code=$code")
                    events.offer(Event("scan-failed", code))
                }
            }
            scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid("1"))).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
            try { found.poll(12, TimeUnit.SECONDS) } finally { scanner.stopScan(scan) }
                ?: throw IOException("No Galaxy Bluetooth bridge found. Enable Bluetooth and install the bridge on StarPilot.")
        }
        if (closed) throw IOException("Connection canceled")
        events.clear()
        phase("Found StarPilot. Connecting…")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        try {
            try { await("connect", if (remembered != null) connectSeconds else 12) } catch (e: IOException) {
                if (!closed && gatt != null) DiagnosticLog.record("BLE[$purpose] connect failed: ${advertising(adapter)}; ${phoneState(adapter)}")
                throw e
            }
            phase("Checking StarPilot’s Bluetooth service…")
            if (gatt?.discoverServices() != true) throw IOException("Bluetooth discovery failed")
            await("services")
            events.firstOrNull { it.kind == "mtu" }?.let { events.remove(it); applyMtu(it) }
            if (!mtuNegotiated && gatt?.requestMtu(517) == true) packetSize = (ByteBuffer.wrap(await("mtu")).int - 3).coerceIn(20, 512)
            DiagnosticLog.record("BLE negotiated payload bytes=$packetSize")
            phase("Reading StarPilot’s secure pairing challenge…")
            val info = read("4")
            require(info.size == 17 && info[0].toInt() == 1)
            challenge = info.copyOfRange(1, 17)
            session = info.drop(1).joinToString("") { "%02x".format(it.toInt() and 255) }
            return device
        } catch (e: Exception) { close(); throw e }
    }
    /** Whether comma is advertising right now, so a failed connect tells a silent comma apart from Android holding the connect back. */
    private fun advertising(adapter: BluetoothAdapter): String = runCatching {
        val scanner = adapter.bluetoothLeScanner ?: return "scan unavailable"
        val seen = LinkedBlockingQueue<Int>()
        val scan = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) { seen.offer(result.rssi) }
            override fun onScanFailed(code: Int) { seen.offer(Int.MIN_VALUE + code) }
        }
        scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid("1"))).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
        val rssi = try { seen.poll(3, TimeUnit.SECONDS) } finally { scanner.stopScan(scan) }
        when {
            rssi == null -> "comma not advertising (3s scan)"
            rssi < Int.MIN_VALUE + 1000 -> "advertising scan failed (Android code ${rssi - Int.MIN_VALUE})"
            else -> "comma advertising at $rssi dBm"
        }
    }.getOrElse { "advertising scan unavailable (${it.javaClass.simpleName})" }
    private fun phoneState(adapter: BluetoothAdapter): String {
        val power = context.getSystemService(android.os.PowerManager::class.java)
        return "app=${if (DiagnosticMonitor.appInForeground) "foreground" else "background"}, " +
            "Doze=${runCatching { if (power.isDeviceIdleMode) "on" else "off" }.getOrDefault("unknown")}, " +
            "battery saver=${runCatching { if (power.isPowerSaveMode) "on" else "off" }.getOrDefault("unknown")}, " +
            "Bluetooth=${if (adapter.isEnabled) "on" else "off"}"
    }
    /** Asks the comma whose pairing window is open for a key. Returns the session challenge and comma's reply. */
    @Synchronized fun claim(body: ByteArray): Pair<ByteArray, ByteArray> {
        check(!closed)
        connecting.incrementAndGet()
        try {
            try { linkUp(null) } catch (e: GattDenied) {
                throw IOException("StarPilot's pairing window isn't open. Open Pair phone on StarPilot first (Settings > Bluetooth > Pair phone), then try again.")
            }
            phase("Pairing: sending this phone’s request to StarPilot…")
            val frame = ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
            for (packet in BleWire.packets(frame, packetSize)) write(packet)
            phase("Pairing: waiting for StarPilot’s secure reply…")
            val assembler = BleWire.Assembler()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (System.nanoTime() < deadline) {
                val packet = read("3")
                if (packet.contentEquals(byteArrayOf(0))) { Thread.sleep(30); continue }
                val result = assembler.add(packet)
                if (result != null) {
                    phase("Pairing: receiving StarPilot’s secure reply…")
                    write(ByteBuffer.allocate(5).put(2).put(packet, 1, 4).array())
                    return challenge to result
                }
            }
            throw IOException("StarPilot didn't answer. Open Pair phone on StarPilot first (Settings > Bluetooth > Pair phone) and keep it open, then tap Add Bluetooth Phone Pairing again.")
        } catch (e: Exception) { close(); throw e } finally { connecting.decrementAndGet() }
    }
    @Synchronized fun request(value: JSONObject, deadlineSeconds: Long = 90): JSONObject {
        val diagnosticEpoch = DiagnosticLog.epoch()
        check(!closed && session.isNotEmpty())
        val id = UUID.randomUUID().toString()
        val count = ++counter
        val started = System.nanoTime()
        val pushed = notifications
        val flow = if (pushed) "notify-window8" else "read-stream"
        val request = JSONObject(value.toString()).put("id", id).put("session", session).put("counter", count).put("responseCodec", 2).put("responseFlow", flow)
        try {
            notified.clear()
            for (packet in BleWire.packets(BleWire.seal(request.toString().toByteArray(), key ?: throw IOException("Not paired")), packetSize)) write(packet)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(deadlineSeconds)
            val received = (if (pushed) receivePushed(count, deadline) else receiveRead(deadline)) ?: run {
                DiagnosticLog.failure("BLE authenticated reply timed out (${deadlineSeconds}s)")
                throw ResponseTimeout()
            }
            val decoded = BleWire.decode(received.frame, key ?: throw IOException("Not paired"))
            val response = JSONObject(String(decoded.json, Charsets.UTF_8))
            decoded.body?.let { require(!response.has("body")); response.put("body", java.util.Base64.getEncoder().encodeToString(it)) }
            require(response.getString("id") == id && response.getString("session") == session && response.getLong("counter") == count)
            write(received.ack)
            if (value.optString("method") == "GET" && value.optString("path").substringBefore('?') == "/api/software/status" && response.optInt("status") == 200) {
                runCatching {
                    DiagnosticLog.observeSoftware(JSONObject(String(java.util.Base64.getDecoder().decode(response.getString("body")), Charsets.UTF_8)), "BLUETOOTH", diagnosticEpoch)
                }
            }
            val elapsed = (System.nanoTime() - started) / 1_000_000
            if (elapsed >= 2000) DiagnosticLog.record("BLE[$purpose] slow ${value.optString("method")} ${value.optString("path").substringBefore('?').take(80)}: ${elapsed}ms, ${received.packets} packets by $flow")
            return response
        } catch (e: Exception) {
            DiagnosticLog.record("BLE[$purpose] request failed during ${value.optString("method")} ${value.optString("path").substringBefore('?').take(80)}: ${e.javaClass.simpleName}")
            close(); throw e
        }
    }
    private class Received(val frame: ByteArray, val ack: ByteArray, val packets: Int)
    private fun receiveRead(deadline: Long): Received? {
        val assembler = BleWire.Assembler()
        var packets = 0
        while (System.nanoTime() < deadline) {
            val packet = read("3")
            if (packet.contentEquals(byteArrayOf(0))) { Thread.sleep(30); continue }
            packets++
            val frame = assembler.add(packet) ?: continue
            return Received(frame, ByteBuffer.allocate(5).put(2).put(packet, 1, 4).array(), packets)
        }
        return null
    }
    private fun receivePushed(counter: Long, deadline: Long): Received? {
        val tag = BleWire.streamTag(session, counter)
        val assembler = BleWire.Assembler()
        var packets = 0
        while (true) {
            val wait = deadline - System.nanoTime()
            if (wait <= 0) return null
            val raw = notified.poll(wait, TimeUnit.NANOSECONDS) ?: return null
            if (raw.isEmpty() || closed) throw IOException("Bluetooth disconnected. Check the result before retrying a change.")
            val packet = BleWire.notificationPacket(raw, tag) ?: continue
            packets++
            val sequence = ByteBuffer.wrap(packet, 1, 4).int
            val frame = assembler.add(packet)
            if (frame != null) return Received(frame, BleWire.notificationAck(tag, sequence), packets)
            if (packets % BleWire.NOTIFICATION_WINDOW == 0) write(BleWire.notificationAck(tag, sequence))
        }
    }
    /** Fast interval only while the Galaxy screen polls; GPS and sharing keep the balanced one. */
    fun prioritize(high: Boolean) {
        if (closed || !linkConnected) return
        val priority = if (high) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        val accepted = runCatching { gatt?.requestConnectionPriority(priority) == true }.getOrDefault(false)
        DiagnosticLog.record("BLE[$purpose] ${if (high) "high" else "balanced"} connection priority ${if (accepted) "requested" else "refused"}")
    }
    /**
     * Reads link strength between requests. Holds this transport's lock and waits for the answer, because Android
     * refuses a GATT write while a strength read is still outstanding.
     */
    @Synchronized fun readSignal() {
        if (closed || !linkConnected) return
        val latch = java.util.concurrent.CountDownLatch(1)
        rssiLatch = latch
        try { if (runCatching { gatt?.readRemoteRssi() }.getOrNull() == true) latch.await(1500, TimeUnit.MILLISECONDS) }
        finally { rssiLatch = null }
    }
    override fun close() {
        if (!closed) DiagnosticLog.record("BLE[$purpose] closed by app" +
            if (openedAt > 0) " after ${(android.os.SystemClock.elapsedRealtime() - openedAt) / 1000}s open" + (lastRssi?.let { ", last signal $it dBm" } ?: "") else " before it opened")
        closed = true
        linkConnected = false
        if (active === this) active = null
        val old = gatt; gatt = null
        old?.disconnect(); old?.close()
        events.offer(Event("disconnect", -1))
        notified.offer(byteArrayOf())
    }
}
