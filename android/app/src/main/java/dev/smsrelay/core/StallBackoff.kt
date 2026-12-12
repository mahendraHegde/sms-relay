package dev.smsrelay.core

import java.util.concurrent.atomic.AtomicInteger

/**
 * How long to wait before reconnecting after publishes stall (no ack for 20 s, see MqttTransport).
 * The first stall is most likely a dead path: replace it at once. Connection after connection
 * stalling with no ack in between is a broker withholding acks, or a link too slow for the stall
 * limit; reconnecting at once would re-send the same envelopes and stall again every ~20 s for as
 * long as the reader listens, so wait, longer each time, along the retry ladder. Any ack starts over.
 *
 * Acks arrive on Paho's thread, stalls are handled on the relay thread: hence the atomic.
 */
class StallBackoff {
    private val inARow = AtomicInteger()

    /** The broker acknowledged a publish in time (a late ack for a stalled one does not count). */
    fun onAck() = inARow.set(0)

    /** A connection stalled: how long to wait before the next one (ms; 0 means at once). */
    fun onStall(): Long {
        val n = inARow.incrementAndGet()
        return if (n <= 1) 0 else Heartbeat.RETRY_MIN[(n - 2).coerceAtMost(Heartbeat.RETRY_MIN.size - 1)] * 60_000L
    }

    /** A different broker or reader: what we learned about the old one does not apply. */
    fun reset() = inARow.set(0)
}
