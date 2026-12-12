package dev.smsrelay.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

class MqttLimitStreamTest {
    private fun packet(type: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(type)
        var n = payload.size
        do {
            var d = n and 0x7F
            n = n shr 7
            if (n > 0) d = d or 0x80
            out.write(d)
        } while (n > 0)
        out.write(payload)
        return out.toByteArray()
    }

    /** Read packets the way Paho's MqttInputStream does: header byte, length bytes, readFully. */
    private fun readAll(s: MqttLimitStream, count: Int): List<ByteArray> {
        val d = DataInputStream(s)
        return List(count) {
            d.readByte()
            var len = 0
            var mul = 1
            do {
                val b = d.readByte().toInt()
                len += (b and 0x7F) * mul
                mul *= 128
            } while (b and 0x80 != 0)
            ByteArray(len).also { d.readFully(it) }
        }
    }

    @Test fun passesNormalPacketsIncludingEmptyAndMultiByteLengths() {
        val payloads = listOf(ByteArray(0), ByteArray(5) { it.toByte() }, ByteArray(70_000) { (it % 251).toByte() }, ByteArray(127), ByteArray(128))
        val wire = payloads.fold(ByteArray(0)) { acc, p -> acc + packet(0x30, p) }
        val got = readAll(MqttLimitStream(ByteArrayInputStream(wire)), payloads.size)
        payloads.zip(got).forEach { (a, b) -> assertArrayEquals(a, b) }
    }

    @Test fun refusesAPacketDeclaringMoreThanTheLimitBeforeAnyPayloadIsRead() {
        // Header claiming ~256 MiB, no payload behind it.
        val wire = byteArrayOf(0x30, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F)
        try {
            readAll(MqttLimitStream(ByteArrayInputStream(wire)), 1)
            fail("accepted an oversized packet")
        } catch (e: IOException) {
            assertEquals("MQTT packet too large", e.message)
        }
    }

    @Test fun limitIsInclusiveAndAppliesToEveryPacket() {
        val max = 1000
        val ok = packet(0x30, ByteArray(max))
        assertEquals(max, readAll(MqttLimitStream(ByteArrayInputStream(ok), max), 1).single().size)
        val wire = packet(0x30, ByteArray(10)) + packet(0x30, ByteArray(max + 1))
        try {
            readAll(MqttLimitStream(ByteArrayInputStream(wire), max), 2)
            fail("accepted the second, oversized packet")
        } catch (e: IOException) {
        }
    }

    @Test fun refusesAFiveByteLength() {
        val wire = byteArrayOf(0x30, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x01)
        try {
            readAll(MqttLimitStream(ByteArrayInputStream(wire), Int.MAX_VALUE), 1)
            fail("accepted a malformed length")
        } catch (e: IOException) {
            assertEquals("malformed MQTT length", e.message)
        }
    }

    private val down = "p/down".toByteArray()

    /** A PUBLISH as the broker sends it: topic length, topic, a message id unless QoS 0, payload. */
    private fun publish(topic: ByteArray, payload: ByteArray, first: Int = 0x30): ByteArray {
        val id = if ((first shr 1) and 3 > 0) byteArrayOf(0, 1) else ByteArray(0)
        return packet(first, byteArrayOf((topic.size shr 8).toByte(), topic.size.toByte()) + topic + id + payload)
    }

    private fun refused(wire: ByteArray, message: String, topic: ByteArray? = down, count: Int = 1) {
        try {
            readAll(MqttLimitStream(ByteArrayInputStream(wire), topic = topic), count)
            fail("accepted: $message")
        } catch (e: IOException) {
            assertEquals(message, e.message)
        }
    }

    @Test fun refusesPacketTypesOnlyAClientSends() {
        // CONNECT, SUBSCRIBE, UNSUBSCRIBE, PINGREQ, DISCONNECT and the reserved 0 and 15: Paho would
        // parse some of them (and could throw unchecked on a bad string inside), none is ours to get.
        for (type in listOf(0, 1, 8, 10, 12, 14, 15)) {
            refused(packet(type shl 4, ByteArray(4)), "unexpected MQTT packet type", topic = null)
        }
        // Nor QoS 2 flow packets (we never publish or accept QoS 2: a PUBREL flood would make Paho queue
        // a PUBCOMP for each until the heap runs out) or UNSUBACK (we never unsubscribe).
        for (type in listOf(5, 6, 7, 11)) {
            refused(packet(type shl 4, ByteArray(2)), "unexpected MQTT packet type", topic = null)
        }
        // Everything a broker owes us still passes.
        for (type in listOf(2, 4, 9, 13)) {
            assertEquals(2, readAll(MqttLimitStream(ByteArrayInputStream(packet(type shl 4, ByteArray(2))), topic = down), 1).single().size)
        }
    }

    @Test fun refusesAPublishClaimingQos3() {
        refused(publish(down, ByteArray(3), first = 0x36), "malformed MQTT publish")
        refused(packet(0x36, ByteArray(8)), "malformed MQTT publish", topic = null)
    }

    @Test fun refusesQos2BecauseWeOnlySubscribeAtQos1() {
        refused(publish(down, ByteArray(3), first = 0x34), "unexpected MQTT QoS")
        refused(publish(down, ByteArray(3), first = 0x3D), "unexpected MQTT QoS") // with DUP and RETAIN set
    }

    @Test fun aFloodOfPublishesDropsTheConnection() {
        val one = publish(down, ByteArray(0))
        val max = MqttLimitStream.MAX_PUBLISHES
        var t = 0L
        val ok = ByteArray(0).let { var w = it; repeat(max) { w += one }; w }
        assertEquals(max, readAll(MqttLimitStream(ByteArrayInputStream(ok), topic = down, nowMs = { t }), max).size)
        refused(ok + one, "MQTT publish flood", count = max + 1)
        // QoS 1 above all: each one makes Paho queue a PUBACK.
        val q1 = publish(down, ByteArray(0), first = 0x32)
        val q1s = ByteArray(0).let { var w = it; repeat(max + 1) { w += q1 }; w }
        refused(q1s, "MQTT publish flood", count = max + 1)
        // A new minute, a new allowance (a steady reader never trips it), and the same limit again in it.
        val s = MqttLimitStream(ByteArrayInputStream(ok + ok + one), topic = down, nowMs = { t })
        readAll(s, max)
        t += MqttLimitStream.FLOOD_WINDOW_MS - 1
        try {
            readAll(s, 1)
            fail("a minute is not over yet")
        } catch (e: IOException) {
            assertEquals("MQTT publish flood", e.message)
        }
        val s2 = MqttLimitStream(ByteArrayInputStream(ok + ok + one), topic = down, nowMs = { t })
        readAll(s2, max)
        t += MqttLimitStream.FLOOD_WINDOW_MS
        assertEquals(max, readAll(s2, max).size)
        try {
            readAll(s2, 1)
            fail("the cap must apply in every minute, not only the first")
        } catch (e: IOException) {
            assertEquals("MQTT publish flood", e.message)
        }
    }

    @Test fun onlyPublishesCountTowardTheCap() {
        // Acks for a long flush, pings: none of them is a publish.
        val acks = ByteArray(0).let { var w = it; repeat(3 * MqttLimitStream.MAX_PUBLISHES) { _ -> w += packet(0x40, byteArrayOf(0, 1)) }; w }
        assertEquals(3 * MqttLimitStream.MAX_PUBLISHES, readAll(MqttLimitStream(ByteArrayInputStream(acks), topic = down), 3 * MqttLimitStream.MAX_PUBLISHES).size)
    }

    @Test fun limitsAreTheDocumentedOnes() {
        // docs/PROTOCOL.md promises these; the reader's resend pacing (reader/app.js) relies on them.
        assertEquals(600, MqttLimitStream.MAX_PUBLISHES)
        assertEquals(60_000L, MqttLimitStream.FLOOD_WINDOW_MS)
        assertEquals(80 * 1024, MqttLimitStream.DEFAULT_MAX)
    }

    /** What the guard is for: Paho's own parser answers these with unchecked exceptions, which on its receive thread kill the process. */
    @Test fun pahoThrowsUncheckedOnWhatTheStreamRefuses() {
        val qos3 = publish(down, ByteArray(3), first = 0x36)
        val badTopic = publish("p/d\u0001wn".toByteArray(), ByteArray(3))
        for (wire in listOf(qos3, badTopic)) {
            try {
                org.eclipse.paho.client.mqttv3.internal.wire.MqttWireMessage.createWireMessage(wire)
                fail("Paho accepted it")
            } catch (e: IllegalArgumentException) {
            }
        }
        refused(qos3, "malformed MQTT publish")
        refused(badTopic, "unexpected MQTT topic")
    }

    @Test fun aPublishMustNameExactlyOurTopic() {
        val ok = publish(down, "hi".toByteArray()) + publish(down, ByteArray(5), first = 0x32) + packet(0x40, byteArrayOf(0, 1)) +
            publish(down, ByteArray(0)) // QoS 0, nothing after the topic: a retained message being cleared
        assertEquals(4, readAll(MqttLimitStream(ByteArrayInputStream(ok), topic = down), 4).size)
        refused(publish("p/dowx".toByteArray(), ByteArray(3)), "unexpected MQTT topic") // same length, other name
        refused(publish("p/down/x".toByteArray(), ByteArray(3)), "unexpected MQTT topic") // longer
        refused(publish("p/dow".toByteArray(), ByteArray(3)), "unexpected MQTT topic") // shorter
        refused(publish("p".toByteArray(), ByteArray(0)), "unexpected MQTT topic") // too short to hold ours
        refused(packet(0x30, ByteArray(0)), "unexpected MQTT topic")
        // The second packet is the bad one: nothing carries over between packets.
        refused(publish(down, ByteArray(9)) + publish("x/down".toByteArray(), ByteArray(3)), "unexpected MQTT topic", count = 2)
    }

    @Test fun reportsEachPacketAsItsHeaderCompletes() {
        var packets = 0
        val wire = publish(down, ByteArray(300)) + packet(0xD0, ByteArray(0)) + packet(0x40, byteArrayOf(0, 1))
        val s = MqttLimitStream(ByteArrayInputStream(wire), topic = down) { packets++ }
        readAll(s, 3)
        assertEquals(3, packets)
    }

    /** Reads every byte with read(), the way Paho reads headers, and returns them. */
    private fun readBytewise(s: MqttLimitStream, n: Int) = ByteArray(n) { s.read().toByte() }

    @Test fun topicIsCheckedOnTheOneByteReadPathToo() {
        val good = publish(down, "payload".toByteArray())
        assertArrayEquals(good, readBytewise(MqttLimitStream(ByteArrayInputStream(good), topic = down), good.size))
        val bad = publish("p/dowx".toByteArray(), "payload".toByteArray())
        try {
            readBytewise(MqttLimitStream(ByteArrayInputStream(bad), topic = down), bad.size)
            fail("accepted a wrong topic read byte by byte")
        } catch (e: IOException) {
            assertEquals("unexpected MQTT topic", e.message)
        }
    }

    @Test fun topicsOf256BytesOrMoreCompareBothLengthBytes() {
        // Pairing allows down topics up to 264 bytes, so the length's high byte is not always 0.
        val long = ("a".repeat(64) + "/").repeat(3) + "b".repeat(64) + "/down"
        val topic = long.toByteArray()
        assertTrue(topic.size > 256)
        assertEquals(1, readAll(MqttLimitStream(ByteArrayInputStream(publish(topic, ByteArray(4))), topic = topic), 1).size)
        // Same low length byte, different high byte, and the other way round.
        val sameLow = topic.copyOf(topic.size - 256)
        refused(publish(sameLow, ByteArray(300)), "unexpected MQTT topic", topic = topic)
        refused(publish(topic.copyOf(topic.size - 1), ByteArray(4)), "unexpected MQTT topic", topic = topic)
    }

    /** Underlying socket stream that times out (Paho sets a 1 s read timeout) before the byte at [at]. */
    private fun timingOut(wire: ByteArray, at: Int) = object : InputStream() {
        private var i = 0
        private var timedOut = false
        override fun read(): Int {
            if (i == at && !timedOut) {
                timedOut = true
                throw java.net.SocketTimeoutException()
            }
            return if (i < wire.size) wire[i++].toInt() and 0xFF else -1
        }
    }

    @Test fun aTimeoutInsideAHeaderDropsTheConnection() {
        // Paho discards a header it has started when its read times out, then parses from the next
        // byte: it and we would no longer agree on where packets start (a broker can pause there on purpose).
        val oneLengthByte = publish(down, ByteArray(70))
        val twoLengthBytes = packet(0x30, ByteArray(200))
        // (wire, topic, index of the byte whose read times out): after the type byte, and between length bytes.
        val cases = listOf(Triple(oneLengthByte, down, 1), Triple(twoLengthBytes, null, 1), Triple(twoLengthBytes, null, 2))
        for ((wire, topic, at) in cases) {
            val s = MqttLimitStream(timingOut(wire, at), topic = topic)
            repeat(at) { s.read() }
            try {
                s.read()
                fail("a header stalled at byte $at went on")
            } catch (e: IOException) {
                assertFalse(e is java.net.SocketTimeoutException) // Paho would swallow that one and desync
                assertEquals("MQTT header stalled", e.message)
            }
        }
    }

    /** Read two packets the way Paho does: header bytes one at a time, payload in bulk, retrying after a timeout. */
    @Test fun timeoutsBetweenPacketsOrInsideAPayloadAreHarmless() {
        val wire = publish(down, ByteArray(40)) + publish(down, ByteArray(40)) // 50 bytes each, 1 length byte
        for (at in listOf(0, 2, 50)) { // first type byte, first payload byte, second type byte
            val s = MqttLimitStream(timingOut(wire, at), topic = down)
            fun <T> retrying(f: () -> T): T {
                while (true) {
                    try {
                        return f()
                    } catch (e: java.net.SocketTimeoutException) {
                    }
                }
            }
            val out = ByteArrayOutputStream()
            repeat(2) {
                out.write(retrying { s.read() })
                val len = retrying { s.read() }
                out.write(len)
                val buf = ByteArray(len)
                var got = 0
                while (got < len) got += retrying { s.read(buf, got, len - got) }
                out.write(buf)
            }
            assertArrayEquals(wire, out.toByteArray())
        }
    }

    /** Topic checking under random short reads: whatever way the bytes are split, good passes and bad is caught. */
    @Test fun topicCheckSurvivesChoppyReads() {
        val rnd = java.util.Random(11)
        repeat(200) {
            val bad = rnd.nextInt(4)
            val expectBad = rnd.nextBoolean()
            val packets = List(4) { i ->
                val topic = if (i == bad && expectBad) "p/doWn".toByteArray() else down
                publish(topic, ByteArray(rnd.nextInt(200)).also(rnd::nextBytes), first = if (rnd.nextBoolean()) 0x30 else 0x32)
            }
            val wire = packets.fold(ByteArray(0)) { acc, p -> acc + p }
            val choppy = object : java.io.FilterInputStream(ByteArrayInputStream(wire)) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1 + rnd.nextInt(5)))
            }
            try {
                readAll(MqttLimitStream(choppy, topic = down), packets.size)
                assertTrue("missed a wrong topic", !expectBad)
            } catch (e: IOException) {
                assertTrue("refused a good stream", expectBad)
            }
        }
    }

    /** Random packets, delivered in random short reads and consumed with mixed read styles: never over-reads, never mis-frames. */
    @Test fun mixedReadsAcrossRandomPackets() {
        val rnd = java.util.Random(7)
        repeat(300) {
            val payloads = List(1 + rnd.nextInt(5)) { ByteArray(rnd.nextInt(3000)).also(rnd::nextBytes) }
            val wire = payloads.fold(ByteArray(0)) { acc, p -> acc + packet(0x30, p) }
            // Underlying stream that returns at most a few bytes per call.
            val choppy = object : java.io.FilterInputStream(ByteArrayInputStream(wire)) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1 + rnd.nextInt(7)))
            }
            val s = MqttLimitStream(choppy, 2999)
            for (p in payloads) {
                assertEquals(0x30, s.read())
                var len = 0
                var mul = 1
                do {
                    val b = s.read()
                    len += (b and 0x7F) * mul
                    mul *= 128
                } while (b and 0x80 != 0)
                assertEquals(p.size, len)
                // Ask for more than the packet holds: the stream must stop at the packet boundary.
                val buf = ByteArray(len + 50)
                var got = 0
                while (got < len) {
                    val n = s.read(buf, got, buf.size - got)
                    assertTrue(n > 0 && got + n <= len)
                    got += n
                }
                assertArrayEquals(p, buf.copyOf(len))
            }
            assertEquals(-1, s.read())
        }
    }
}
