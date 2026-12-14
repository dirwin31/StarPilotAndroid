package com.starpilot.galaxy

import org.junit.Assert.*
import org.junit.Test

class BleWireTest {
    private val key = ByteArray(32) { it.toByte() }
    private fun fixture(name: String) = javaClass.getResource("/ble/$name")!!.readText().trim()
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    @Test fun pythonResponsesDecodeAndFragmentsReassemble() {
        for (name in listOf("plain", "compressed", "compact")) {
            val frame = hex(fixture("$name.hex"))
            for (size in listOf(20, 180, 512)) {
                val assembler = BleWire.Assembler()
                var result: ByteArray? = null
                for (packet in BleWire.packets(frame, size)) result = assembler.add(packet)
                val decoded = BleWire.decode(result!!, key)
                if (name == "compact") {
                    assertArrayEquals(ByteArray(16384) { (it % 256).toByte() }, decoded.body)
                    assertEquals("{\"id\":\"abc\",\"status\":200}", String(decoded.json))
                } else assertEquals(fixture("$name.json"), String(decoded.json))
            }
        }
    }
    @Test fun androidRequestMatchesPythonVector() {
        val actual = BleWire.seal("{\"method\":\"GET\",\"path\":\"/api/companion/status\"}".toByteArray(), key,
            nonce = ByteArray(12) { it.toByte() })
        assertArrayEquals(hex(fixture("request.hex")), actual)
    }
    @Test fun tamperingWrongDirectionAndOutOfOrderFail() {
        val frame = hex(fixture("plain.hex"))
        val encrypted = frame.copyOfRange(4, frame.size)
        assertThrows(Exception::class.java) { BleWire.open(encrypted, key, "request") }
        encrypted[15] = (encrypted[15].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { BleWire.open(encrypted, key) }
        assertThrows(IllegalArgumentException::class.java) { BleWire.Assembler().add(BleWire.packets(frame, 20)[1]) }
    }
    @Test fun notificationStreamMatchesBridge() {
        // hashlib.sha256(bytes.fromhex(session) + struct.pack(">Q", 7)).digest()[:8], as in the bridge's stream_tag.
        val tag = BleWire.streamTag("00112233445566778899aabbccddeeff", 7)
        assertArrayEquals(hex("0aabe02aadcf87fc"), tag)
        val frame = hex(fixture("compact.hex"))
        // The bridge's notification_packets: 0x03, tag, sequence, then up to size - 13 frame bytes.
        val size = 64
        val pushed = (frame.indices step (size - 13)).mapIndexed { sequence, start ->
            byteArrayOf(3) + tag + java.nio.ByteBuffer.allocate(4).putInt(sequence).array() + frame.copyOfRange(start, minOf(frame.size, start + size - 13))
        }
        val assembler = BleWire.Assembler()
        var result: ByteArray? = null
        for (packet in pushed) {
            assertNull(BleWire.notificationPacket(packet, BleWire.streamTag("00112233445566778899aabbccddeeff", 8)))
            result = assembler.add(BleWire.notificationPacket(packet, tag)!!)
        }
        assertArrayEquals(frame.copyOfRange(4, frame.size), result)
        assertArrayEquals(byteArrayOf(4) + tag + byteArrayOf(0, 0, 0, 7), BleWire.notificationAck(tag, 7))
        assertThrows(IllegalArgumentException::class.java) { BleWire.notificationPacket(byteArrayOf(1) + tag, tag) }
    }
}
