package dev.smsrelay.core

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * Sits between the TLS socket and Paho's MQTT parser and refuses any packet whose declared length
 * exceeds [maxPacket]. Paho allocates a buffer of the declared size before reading the payload, so
 * without this a broker (or anyone controlling it) could make the phone allocate ~256 MiB with a
 * five-byte header. Only the reader's commands come in, and they are small (Relay drops any over
 * 70 KiB), so 80 KiB is plenty; an oversized packet drops the connection (normal reconnect and
 * backoff follow) instead of crashing the process.
 *
 * It also refuses what Paho's parser would answer with an unchecked exception instead of an
 * IOException: on Paho's receive thread that kills the process, and the same packet after every
 * restart would keep the relay down for good. So only packet types a broker owes us pass, a
 * PUBLISH may claim neither QoS 3 nor QoS 2, and (with [topic]) it must name exactly the topic we
 * subscribed to, which also keeps a malformed topic name away from Paho's UTF-8 check.
 *
 * And it bounds what a broker can make Paho hold in memory: every QoS 1 PUBLISH queues a PUBACK
 * in a list Paho never caps, and a broker that stops reading our side lets that list grow until
 * the heap runs out (the process dies). Hence no QoS 2 flow packets at all, and at most
 * [MAX_PUBLISHES] publishes per minute, far above what the reader sends.
 *
 * Tracks MQTT framing: one type byte, the remaining length (1 to 4 bytes, 7 bits each), then that
 * many payload bytes.
 */
class MqttLimitStream(
    input: InputStream,
    private val maxPacket: Int = DEFAULT_MAX,
    /** Our only subscription: a PUBLISH must carry exactly this topic name (null: not checked). */
    private val topic: ByteArray? = null,
    /** Milliseconds on a monotonic clock (for the publish rate). */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Called as each incoming packet's header completes: proof the path still carries data. */
    private val onPacket: () -> Unit = {},
) : FilterInputStream(input) {
    companion object {
        const val DEFAULT_MAX = 80 * 1024
        /** Per [FLOOD_WINDOW_MS]. The reader sends a hello a minute and batches its acks (at most a few a second). */
        const val MAX_PUBLISHES = 600
        const val FLOOD_WINDOW_MS = 60_000L
        private const val PUBLISH = 3
        /**
         * CONNACK, PUBLISH, PUBACK, SUBACK, PINGRESP: all a broker owes a client that publishes and
         * subscribes at QoS 1 and never unsubscribes. A PUBREL would make Paho queue a PUBCOMP.
         */
        private const val FROM_BROKER = (1 shl 2) or (1 shl 3) or (1 shl 4) or (1 shl 9) or (1 shl 13)
    }

    private enum class State { TYPE, LENGTH, PAYLOAD }

    private var state = State.TYPE
    private var length = 0
    private var shift = 0
    private var lengthBytes = 0
    private var left = 0
    private var publish = false
    /** Bytes of the current PUBLISH's topic field (2 length bytes, then the name) checked so far. */
    private var pos = 0
    private var windowStart = -1L
    private var published = 0

    override fun read(): Int {
        val b = try {
            super.read()
        } catch (e: SocketTimeoutException) {
            // Paho reads with a 1 s socket timeout and, on a timeout in the middle of a packet header,
            // throws away the header bytes it already took and starts over at the next byte. We would
            // still be following the true framing, so the two would disagree on where packets start,
            // and a broker pausing there could slip Paho a packet we never checked. A header that
            // stalls is not something a working broker produces: drop the connection instead.
            if (state == State.LENGTH) throw IOException("MQTT header stalled")
            throw e
        }
        if (b >= 0) advance(b)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (state != State.PAYLOAD) {
            // Header bytes one at a time, so the length is known before any payload is read.
            val one = read()
            if (one < 0) return -1
            b[off] = one.toByte()
            return 1
        }
        val n = super.read(b, off, minOf(len, left))
        if (n > 0) {
            val t = topic
            if (publish && t != null) {
                for (i in off until off + minOf(n, 2 + t.size - pos)) checkTopic(b[i].toInt() and 0xFF)
            }
            left -= n
            if (left == 0) state = State.TYPE
        }
        return n
    }

    override fun skip(n: Long): Long {
        var done = 0L
        while (done < n && read() >= 0) done++
        return done
    }

    override fun markSupported() = false

    private fun advance(b: Int) {
        when (state) {
            State.TYPE -> {
                val type = b ushr 4
                if (FROM_BROKER and (1 shl type) == 0) throw IOException("unexpected MQTT packet type")
                publish = type == PUBLISH
                if (publish && (b shr 1) and 3 == 3) throw IOException("malformed MQTT publish")
                // We subscribe at QoS 1, so no broker owes us QoS 2. Paho would hold each one in memory
                // until its PUBREL: a hostile broker could fill the heap with them and kill the process.
                if (publish && (b shr 1) and 3 == 2) throw IOException("unexpected MQTT QoS")
                if (publish) {
                    val now = nowMs()
                    if (windowStart < 0 || now - windowStart >= FLOOD_WINDOW_MS) {
                        windowStart = now
                        published = 0
                    }
                    if (++published > MAX_PUBLISHES) throw IOException("MQTT publish flood")
                }
                state = State.LENGTH
                length = 0
                shift = 0
                lengthBytes = 0
                pos = 0
            }
            State.LENGTH -> {
                if (++lengthBytes > 4) throw IOException("malformed MQTT length")
                length += (b and 0x7F) shl shift
                shift += 7
                if (length > maxPacket) throw IOException("MQTT packet too large")
                if (b and 0x80 == 0) {
                    val t = topic
                    if (publish && t != null && length < 2 + t.size) throw IOException("unexpected MQTT topic")
                    onPacket()
                    left = length
                    state = if (left == 0) State.TYPE else State.PAYLOAD
                }
            }
            State.PAYLOAD -> {
                checkTopic(b)
                if (--left == 0) state = State.TYPE
            }
        }
    }

    /** The next payload byte [v]: inside a PUBLISH's topic field it must match [topic] exactly. */
    private fun checkTopic(v: Int) {
        val t = topic ?: return
        if (!publish || pos >= 2 + t.size) return
        val want = when (pos) {
            0 -> t.size ushr 8
            1 -> t.size and 0xFF
            else -> t[pos - 2].toInt() and 0xFF
        }
        if (v != want) throw IOException("unexpected MQTT topic")
        pos++
    }
}
