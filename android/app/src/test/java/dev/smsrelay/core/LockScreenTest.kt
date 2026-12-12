package dev.smsrelay.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockScreenTest {
    @Test fun textShowsOnlyOnAnUnlockedScreenThatIsOn() {
        assertFalse(LockScreen.mustHide(secure = true, locked = false, interactive = true))
        assertTrue(LockScreen.mustHide(secure = true, locked = true, interactive = true)) // lock screen up
        assertTrue(LockScreen.mustHide(secure = true, locked = false, interactive = false)) // dark, locks soon
        assertTrue(LockScreen.mustHide(secure = true, locked = true, interactive = false))
    }

    @Test fun ourRecentPostWinsOverAndroidsListingThenTheListingIsTheTruth() {
        assertEquals(3_000L, LockScreen.LISTING_DELAY_MS) // Android's listing lag, with room to spare
        val fresh = LockScreen.LISTING_DELAY_MS
        val stale = LockScreen.LISTING_DELAY_MS + 1
        // Just posted in full, Android still lists the hidden one before it: it shows text, hide it.
        assertFalse(LockScreen.showsHidden(listedHidden = true, postedHidden = false, postedAgoMs = fresh))
        // Just hidden, Android still lists the full one: done already.
        assertTrue(LockScreen.showsHidden(listedHidden = false, postedHidden = true, postedAgoMs = fresh))
        // Not listed yet: our post is all there is.
        assertTrue(LockScreen.showsHidden(listedHidden = null, postedHidden = true, postedAgoMs = 60_000))
        assertFalse(LockScreen.showsHidden(listedHidden = null, postedHidden = false, postedAgoMs = 60_000))
        // Later, Android's listing decides: a hide it dropped shows as full there, so hide again.
        assertFalse(LockScreen.showsHidden(listedHidden = false, postedHidden = true, postedAgoMs = stale))
        assertTrue(LockScreen.showsHidden(listedHidden = true, postedHidden = false, postedAgoMs = stale))
        // Posted before a restart: only the listing is known.
        assertTrue(LockScreen.showsHidden(listedHidden = true, postedHidden = null, postedAgoMs = null))
        assertFalse(LockScreen.showsHidden(listedHidden = false, postedHidden = null, postedAgoMs = null))
    }

    @Test fun withoutAScreenLockThereIsNothingToHideFrom() {
        for (locked in listOf(false, true)) for (interactive in listOf(false, true)) {
            assertFalse(LockScreen.mustHide(secure = false, locked = locked, interactive = interactive))
        }
    }
}
