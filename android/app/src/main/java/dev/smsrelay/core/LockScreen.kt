package dev.smsrelay.core

/** What a message notification may show, kept free of Android so the rule can be tested. */
object LockScreen {
    /**
     * Messages are often one-time passwords: with a screen lock set, show no sender or text while the
     * phone is locked, or while its screen is off (it locks any moment, maybe before anyone looks
     * again). Without a screen lock there is nothing to hide from: anyone holding the phone can open
     * the app.
     */
    fun mustHide(secure: Boolean, locked: Boolean, interactive: Boolean): Boolean = secure && (locked || !interactive)

    /** Android lists a posted notification as active only after a moment (longer with a notification assistant). */
    const val LISTING_DELAY_MS = 3_000L

    /**
     * Whether a conversation's notification currently shows "New message" only. [listedHidden]: what
     * Android lists (null: not listed); [postedHidden] and [postedAgoMs]: our own last post (null: none
     * since the process started). Our post wins while Android may not list it yet, or still lists the
     * version before it; after that Android's listing is the truth (an update it dropped shows there).
     */
    fun showsHidden(listedHidden: Boolean?, postedHidden: Boolean?, postedAgoMs: Long?): Boolean =
        if (postedHidden != null && postedAgoMs != null && (listedHidden == null || postedAgoMs <= LISTING_DELAY_MS)) postedHidden
        else listedHidden == true
}
