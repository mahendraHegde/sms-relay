package dev.smsrelay.core

import org.junit.Assert.assertEquals
import org.junit.Test

class StallBackoffTest {
    private val min = 60_000L

    @Test fun repeatedStallsWithoutAnAckBackOffAlongTheRetryLadder() {
        val s = StallBackoff()
        assertEquals(0L, s.onStall()) // the first: most likely a dead path, replace it now
        assertEquals(1 * min, s.onStall())
        assertEquals(2 * min, s.onStall())
        repeat(3) { s.onStall() }
        assertEquals(30 * min, s.onStall())
        repeat(1000) { s.onStall() }
        assertEquals(30 * min, s.onStall()) // capped, never past the ladder
    }

    @Test fun anAckStartsTheCountOver() {
        val s = StallBackoff()
        s.onStall()
        s.onStall()
        s.onAck()
        assertEquals(0L, s.onStall()) // acks worked in between: a dead path again, replace it now
        assertEquals(1 * min, s.onStall())
    }

    @Test fun aNewBrokerStartsTheCountOver() {
        val s = StallBackoff()
        repeat(5) { s.onStall() }
        s.reset()
        assertEquals(0L, s.onStall())
    }
}
