package dev.smsrelay

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.smsrelay.core.MqttLimitStream
import dev.smsrelay.core.Pairing
import dev.smsrelay.core.Transport
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.MqttPingSender
import org.eclipse.paho.client.mqttv3.internal.HighResolutionTimer
import org.eclipse.paho.client.mqttv3.internal.NetworkModule
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.io.InputStream
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocketFactory

/**
 * One MQTT/TLS connection to the broker. Callbacks are plain events; Relay decides what they mean.
 * Every piece of network work holds a wake lock only until it completes (with a timeout as a cap).
 */
const val STUCK_CONNECT_MS = 90_000L
private const val STALL_MS = 20_000L
/** An SMS arriving after this long without a packet from the broker probes the path (see probeIfQuiet). */
private const val QUIET_MS = 3 * 60_000L

class MqttTransport(
    context: Context,
    private val p: Pairing,
    clientId: String,
    private val keepAliveSec: Int,
    private val exec: ScheduledExecutorService,
) : Transport {
    private val ctx = context.applicationContext

    /** Subscribed and ready; [done] must be released once the follow-up work has run. */
    var onConnected: (done: PowerManager.WakeLock) -> Unit = { Power.release(it) }
    var onMessage: (ByteArray) -> Unit = {}
    var onPing: (Boolean) -> Unit = {}
    /** Outcome of an unscheduled ping (probeIfQuiet). */
    var onProbe: (Boolean) -> Unit = {}
    var onLost: () -> Unit = {}
    var onConnectFailed: () -> Unit = {}
    var onStalled: () -> Unit = {}
    /** The broker acknowledged a publish. */
    var onAcked: () -> Unit = {}
    var onError: (String) -> Unit = {}

    private val connecting = AtomicBoolean(false)
    /**
     * A transport connects once (failureReported and connectLock rely on it); a later attempt uses a new
     * one. Without this, a check that saw us connected just before a drop could start a second
     * connection on the same client, whose own loss would then go unreported and leave nothing scheduled.
     */
    private val started = AtomicBoolean(false)
    @Volatile private var connectingSince = 0L
    /** The attempt's wake lock, so a drop can end an attempt whose completion Paho never delivers. */
    @Volatile private var connectLock: PowerManager.WakeLock? = null
    @Volatile private var connectedAt = 0L
    @Volatile private var subscribed = false
    /** When the last packet arrived from the broker (elapsedRealtime). */
    @Volatile private var lastInboundAt = 0L
    /**
     * One failure report per transport (each connects once): a subscribe that fails because the link
     * dropped also ends in connectionLost, and two reports would take two steps up the retry backoff.
     */
    private val failureReported = AtomicBoolean(false)
    private val stallCheckPending = AtomicBoolean(false)
    /** This connection has reported a stall: acks still trickling in came too late to count (onAcked). */
    @Volatile private var stalled = false
    /** Publishes not yet acknowledged or failed, and when one last made progress (sent into an idle queue, or acked). */
    private val unacked = AtomicInteger()
    @Volatile private var progressAt = 0L
    /** Keeps the CPU up for the armed stall check, only while publishes are waiting (see watchForStall). */
    @Volatile private var stallWake: PowerManager.WakeLock? = null

    private val pinger = AlarmPingSender(ctx, exec, { onPing(it) }, { onProbe(it) })

    private val client = LimitedClient(
        "ssl://${p.host}:${p.port}", clientId, pinger,
        // Paho's default clock (System.nanoTime) stops while the CPU sleeps, so on a sleeping phone it
        // would never think a ping is due and the broker would drop us. This one keeps counting.
        HighResolutionTimer { SystemClock.elapsedRealtimeNanos() },
        p.downTopic.toByteArray(Charsets.UTF_8),
    ) { lastInboundAt = SystemClock.elapsedRealtime() }

    /** Paho client whose incoming stream refuses oversized or malformed packets before Paho parses them (see MqttLimitStream). */
    private class LimitedClient(
        uri: String,
        id: String,
        ping: MqttPingSender,
        timer: HighResolutionTimer,
        private val topic: ByteArray,
        private val onPacket: () -> Unit,
    ) : MqttAsyncClient(uri, id, MemoryPersistence(), ping, null, timer) {
        override fun createNetworkModules(address: String, options: MqttConnectOptions): Array<NetworkModule> =
            super.createNetworkModules(address, options).map { m ->
                object : NetworkModule by m {
                    // The publish rate on the clock that keeps counting while the CPU sleeps (see above).
                    override fun getInputStream(): InputStream =
                        MqttLimitStream(m.inputStream, topic = topic, nowMs = { SystemClock.elapsedRealtime() }, onPacket = onPacket)
                }
            }.toTypedArray()
    }

    private val opts = MqttConnectOptions().apply {
        userName = p.username
        password = p.password.toCharArray()
        isCleanSession = true
        // Paho's default tries 3.1.1 and then 3.1 on any failure, our own close() included: every failed
        // attempt cost two handshakes, and a closed transport could come back to life as a 3.1 client
        // and kick the live connection off the broker (same client id).
        mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
        // Reconnects are driven by alarms (Relay): Paho's own timer stops while asleep.
        isAutomaticReconnect = false
        keepAliveInterval = keepAliveSec // adaptive, see Heartbeat
        connectionTimeout = 30
        maxInflight = 500
        socketFactory = SSLSocketFactory.getDefault()
        isHttpsHostnameVerificationEnabled = true
    }

    init {
        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                connecting.set(false)
                connectedAt = SystemClock.elapsedRealtime()
                subscribed = false
                val w = Power.awake(ctx, 15_000, "connected")
                // Never block inside a Paho callback; subscribe asynchronously.
                try {
                    client.subscribe(p.downTopic, 1, null, object : IMqttActionListener {
                        override fun onSuccess(asyncActionToken: IMqttToken?) {
                            // A SUBACK can carry 0x80 (refused, e.g. the broker's ACL): that is a failure.
                            if (asyncActionToken?.grantedQos?.any { it == 0x80 } == true) return onFailure(asyncActionToken, null)
                            subscribed = true
                            onConnected(w)
                        }
                        override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) =
                            subscribeFailed(w, exception?.let(::why) ?: "refused by broker")
                    })
                } catch (e: Exception) {
                    subscribeFailed(w, why(e))
                }
            }

            override fun connectionLost(cause: Throwable?) {
                Log.w("MqttTransport", "connection lost: ${why(cause)}")
                onError("lost: ${why(cause)}")
                // Paho reports a loss only once connected, so the attempt is over. Lost right after
                // CONNACK, Paho can drop the attempt's completion (neither connectComplete nor our
                // listener runs): it would look in flight, holding its wake lock, until the 90 s
                // deadline, and every check until then would wait for it instead of starting afresh.
                if (connecting.getAndSet(false)) connectLock?.let(Power::release)
                // Lost before the subscribe was confirmed: Relay never saw this connection up, so it is
                // a failed attempt (whose Heartbeat bookkeeping differs), not a drop of a live one.
                if (failureReported.compareAndSet(false, true)) if (subscribed) onLost() else onConnectFailed()
            }

            override fun messageArrived(topic: String?, message: MqttMessage) {
                if (topic == p.downTopic) onMessage(message.payload)
            }

            override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
        })
    }

    fun isConnected() = client.isConnected

    /**
     * Paho 1.2.5 has no deadline for CONNACK or SUBACK: a broker that completes TLS and then goes
     * silent would leave us "connecting" (or connected but unsubscribed) forever. Relay rebuilds
     * the transport when this says the attempt is hopeless.
     */
    fun stuck(): Boolean = stuckReason() != null

    /** Which phase hung ("connect" or "subscribe"), or null if nothing is stuck. */
    fun stuckReason(): String? {
        val now = SystemClock.elapsedRealtime()
        // Paho allows connectionTimeout (30 s) for TCP and again for TLS, plus DNS: a slow attempt on a
        // poor link can legitimately take ~70 s, so only call it hopeless after 90 s.
        return when {
            connecting.get() && now - connectingSince > STUCK_CONNECT_MS -> "connect"
            client.isConnected && !subscribed && now - connectedAt > 30_000 -> "subscribe"
            else -> null
        }
    }

    /** Connected, subscribe not confirmed yet (and not yet given up on). */
    fun awaitingSubscribe(): Boolean = client.isConnected && !subscribed && !stuck()

    /** A connect is in flight and still within its deadline. */
    fun connectingNow(): Boolean = connecting.get() && !stuck()

    /** How long the broker has been silent on this connection (ms); 0 unless connected and subscribed. */
    private fun silentForMs(): Long =
        if (!client.isConnected || !subscribed) 0 else SystemClock.elapsedRealtime() - maxOf(lastInboundAt, connectedAt)

    /**
     * Connected, yet nothing has arrived from the broker for longer than the broker itself waits
     * (1.5 keep-alives) plus a minute (more than the 30 s ping timeout): the pings stopped or go
     * unanswered, so the path is dead. A connection whose pings run on time hears a reply every
     * keep-alive and never gets here, so checking costs no needless reconnects; past the broker's
     * deadline it has dropped us anyway.
     */
    fun silentTooLong(): Boolean = silentForMs() > keepAliveSec * 1500L + 60_000

    /** Make sure this connection's pings are scheduled (another transport may have taken the shared alarm). */
    fun keepPinging() {
        if (client.isConnected) pinger.takeAlarm()
    }

    /**
     * An SMS arrived and nothing has come from the broker for [QUIET_MS]: ping now rather than at
     * the next keep-alive (up to an hour away), so a path that died silently is replaced while the
     * message is fresh. A healthy path answers within a second and then counts as heard from, so this
     * pings at most once per [QUIET_MS]. False if no probe was sent.
     */
    fun probeIfQuiet(): Boolean = silentForMs() >= QUIET_MS && pinger.probe()

    /**
     * Start connecting unless this transport has already started (once only, see [started]). Takes
     * ownership of [lock] and releases it when the attempt finishes; returns false (lock released) if
     * nothing was started.
     */
    fun connectIfNeeded(lock: PowerManager.WakeLock): Boolean {
        if (!started.compareAndSet(false, true)) {
            Power.release(lock)
            return false
        }
        connecting.set(true)
        connectingSince = SystemClock.elapsedRealtime()
        connectLock = lock
        return try {
            client.connect(opts, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) = Power.release(lock)
                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    connecting.set(false)
                    Power.release(lock)
                    onError("connect: ${why(exception)}")
                    // Retry later, backing off, without holding the CPU. Once only: a late failure
                    // after connectionLost already reported this attempt would take a second step.
                    if (failureReported.compareAndSet(false, true)) onConnectFailed()
                }
            })
            true
        } catch (e: Exception) {
            // Paho refused to start (e.g. still disconnecting): a failed attempt like any other, so the
            // retry alarm chain goes on instead of waiting for the next network change or watchdog.
            connecting.set(false)
            Power.release(lock)
            onError("connect: ${why(e)}")
            if (failureReported.compareAndSet(false, true)) onConnectFailed()
            false
        }
    }

    /** Queue an envelope; the CPU stays awake until the broker acknowledges it (or 25 s). */
    override fun publish(env: ByteArray, onDelivered: (() -> Unit)?): Boolean {
        if (!client.isConnected) return false
        val w = Power.awake(ctx, 25_000, "publish")
        val settled = AtomicBoolean(false)
        fun settle(acked: Boolean) {
            if (!settled.compareAndSet(false, true)) return
            if (acked) {
                progressAt = SystemClock.elapsedRealtime()
                // The stalled publish's own ack can still arrive while close() waits for it: counted,
                // it would reset the stall backoff on a link whose acks always come just too late.
                if (!stalled) onAcked()
            }
            // Nothing left waiting: the armed stall check has nothing to watch, so let the CPU sleep.
            if (unacked.decrementAndGet() == 0) stallWake?.let(Power::release)
        }
        // Into an idle queue: the clock for "no progress" starts now.
        if (unacked.getAndIncrement() == 0) progressAt = SystemClock.elapsedRealtime()
        return try {
            client.publish(p.upTopic, env, 1, false, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {
                    settle(acked = true)
                    runCatching { onDelivered?.invoke() }
                    Power.release(w)
                }
                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    settle(acked = false)
                    Power.release(w)
                }
            })
            watchForStall()
            true
        } catch (e: Exception) {
            settle(acked = false)
            Power.release(w)
            false
        }
    }

    /**
     * Publishes are waiting and none has been acknowledged for 20 s: the connection is dead.
     * Measured from the last acknowledgement, not from the newest publish, so a long outbox flush on a
     * slow but working link (acks still arriving) is not mistaken for a stall and flushed again.
     * One timer at a time; it re-arms while acks keep coming, and ends once nothing is waiting.
     */
    private fun watchForStall(delayMs: Long = STALL_MS) {
        if (!stallCheckPending.compareAndSet(false, true)) return
        // Executor time stops while the CPU sleeps, and the publishes' own wake locks may have run out
        // by then (a late ack pushes the check past them): hold the CPU until this check has run, but
        // only while something is unacknowledged. The last ack releases it (settle); if it already came,
        // release now. (Whichever of the two runs second sees the other's write.)
        val w = Power.awake(ctx, delayMs + 5_000, "stall")
        stallWake = w
        if (unacked.get() == 0) Power.release(w)
        exec.schedule({
            try {
                stallCheckPending.set(false)
                if (unacked.get() == 0 || !client.isConnected) return@schedule
                val idle = SystemClock.elapsedRealtime() - progressAt
                if (idle < STALL_MS) {
                    watchForStall(STALL_MS - idle)
                } else {
                    stalled = true
                    onStalled()
                }
            } finally {
                Power.release(w)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    /**
     * Connected but not subscribed: useless, so hang up and report the attempt failed. The hang-up is
     * not done on Paho's callback thread, where Paho refuses to disconnect: left open, the next check
     * would find it stuck at "subscribe" and back off a second time instead of starting afresh.
     */
    private fun subscribeFailed(w: PowerManager.WakeLock, reason: String) {
        Power.release(w)
        onError("subscribe: $reason")
        exec.execute { runCatching { client.disconnectForcibly(1000, 1000) } }
        if (failureReported.compareAndSet(false, true)) onConnectFailed()
    }

    fun close() {
        runCatching { client.disconnectForcibly(1000, 1000) }
        runCatching { client.close() }
    }
}

/** Class names down the cause chain (TLS failures hide the useful one a level or two deeper). */
private fun causes(t: Throwable?): String =
    generateSequence(t) { it.cause }.take(3).joinToString(" < ") { it.javaClass.simpleName }

/**
 * A short reason for the status screen: Paho's reason code (e.g. 4 bad user name or password, 5 not
 * authorized, 32103 cannot reach the broker) and the underlying exception's class. Never the message
 * text, which can carry host names or addresses.
 */
private fun why(t: Throwable?): String = when (t) {
    null -> "unknown"
    is MqttException -> "reason ${t.reasonCode}" + causes(t.cause).let { if (it.isEmpty()) "" else " ($it)" }
    else -> causes(t).ifEmpty { "unknown" }
}
