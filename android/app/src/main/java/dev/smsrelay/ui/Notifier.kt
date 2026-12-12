package dev.smsrelay.ui

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Telephony
import dev.smsrelay.AndroidSmsStore
import dev.smsrelay.R
import dev.smsrelay.core.LockScreen
import dev.smsrelay.core.ProviderSms
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * New-message notifications, as any messaging app shows. One notification per conversation, cleared
 * when that conversation is opened.
 *
 * Messages are often one-time passwords, so no sender or text reaches a locked phone's screen (see
 * LockScreen). Android itself hides a private notification's content on the lock screen only if the
 * owner turned that on (the default shows it), so while the phone is locked, or its screen is off, a
 * notification says only "New message"; the full one is posted again once the phone is unlocked.
 * Screen events are watched while the process runs (the relay service keeps it up), and the state
 * is brought in line whenever watching starts.
 *
 * Posting and the screen events take turns (one lock), and never run on the main thread: building
 * a notification reads contacts and the SMS provider.
 */
object Notifier {
    private const val CHANNEL = "messages"
    /** Own tag, so a conversation's id can never collide with the relay's foreground notification (id 1). */
    private const val TAG = "sms"
    private const val EXTRA_PID = "dev.smsrelay.pid"
    private const val EXTRA_HIDDEN = "dev.smsrelay.hidden"
    private val watching = AtomicBoolean(false)
    private val worker by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "notify") } }

    /**
     * What we last posted per conversation (notification id), so a post Android has not listed yet is
     * not missed. [at]: when it was posted (any post); [arrived]: when a new message last came in
     * (quiet reposts on unlock or screen-off keep it).
     */
    private class Posted(val providerId: Long, val address: String, val date: Long, val hidden: Boolean, val at: Long, val arrived: Long)
    private val posted = HashMap<Int, Posted>() // guarded by this object's lock

    /** Thread currently on screen (no notification for it), or -1. */
    @Volatile var openThread = -1L

    fun incoming(ctx: Context, sms: ProviderSms) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, ctx.getString(R.string.messages_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val threadId = threadOf(ctx, sms.providerId) ?: return
        if (threadId == openThread) return
        watchScreen(ctx)
        post(ctx, nm, threadId.toInt(), sms, quiet = false)
    }

    /** Post [sms] as conversation [id]'s notification, hidden or full as the screen allows right now. */
    @Synchronized
    private fun post(ctx: Context, nm: NotificationManager, id: Int, sms: ProviderSms, quiet: Boolean) {
        val hide = mustHide(ctx)
        val n = if (hide) hidden(ctx, sms.providerId, sms.date, openIntent(ctx, id, sms.address), arrayOf(markReadAction(ctx, id)), quiet)
        else full(ctx, id, sms, quiet)
        // No permission (Android 13+ denied): just no notification.
        if (runCatching { nm.notify(TAG, id, n) }.isFailure) return
        val now = SystemClock.elapsedRealtime()
        posted[id] = Posted(sms.providerId, sms.address, sms.date, hide, now, if (quiet) posted[id]?.arrived ?: Long.MIN_VALUE else now)
        // The screen may have gone off while this one was built, after the watcher's last pass.
        if (!hide && mustHide(ctx)) hideAll(ctx)
    }

    /** The full notification: sender and text. [quiet]: an update of one already shown, so no new alert. */
    private fun full(ctx: Context, id: Int, sms: ProviderSms, quiet: Boolean): Notification {
        val publicVersion = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(ctx.getString(R.string.new_message_public))
            .build()
        return Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(dev.smsrelay.Contacts.nameOf(ctx, sms.address) ?: sms.address)
            .setContentText(sms.body)
            .setStyle(Notification.BigTextStyle().bigText(sms.body))
            .setWhen(sms.date)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(openIntent(ctx, id, sms.address))
            .setAutoCancel(true)
            .setOnlyAlertOnce(quiet)
            .setExtras(android.os.Bundle().apply { putLong(EXTRA_PID, sms.providerId) })
            // No Delete button on purpose: one stray tap would remove the message from the phone.
            .addAction(markReadAction(ctx, id))
            .build()
    }

    /** "New message" and nothing else: no sender, no text. Tapping it still opens the conversation (after unlocking). */
    private fun hidden(
        ctx: Context, providerId: Long, date: Long, open: PendingIntent?, actions: Array<Notification.Action>?, quiet: Boolean,
    ): Notification = Notification.Builder(ctx, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_message)
        .setContentTitle(ctx.getString(R.string.new_message_public))
        .setWhen(date)
        .setShowWhen(true)
        .setCategory(Notification.CATEGORY_MESSAGE)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setContentIntent(open)
        .setAutoCancel(true)
        .setOnlyAlertOnce(quiet)
        .setExtras(android.os.Bundle().apply { putLong(EXTRA_PID, providerId); putBoolean(EXTRA_HIDDEN, true) })
        .apply { actions?.forEach { addAction(it) } }
        .build()

    private fun openIntent(ctx: Context, id: Int, address: String): PendingIntent = PendingIntent.getActivity(
        ctx, id,
        Intent(ctx, ThreadActivity::class.java)
            .putExtra(Ui.EXTRA_THREAD, id.toLong()).putExtra(Ui.EXTRA_ADDRESS, address)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun mustHide(ctx: Context): Boolean {
        val km = ctx.getSystemService(KeyguardManager::class.java) ?: return false
        val interactive = ctx.getSystemService(PowerManager::class.java)?.isInteractive ?: true
        return LockScreen.mustHide(km.isDeviceSecure, km.isDeviceLocked, interactive)
    }

    /**
     * Once per process: hide shown messages when the screen goes off, show them again when the phone
     * is unlocked, and bring them in line right away (a full one may be left from before a restart).
     * Only these screen events run it (nothing is polled), and each costs one look at this app's own
     * notifications. Android delivers these broadcasts only to receivers registered at runtime,
     * hence here and not in the manifest.
     */
    fun watchScreen(ctx: Context) {
        if (!watching.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val done = goAsync()
                runCatching { worker.execute { try { sync(app) } finally { done.finish() } } }.onFailure { done.finish() }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON) // back on within the lock timeout: no unlock, not locked
            addAction(Intent.ACTION_USER_PRESENT) // unlocked
        }
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(receiver, filter)
            worker.execute { sync(app) }
        }.onFailure { watching.set(false) }
    }

    private fun sync(ctx: Context) {
        runCatching { if (mustHide(ctx)) hideAll(ctx) else showAll(ctx) }
    }

    private fun shownHidden(listed: android.service.notification.StatusBarNotification?, p: Posted?, now: Long): Boolean =
        LockScreen.showsHidden(listed?.notification?.extras?.getBoolean(EXTRA_HIDDEN), p?.hidden, p?.let { now - it.at })

    /** Ours that are shown or were posted a moment ago (not listed yet); forgets the rest (opened, read, dismissed). */
    private fun current(nm: NotificationManager, now: Long): Map<Int, android.service.notification.StatusBarNotification?> {
        val active = nm.activeNotifications.filter { it.tag == TAG }.associateBy { it.id }
        posted.entries.removeIf { (id, p) -> id !in active && now - p.at > LockScreen.LISTING_DELAY_MS }
        return (active.keys + posted.keys).associateWith { active[it] }
    }

    @Synchronized
    private fun hideAll(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val now = SystemClock.elapsedRealtime()
        for ((id, listed) in current(nm, now)) {
            val p = posted[id]
            if (shownHidden(listed, p, now)) continue
            val n = if (p != null) {
                hidden(ctx, p.providerId, p.date, openIntent(ctx, id, p.address), arrayOf(markReadAction(ctx, id)), quiet = true)
            } else {
                // Posted before a restart: reuse what Android still holds.
                val old = listed!!.notification
                hidden(ctx, old.extras.getLong(EXTRA_PID, -1), old.`when`, old.contentIntent, old.actions, quiet = true)
            }
            runCatching { nm.notify(TAG, id, n) }
            if (p != null) posted[id] = Posted(p.providerId, p.address, p.date, true, p.at, p.arrived)
        }
    }

    @Synchronized
    private fun showAll(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val now = SystemClock.elapsedRealtime()
        for ((id, listed) in current(nm, now)) {
            if (id.toLong() == openThread) continue // on screen: it gets no notification
            val p = posted[id]
            if (!shownHidden(listed, p, now)) continue
            val pid = p?.providerId ?: listed!!.notification.extras.getLong(EXTRA_PID, -1)
            val sms = runCatching { AndroidSmsStore(ctx).query(pid) }.getOrNull()
            // Gone meanwhile (deleted, or we lost the SMS role): nothing left to show.
            if (sms == null) {
                runCatching { nm.cancel(TAG, id) }
                posted.remove(id)
            } else {
                post(ctx, nm, id, sms, quiet = true)
            }
        }
    }

    /** "Mark as read": one PendingIntent per conversation (the thread id is in the intent's data, so they never collide). */
    private fun markReadAction(ctx: Context, id: Int): Notification.Action {
        val pi = PendingIntent.getBroadcast(
            ctx, 0,
            Intent(ctx, NotificationActionReceiver::class.java).setAction(NotificationActionReceiver.ACTION_READ)
                .setData(android.net.Uri.parse("smsrelay://thread/$id"))
                .putExtra(NotificationActionReceiver.EXTRA_THREAD, id.toLong()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_stat_message), ctx.getString(R.string.mark_read), pi)
            .apply { if (android.os.Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) } // unlock first, where Android supports it
            .build()
    }

    /** The conversation was opened or marked read. On the worker, so the screen never waits for a pass in progress. */
    fun clear(ctx: Context, threadId: Long) {
        val app = ctx.applicationContext
        val asked = SystemClock.elapsedRealtime()
        runCatching { worker.execute { clearNow(app, threadId.toInt(), asked) } }
    }

    @Synchronized
    private fun clearNow(ctx: Context, id: Int, asked: Long) {
        // A message that arrived after the request has not been seen: keep its notification. (Only a
        // new arrival counts: unlocking reposts quietly, and Mark as read comes with that same unlock.)
        if ((posted[id]?.arrived ?: Long.MIN_VALUE) > asked) return
        posted.remove(id)
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(TAG, id) }
    }

    /** Messages were deleted (here or from the reader): take down notifications that still show one. */
    @Synchronized
    fun dropDeleted(ctx: Context, providerIds: Collection<Long>) {
        if (providerIds.isEmpty()) return
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            val ids = providerIds.toHashSet()
            // Also one posted a moment ago that Android does not list yet.
            for ((id, p) in posted) if (p.providerId in ids) nm.cancel(TAG, id)
            posted.entries.removeIf { it.value.providerId in ids }
            for (n in nm.activeNotifications) {
                if (n.tag == TAG && n.notification.extras.getLong(EXTRA_PID, -1) in ids) nm.cancel(TAG, n.id)
            }
        }
    }

    private fun threadOf(ctx: Context, providerId: Long): Long? =
        ctx.contentResolver.query(
            ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, providerId), arrayOf(Telephony.Sms.THREAD_ID), null, null, null,
        )?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
}
