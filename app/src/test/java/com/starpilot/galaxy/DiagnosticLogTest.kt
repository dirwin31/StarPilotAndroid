package com.starpilot.galaxy

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DiagnosticLogTest {
    private val dir = Files.createTempDirectory("diagnostics").toFile()

    @After fun cleanup() { DiagnosticLog.clear(); DiagnosticLog.detach(); dir.deleteRecursively() }

    private fun events(snapshot: String) = snapshot.substringAfter("Recent events:\n").split('\n')

    @Test fun repeatsCollapseIntoACount() {
        DiagnosticLog.clear()
        repeat(4) { DiagnosticLog.record("BLE link down") }
        DiagnosticLog.record("BLE link up")
        val events = events(DiagnosticLog.snapshot(emptyMap()))
        assertEquals(1, events.count { it.endsWith("BLE link down") })
        assertTrue(events.any { it.endsWith("(previous event repeated 3 more times)") })
        assertTrue(events.last().endsWith("BLE link up"))
    }

    @Test fun pendingRepeatsAppearInASnapshot() {
        DiagnosticLog.clear()
        repeat(2) { DiagnosticLog.record("NET Wi-Fi lost") }
        assertTrue(events(DiagnosticLog.snapshot(emptyMap())).last().endsWith("(previous event repeated 1 more time)"))
    }

    @Test fun eventsSurviveAProcessRestartAndStayRedacted() {
        DiagnosticLog.attach(dir)
        DiagnosticLog.clear()
        DiagnosticLog.record("before restart 192.168.1.4 AA:BB:CC:DD:EE:FF")
        // A new process starts with an empty memory ring but the same files.
        DiagnosticLog.detach(); DiagnosticLog.attach(dir)
        DiagnosticLog.record("after restart")
        val snapshot = DiagnosticLog.snapshot(emptyMap())
        assertTrue(snapshot.contains("Log source: saved on this phone"))
        val events = events(snapshot)
        assertTrue(events.any { it.endsWith("before restart [IP redacted] [address redacted]") })
        assertTrue(events.last().endsWith("after restart"))
        assertFalse(dir.walk().filter { it.isFile }.any { it.readText().contains("192.168.1.4") })
    }

    @Test fun filesRotateAndReportsStayBounded() {
        DiagnosticLog.attach(dir)
        DiagnosticLog.clear()
        val line = "event padding ".repeat(30).trim()
        repeat(4000) { DiagnosticLog.record("$it $line") }
        assertTrue(dir.resolve("previous.log").isFile)
        assertTrue(dir.listFiles()!!.all { it.length() <= DiagnosticLog.FILE_BYTES + 600 })
        val events = events(DiagnosticLog.snapshot(emptyMap())).joinToString("\n")
        assertTrue(events.length <= DiagnosticLog.REPORT_LOG_BYTES)
        assertTrue(events.endsWith("3999 $line"))
    }
}
