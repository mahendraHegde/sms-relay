package dev.smsrelay

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttPingSender
import org.eclipse.paho.client.mqttv3.MqttToken
import org.eclipse.paho.client.mqttv3.internal.ClientComms
import org.eclipse.paho.client.mqttv3.internal.wire.MqttPingReq
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Battery: the phone is allowed to sleep. Nothing holds the CPU awake permanently; work that
 * must finish (saving and sending an SMS, handling a command, connecting) takes a short timed
 * wake lock, and MQTT keep-alive pings are driven by an alarm that wakes the CPU briefly.
 */
object Power {
    /** Keep the CPU awake until [release] is called, or at most [capMs] (a safety cap, not the plan). */
    fun awake(ctx: Context, capMs: Long, tag: String): PowerManager.WakeLock =
        ctx.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smsrelay:$tag")
            .apply { setReferenceCounted(false); acquire(capMs) }

    fun release(w: PowerManager.WakeLock) {
        if (w.isHeld) runCatching { w.release() }
    }

    /** Wake-up alarm that fires even in Doze (inexact if exact alarms are not allowed, Android 12+). */
    fun alarm(ctx: Context, atElapsed: Long, pi: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, pi)
        }
    }
}

/**
 * Paho's default ping sender uses a Java timer, which does not run while the CPU sleeps, so the
 * broker would drop us. This one schedules each ping with an alarm and holds a wake lock only
 * until the ping round trip completes. [onPing] gets true for an answered ping, false when no
 * answer came within 30 s (the connection is dead even if TCP has not noticed); [onProbe] the
 * same for an unscheduled ping ([probe]).
 */
class AlarmPingSender(
    context: Context,
    private val exec: ScheduledExecutorService,
    private val onPing: (Boolean) -> Unit,
    private val onProbe: (Boolean) -> Unit,
) : MqttPingSender {
    private val ctx = context.applicationContext
    @Volatile private var comms: ClientComms? = null
    /** A ping (scheduled or probe) is waiting for its answer. */
    private val inFlight = AtomicBoolean(false)

    private val pi: PendingIntent = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, PingAlarmReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    override fun init(comms: ClientComms) {
        this.comms = comms
    }

    override fun start() {
        schedule(comms?.keepAlive ?: return)
    }

    // One alarm is shared by every connection, so who owns it changes only under LOCK: a replaced
    // connection whose shutdown finishes late must not cancel the pings of the one that replaced it,
    // nor take the alarm back from it (the live one would then never notice a dead path).

    override fun stop() {
        synchronized(LOCK) {
            if (current !== this) return
            current = null
            ctx.getSystemService(AlarmManager::class.java).cancel(pi)
        }
    }

    override fun schedule(delayInMillis: Long) {
        synchronized(LOCK) {
            val c = comms ?: return
            if (c.isDisconnecting || c.isDisconnected || c.isClosed) return // on its way out
            current = this
            Power.alarm(ctx, SystemClock.elapsedRealtime() + delayInMillis, pi)
        }
    }

    /** Own the alarm again if a stale connection took it; Paho then schedules our next ping. */
    fun takeAlarm() {
        if (current !== this) fire()
    }

    fun fire() {
        val c = comms ?: return
        // Claimed before the ping can go out: its answer may arrive before checkForActivity returns.
        if (!inFlight.compareAndSet(false, true)) {
            // A ping or probe is out: look again once it has its answer or has timed out.
            schedule(PING_TIMEOUT_MS)
            return
        }
        val wake = Power.awake(ctx, PING_WAKE_MS, "ping")
        val finish = once { ok ->
            inFlight.set(false)
            onPing(ok) // takes its own wake lock before ours goes
            Power.release(wake)
        }
        val token = try {
            c.checkForActivity(listener(finish))
        } catch (e: Exception) {
            null
        }
        if (token == null) {
            inFlight.set(false)
            Power.release(wake)
            // Connected: no ping was due (recent traffic) and Paho has scheduled the next one. Not
            // connected, yet the alarm was ours: nothing schedules another ping, so run a full check,
            // which gives the live connection its pings back or reconnects.
            if (!c.isConnected) WakeReceiver.wake(ctx)
            return
        }
        exec.schedule({ finish(false) }, PING_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /** Ping now, due or not. False (nothing sent) if not connected or a ping is already out. */
    fun probe(): Boolean {
        val c = comms ?: return false
        if (!c.isConnected || !inFlight.compareAndSet(false, true)) return false
        val wake = Power.awake(ctx, PING_WAKE_MS, "probe")
        val req = MqttPingReq()
        val finish = once { ok ->
            // Paho keeps this request as its ping command from now on. Carrying our token, it would make
            // Paho's sender lock our token while its receiver locks the next ping's own: the ping count
            // could then go up after its answer brought it down, and Paho would drop a healthy connection
            // for a "missing" answer. Without a token Paho uses the ping's own, as before. Cleared before
            // inFlight, so no scheduled ping can start while the request still carries it.
            req.token = null
            inFlight.set(false)
            onProbe(ok)
            Power.release(wake)
        }
        val token = MqttToken(c.client.clientId).apply { actionCallback = listener(finish) }
        try {
            // Paho counts it like its own pings, so the next scheduled one is pushed back, not doubled.
            c.sendNoWait(req, token)
        } catch (e: Exception) {
            req.token = null
            inFlight.set(false)
            Power.release(wake)
            return false
        }
        exec.schedule({ finish(false) }, PING_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return true
    }

    private fun once(block: (Boolean) -> Unit): (Boolean) -> Unit {
        val done = AtomicBoolean(false)
        return { ok -> if (done.compareAndSet(false, true)) block(ok) }
    }

    private fun listener(finish: (Boolean) -> Unit) = object : IMqttActionListener {
        override fun onSuccess(asyncActionToken: IMqttToken?) = finish(true)
        override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) = finish(false)
    }

    companion object {
        private const val PING_TIMEOUT_MS = 30_000L
        /** Outlasts the timeout, so the CPU is still up when it fires. */
        private const val PING_WAKE_MS = PING_TIMEOUT_MS + 5_000
        private val LOCK = Any()
        @Volatile var current: AlarmPingSender? = null
    }
}

/** Not exported; only our own alarm reaches it. */
class PingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // In a fresh process (a vendor battery manager killed us) there is no sender: reconnect instead of dropping the chain.
        AlarmPingSender.current?.fire() ?: WakeReceiver.wake(ctx)
    }
}

/**
 * Target of every relay alarm (reconnect retries, connect deadline, broker trial end, pairing,
 * 6-hourly watchdog).
 * A broadcast, not a foreground-service start: Android 12+ may refuse to start a foreground
 * service from an inexact alarm in the background, while a receiver always runs.
 */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = wake(ctx)

    companion object {
        fun wake(ctx: Context) {
            Relay.check(ctx) // takes its own wake lock immediately
            RelayService.keepRunning(ctx)
        }

        fun pendingIntent(ctx: Context, slot: Int): PendingIntent = PendingIntent.getBroadcast(
            ctx, slot, Intent(ctx, WakeReceiver::class.java).setAction("dev.smsrelay.WAKE_$slot"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
