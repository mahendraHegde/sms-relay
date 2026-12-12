package dev.smsrelay

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.smsrelay.core.Allowlist
import dev.smsrelay.core.Heartbeat
import dev.smsrelay.core.Rules
import dev.smsrelay.core.CoreState
import dev.smsrelay.core.Keys
import dev.smsrelay.core.Pairing
import dev.smsrelay.core.PhoneCore
import dev.smsrelay.core.ProviderSms
import dev.smsrelay.core.StallBackoff
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Process-wide owner of the core and the MQTT connection. Every core call runs on [exec], one at a
 * time, so receivers, alarms and MQTT callbacks never race each other. Work posted to [exec] holds a
 * wake lock until it has run ([onExec]); nothing keeps the phone awake otherwise.
 */
object Relay {
    private const val TAG = "Relay"
    /** How long a new broker gets to prove the reader can reach us on it before we roll back. */
    private const val TRIAL_MS = 10 * 60_000L

    // One pending alarm per slot (see WakeReceiver.pendingIntent); slot 0 is RelayService's watchdog.
    private const val RETRY_ALARM = 1
    private const val TRIAL_ALARM = 2
    private const val PAIR_ALARM = 3
    private const val CONNECT_ALARM = 4
    private const val JOURNAL_ALARM = 5
    /** Largest envelope plus framing; reader commands are far smaller. (MqttLimitStream refuses packets over 80 KiB.) */
    private const val MAX_DOWN_BYTES = 70 * 1024
    private const val MAX_QUEUED_CMDS = 32
    private val queuedCmds = java.util.concurrent.atomic.AtomicInteger()

    val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relay") }
    /** Saving incoming SMS to the provider never waits behind relay work (broadcasts have a deadline). */
    val smsExec = Executors.newSingleThreadExecutor { r -> Thread(r, "sms-save") }

    @Volatile private var db: Db? = null
    private val heartbeats = HashMap<String, Heartbeat>()
    /** Survives core rebuilds so hello replays stay rejected (see CoreState). */
    private val coreState = CoreState()
    /** After a failed attempt or a drop, don't reconnect before this (elapsedRealtime), see backoff. */
    private var retryNotBefore = 0L
    /** When the last connect attempt started (elapsedRealtime). */
    private var lastAttemptAt = Long.MIN_VALUE / 2
    private var lastBackoffMs = 0L
    /**
     * A fresh reason to try (new network, internet back, the user; not an SMS, see saveIncoming)
     * arrived while an attempt was in flight: if that attempt fails, try once more at once instead of
     * taking a backoff step.
     */
    private var retryOnFail = false
    /** Waits after publishes stall on connection after connection (survives rebuilds; reset with the broker). */
    private val stalls = StallBackoff()
    /** After an unexpected failure (database, keystore) in the connect path: keep the alarm chain alive. */
    private const val FAILURE_RETRY_MS = 5 * 60_000L
    /** Pairing announcements so far; the re-announce chain slows down after half an hour. */
    private var announces = 0
    private val journalLock = Any()
    private var core: PhoneCore? = null
    @Volatile private var mqtt: MqttTransport? = null
    /** Network kind ("wifi"/"cell"/"other") the current connection was made on. */
    private var connectedOn: String? = null
    private val startedAt = SystemClock.elapsedRealtime()

    @Volatile var lastError: String? = null
        private set

    fun connected(): Boolean = mqtt?.isConnected() == true

    fun queueSize(): Int = runCatching { db?.unackedCount() ?: 0 }.getOrDefault(0)

    fun confirmed(): Boolean = db?.getMeta(PhoneCore.META_CONFIRMED) == "1"

    @Synchronized
    private fun database(ctx: Context): Db = db ?: Db(ctx.applicationContext).also { db = it }

    /** Run [block] on [exec] with the CPU held awake until it has run (at most [capMs]). */
    private fun onExec(ctx: Context, capMs: Long, tag: String, block: () -> Unit) {
        val w = Power.awake(ctx, capMs, tag)
        exec.execute {
            try {
                block()
            } catch (t: Throwable) {
                fail(tag, t)
            } finally {
                Power.release(w)
            }
        }
    }

    // ---- entry points ----

    /**
     * From the SMS_DELIVER receiver: journal the message first (our own database), then put it in the
     * SMS provider, then relay it. If the provider write fails, check() retries the journal entry,
     * so an SMS taken from the system is never lost.
     */
    fun saveIncoming(ctx: Context, address: String, body: String, dateSent: Long, subId: Int) {
        val database = database(ctx)
        val date = System.currentTimeMillis()
        val saved = synchronized(journalLock) {
            val jid = database.journal(address, body, date, dateSent, subId)
            val s = runCatching { AndroidSmsStore(ctx).insertIncoming(address, body, date, dateSent, subId) }
                .onFailure { fail("save", it) }.getOrNull()
                // Kept in the journal; retried by check() (paired or not), starting a minute from now.
                ?: return wakeCheckIn(ctx, JOURNAL_ALARM, 60_000)
            database.unjournal(jid)
            s
        }
        runCatching { dev.smsrelay.ui.Notifier.incoming(ctx, saved) }
        onExec(ctx, 10_000, "sms") {
            ensure(ctx)?.onRow(saved)
            if (connected()) {
                // Connected, but nothing heard for minutes: the path may have died silently (a NAT
                // dropped it). Find out now, not at the next keep-alive ping up to an hour away.
                mqtt?.probeIfQuiet()
            } else {
                // Only within its rate limit may an SMS skip a backoff (now), including the one a hung
                // attempt takes when replaced, and never does it line up a retry behind an attempt in
                // flight (retryOnFail). Otherwise it just runs the check that was due anyway.
                val due = Heartbeat.smsMayRetry(SystemClock.elapsedRealtime() - lastAttemptAt, lastBackoffMs)
                if (due || backoffOver()) checkNow(ctx, now = due, retryIfFails = false)
            }
        }
    }

    /** A row we wrote in the provider (a message sent or failed, a draft saved): relay it. */
    fun rowChanged(ctx: Context, providerId: Long) = onExec(ctx, 10_000, "row") {
        val row = AndroidSmsStore(ctx).query(providerId) ?: return@onExec
        ensure(ctx)?.onRow(row)
    }

    /** Rows deleted through the phone's own messaging UI (or drafts replaced/sent). */
    fun rowsDeleted(ctx: Context, providerIds: List<Long>) = onExec(ctx, 10_000, "deleted") {
        ensure(ctx)?.onLocalDelete(providerIds)
    }

    /** Service start, watchdog and retry alarms: reconnect if needed and re-check the provider. */
    fun check(ctx: Context) = onExec(ctx, 30_000, "check") { checkNow(ctx) }

    /**
     * "Restart relay" in setup: try now, whatever the backoff says (it can be 30 minutes after repeated
     * failures), from a fresh transport unless connected or an attempt is in flight.
     */
    fun restart(ctx: Context) = onExec(ctx, 30_000, "restart") { checkNow(ctx, now = true) }

    /**
     * The default network changed. Moved to Wi-Fi or mobile data while connected over the other one:
     * move the connection over (a Wi-Fi that lost internet can leave a socket that looks connected
     * until the next keep-alive, up to an hour away).
     */
    fun networkChanged(ctx: Context) = onExec(ctx, 30_000, "network") {
        // A new network is worth trying at once, whatever the backoff says.
        val kind = networkKind(ctx)
        // Connected or still connecting over the other one: move over now (an attempt on a dying Wi-Fi
        // would otherwise fail later and back off while the new network sits unused).
        val live = connected() || mqtt?.connectingNow() == true
        if (live && connectedOn != kind && (kind == "wifi" || kind == "cell")) rebuild(ctx) else checkNow(ctx, now = true)
    }

    /**
     * Internet validated on the same network. Retry now if not connected. With [replaceLive] (an
     * outage-and-back, not the first validation after joining), also replace a connection that looks
     * alive: it may have lived through the outage and carry nothing (NAT state lost). At most once per
     * 5 minutes, so a network whose validation flaps cannot force a reconnect on every flap.
     */
    fun internetBack(ctx: Context, replaceLive: Boolean) = onExec(ctx, 30_000, "internet") {
        val now = SystemClock.elapsedRealtime()
        val rebuilt = replaceLive && connected() && now - lastInternetRebuild >= INTERNET_REBUILD_GAP_MS
        if (rebuilt) {
            lastInternetRebuild = now
            rebuild(ctx)
        }
        // The attempt rebuild just started is this event's answer, not one it arrived during.
        checkNow(ctx, now = true, retryIfFails = !rebuilt)
    }

    private var lastInternetRebuild = -INTERNET_REBUILD_GAP_MS
    private const val INTERNET_REBUILD_GAP_MS = 5 * 60_000L
    private val CONNECTION_ERRORS = setOf("connect", "subscribe", "lost", "ping", "stalled")

    /** Forwarding screen (behind the screen lock): current rules and allowlist. */
    fun forwarding(ctx: Context, done: (Rules.RuleSet?, List<Allowlist.Entry>) -> Unit) = exec.execute {
        val c = runCatching { ensure(ctx) }.getOrNull()
        done(c?.rules(), c?.allowlist().orEmpty())
    }

    fun proposeNumber(ctx: Context, number: String, done: (Boolean) -> Unit) = exec.execute {
        done(runCatching { ensure(ctx)?.proposeNumber(number) == true }.getOrDefault(false))
    }

    fun removeNumber(ctx: Context, number: String, done: () -> Unit) = exec.execute {
        runCatching { ensure(ctx)?.removeNumber(number) }
        done()
    }

    /** The user tapped "fingerprint matches" on the phone. */
    fun confirmPairing(ctx: Context, done: (Throwable?) -> Unit) = exec.execute {
        done(runCatching { (ensure(ctx) ?: error("not paired")).confirmPairing() }.exceptionOrNull())
    }

    fun repair(ctx: Context, code: String?, done: (Throwable?) -> Unit) = exec.execute {
        val r = runCatching {
            if (code != null) Pairing.parse(code) // validate before touching anything
            dropTransport()
            stalls.reset()
            val database = database(ctx)
            database.wipe()
            heartbeats.clear() // their state lived in the wiped table
            Secrets.get(ctx).setPairing(code)
            if (code != null) {
                database.setMeta(PhoneCore.META_PAIRED_AT, System.currentTimeMillis().toString())
                announces = 0
                wakeCheckIn(ctx, PAIR_ALARM, 60_000) // start the announce chain now, not at the next watchdog
            }
        }
        done(r.exceptionOrNull())
    }

    // ---- internals (all on exec) ----

    /**
     * Reconnect if needed, then reconcile. [now]: the caller has a fresh reason to try (a new network,
     * internet back, an SMS, the user), so skip the backoff, including the one a hung attempt would add.
     */
    private fun checkNow(ctx: Context, now: Boolean = false, retryIfFails: Boolean = now) {
        if (now) {
            retryNotBefore = 0
            // An attempt already under way gets this reason only if it succeeds; see retryOnFail.
            if (retryIfFails && mqtt?.connectingNow() == true) retryOnFail = true
        }
        // Connecting comes first and on its own: nothing in reconcile may keep the phone offline,
        // because being reachable is what lets the reader see and fix problems.
        val c = runCatching {
            val secrets = Secrets.get(ctx)
            if (secrets.candidate != null && System.currentTimeMillis() >= secrets.candidateDeadline) {
                // The reader never showed up on the new broker: go back to the one that worked, and
                // forget the move so a replay of it cannot push us there again. Forget it first: if
                // we die in between, a stale marker is harmless, a stale candidate is not.
                database(ctx).setMeta(PhoneCore.META_LAST_REBROKER, "")
                secrets.dropCandidate()
                stalls.reset()
                rebuild(ctx)
            }
            val t = mqtt
            val hung = t?.stuckReason()
            if (t != null && hung != null) {
                // A hung attempt counts as a failure: drop it and back off like any other (unless [now]
                // or a fresh reason arrived while it hung, see retryOnFail).
                val tryAgainNow = now || retryOnFail
                dropTransport()
                // After close(): closing fails the pending tokens, whose callbacks would overwrite it.
                lastError = "$hung: timed out"
                val hb = heartbeat(ctx, connectedOn ?: networkKind(ctx))
                hb.onConnectFailed() // a hang right after a climb may be the broker refusing it
                if (!tryAgainNow) backOff(ctx, hb.nextRetryMs())
            } else if (t != null && t.silentTooLong()) {
                // Connected on paper, but the broker has been silent past its own deadline: the pings
                // stopped or went unanswered without anyone noticing. Start over.
                rebuild(ctx)
                lastError = "lost: no traffic"
            }
            if (backoffOver()) {
                // Not connected and no attempt in flight: start from a fresh transport, so keep-alive,
                // battery mode and network kind match the network we are on now.
                val cur = mqtt
                if (cur != null && !cur.isConnected() && !cur.connectingNow()) rebuild(ctx) else ensure(ctx)?.also { connect(ctx) }
            }
            // Connected but the subscribe has not been confirmed: look again shortly.
            if (mqtt?.awaitingSubscribe() == true) wakeCheckIn(ctx, CONNECT_ALARM, 40_000)
            // A replaced connection may have taken the shared ping alarm: make sure ours is armed.
            if (connected()) mqtt?.keepPinging()
            core
        }.onFailure {
            fail("connect", it)
            backOff(ctx, FAILURE_RETRY_MS) // keep the alarm chain alive; don't wait for the watchdog
        }.getOrNull()
        // The inbox comes first, paired or not: a journaled SMS must reach the provider either way.
        runCatching { drainJournal(ctx, c) }.onFailure { fail("journal", it) }
        if (c == null) return
        runCatching {
            c.reconcile()
            if (connected()) {
                c.flush(onlyNew = true) // re-sends only on a live reader's hello
                // Setup only: until the reader has spoken, re-announce our keys (every minute for half
                // an hour, then every 15 minutes).
                if (c.announceIfNeeded()) wakeCheckIn(ctx, PAIR_ALARM, if (++announces <= 30) 60_000 else 15 * 60_000L)
            }
        }.onFailure { fail("reconcile", it) }
    }

    /** Retry journaled SMS that did not reach the provider. */
    private fun drainJournal(ctx: Context, c: PhoneCore?) {
        val database = database(ctx)
        val store = AndroidSmsStore(ctx)
        val pending = database.journaled()
        var left = 0
        for (j in pending) {
            // Same lock as saveIncoming: find-then-insert must not run twice for one SMS.
            val saved = runCatching {
                synchronized(journalLock) {
                    store.insertIncoming(j.address, j.body, j.date, j.dateSent, j.subId)?.also { database.unjournal(j.id) }
                }
            }.onFailure { fail("journal", it) }.getOrNull()
            if (saved == null) {
                left++
                continue
            }
            c?.onRow(saved)
            runCatching { dev.smsrelay.ui.Notifier.incoming(ctx, saved) }
        }
        // Provider still refusing (e.g. storage full): try again, less often each time (5, 15, 60 min).
        journalRetries = if (left > 0) journalRetries + 1 else 0
        if (left > 0) wakeCheckIn(ctx, JOURNAL_ALARM, JOURNAL_RETRY_MS[minOf(journalRetries, JOURNAL_RETRY_MS.size) - 1])
    }

    private var journalRetries = 0
    private val JOURNAL_RETRY_MS = longArrayOf(5 * 60_000L, 15 * 60_000L, 60 * 60_000L)

    private fun connect(ctx: Context) {
        // DNS, TCP, TLS, CONNECT. The alarm is only a deadline check for an attempt that hangs: if the
        // attempt fails normally, the backoff (retryNotBefore) stops that check from reconnecting.
        if (mqtt?.connectIfNeeded(Power.awake(ctx, STUCK_CONNECT_MS + 10_000, "connect")) == true) {
            lastAttemptAt = SystemClock.elapsedRealtime()
            wakeCheckIn(ctx, CONNECT_ALARM, STUCK_CONNECT_MS + 10_000)
        }
    }

    private fun backoffOver() = SystemClock.elapsedRealtime() >= retryNotBefore

    /** Wait [ms] before the next attempt; the RETRY alarm fires then. */
    private fun backOff(ctx: Context, ms: Long) {
        lastBackoffMs = ms
        retryNotBefore = SystemClock.elapsedRealtime() + ms
        wakeCheckIn(ctx, RETRY_ALARM, ms)
    }

    /**
     * Close the current connection and forget it and its core. A pending reason to retry
     * (retryOnFail) belonged to it: whatever comes next is the answer to it.
     */
    private fun dropTransport() {
        mqtt?.close()
        mqtt = null
        core = null
        retryOnFail = false
    }

    /** Drop the current connection and core and build them again from the active pairing. */
    private fun rebuild(ctx: Context) {
        dropTransport()
        // Callers outside checkNow have no other net: without this a failure here (database,
        // keystore) would leave no transport and no alarm until the 6-hourly watchdog.
        runCatching {
            ensure(ctx)
            connect(ctx)
        }.onFailure {
            fail("connect", it)
            backOff(ctx, FAILURE_RETRY_MS)
        }
    }

    private fun heartbeat(ctx: Context, kind: String): Heartbeat =
        heartbeats.getOrPut(kind) { Heartbeat(database(ctx), kind) }

    /** Build the core and transport for the active pairing (candidate broker while on trial). */
    private fun ensure(ctx: Context): PhoneCore? {
        core?.let { return it }
        val appCtx = ctx.applicationContext
        val secrets = Secrets.get(appCtx)
        val now = System.currentTimeMillis()
        // activePairing() returns the candidate exactly when this is true.
        val onTrial = secrets.candidate != null && now < secrets.candidateDeadline
        val pairing = secrets.activePairing(now) ?: return null
        val database = database(appCtx)
        val kind = networkKind(appCtx)
        // NAT timeouts differ between Wi-Fi and the carrier: each learns its own keep-alive.
        val hb = heartbeat(appCtx, kind)
        // Without the battery-optimisation exemption, Doze (unplugged) holds our alarms for ~9-15
        // minutes, so a short keep-alive would just get us dropped: use a Doze-compatible one and don't
        // let Heartbeat learn from it. With the exemption, alarms and network run normally on battery.
        val onBattery = !charging(appCtx) &&
            !appCtx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(appCtx.packageName)
        val keepAlive = if (onBattery) maxOf(hb.keepAliveSec(), Heartbeat.BATTERY_SEC) else hb.keepAliveSec()
        val transport = MqttTransport(appCtx, pairing, secrets.clientId, keepAlive, exec)
        val keys = Keys(secrets.phoneSig, secrets.phoneEnc, pairing.readerSigPub, pairing.readerEncPub)
        val c = PhoneCore(keys, AndroidSmsStore(appCtx), database, transport, { status(appCtx) }, state = coreState,
            smsOut = { to, text -> SmsSender.sendForId(appCtx, to, text) }, nameOf = { Contacts.nameOf(appCtx, it) }, onRebroker = { code, moveCmd ->
            // Give the "ok" result a moment to leave on the current broker, then switch.
            val w = Power.awake(appCtx, 10_000, "rebroker")
            exec.schedule({
                try {
                    startTrial(appCtx, code, moveCmd)
                } catch (t: Throwable) {
                    fail("rebroker", t)
                } finally {
                    Power.release(w)
                }
            }, 3, TimeUnit.SECONDS)
        })
        mqtt = transport
        core = c
        connectedOn = kind
        // Alarms do not survive a reboot: make sure a running broker trial still ends on time.
        if (onTrial) wakeCheckIn(appCtx, TRIAL_ALARM, secrets.candidateDeadline - now + 5_000)
        fun current() = mqtt === transport
        /** Relay saw this connection up (onConnected ran): only then can Heartbeat learn from its loss. */
        var seenUp = false

        // A replaced connection's late failures are not news. (Failures from inside close() still
        // count, since mqtt is cleared after it: the callers that close set lastError afterwards.)
        transport.onError = { if (current()) lastError = it }
        transport.onConnected = { w ->
            exec.execute {
                try {
                    // Still up: Paho can deliver the SUBACK alongside the loss, so this may run after
                    // onLost/onConnectFailed already armed the retry. Cancelling it then would leave a
                    // dead connection with nothing scheduled. (Paho marks itself disconnected before
                    // reporting a loss, so a loss handled first is always seen here.)
                    if (current() && transport.isConnected()) {
                        seenUp = true
                        retryNotBefore = 0
                        retryOnFail = false
                        // Clear only connection errors; a journal or reconcile failure stays visible.
                        if (lastError?.substringBefore(':') in CONNECTION_ERRORS) lastError = null
                        cancelCheckIn(appCtx, CONNECT_ALARM) // resolved: no deadline check needed
                        cancelCheckIn(appCtx, RETRY_ALARM) // an early recovery: the pending retry would only wake us
                        hb.onConnected()
                        c.onConnected() // announces once if pairing is unfinished
                        // ...and keep announcing until the reader has spoken (after a reboot mid-setup
                        // nothing else would restart the chain).
                        if (c.needsAnnounce()) wakeCheckIn(appCtx, PAIR_ALARM, 60_000)
                    }
                } catch (t: Throwable) {
                    fail("connected", t)
                } finally {
                    Power.release(w)
                }
            }
        }
        transport.onPing = { ok ->
            onExec(appCtx, 10_000, "ping") {
                if (!current()) return@onExec
                if (!ok) {
                    // Unanswered ping: the path is dead (often a NAT that dropped us). Start over.
                    if (!onBattery) hb.onLost()
                    rebuild(appCtx)
                    lastError = "ping: no answer"
                } else if (hb.onPingOk(learn = !onBattery)) {
                    rebuild(appCtx) // reconnect with the next, longer keep-alive
                }
            }
        }
        transport.onProbe = { ok ->
            if (!ok) onExec(appCtx, 10_000, "probe") {
                if (!current()) return@onExec
                // Unlike a scheduled ping this says nothing about the keep-alive interval (the path
                // had not been idle that long), so Heartbeat does not learn from it.
                rebuild(appCtx)
                lastError = "ping: no answer"
            }
        }
        transport.onLost = {
            onExec(appCtx, 5_000, "lost") {
                if (current()) {
                    // A drop caused by the network itself changing (router died, Wi-Fi to mobile) says
                    // nothing about this network's NAT timeout: don't learn from it. Nor from a connection
                    // we never saw up: Heartbeat would judge it by the previous connection's state.
                    if (!onBattery && seenUp && networkKind(appCtx) == kind) hb.onLost()
                    backOff(appCtx, hb.nextRetryMs())
                }
            }
        }
        transport.onConnectFailed = {
            onExec(appCtx, 5_000, "retry") {
                if (current()) {
                    cancelCheckIn(appCtx, CONNECT_ALARM)
                    hb.onConnectFailed()
                    if (retryOnFail) {
                        // At most one extra attempt per real event, never a loop: rebuild clears the flag.
                        retryNotBefore = 0
                        rebuild(appCtx)
                    } else {
                        backOff(appCtx, hb.nextRetryMs())
                    }
                }
            }
        }
        transport.onAcked = { stalls.onAck() } // acks work (on any connection): the next stall is a first one
        // A publish was not acknowledged: the connection is dead even though TCP thinks not.
        transport.onStalled = {
            onExec(appCtx, 10_000, "stalled") {
                if (!current()) return@onExec
                val waitMs = stalls.onStall()
                if (waitMs == 0L) {
                    rebuild(appCtx)
                } else {
                    dropTransport()
                    lastError = "stalled: no acks"
                    backOff(appCtx, waitMs)
                }
            }
        }
        transport.onMessage = onMessage@{ bytes ->
            // Admission before any wake lock or queueing: anyone who can publish to our topic could
            // otherwise pile up unsigned garbage. Commands are small and few; drop what cannot be one.
            if (bytes.size > MAX_DOWN_BYTES || queuedCmds.get() >= MAX_QUEUED_CMDS) return@onMessage
            queuedCmds.incrementAndGet()
            onExec(appCtx, 10_000, "cmd") {
                queuedCmds.decrementAndGet()
                if (!current()) return@onExec // queued by a connection we have since replaced
                // Commit a trial broker only when the reader says it has received our status here and
                // names this move: both directions work, and a command replayed from the old broker
                // cannot carry that (the reader adds it only after hearing us here).
                val msg = c.onDown(bytes)
                // Only a fresh hello proves the path: junk from anyone who can publish to our topic, or
                // a command the broker replays, could otherwise keep the retry backoff at one minute.
                if (PhoneCore.provesPath(msg)) hb.onTraffic()
                val s = Secrets.get(appCtx)
                if (onTrial && core === c && s.candidate != null && PhoneCore.confirmsMove(msg, s.candidateCmd)) {
                    s.commitCandidate()
                }
            }
        }
        return c
    }

    private fun startTrial(ctx: Context, code: String, moveCmd: String) {
        val secrets = Secrets.get(ctx)
        val target = Pairing.parse(code)
        val current = secrets.pairing ?: return // unpaired meanwhile
        // Re-paired meanwhile with a different reader: this move belongs to the old one.
        if (!target.readerSigPub.contentEquals(current.readerSigPub) || !target.readerEncPub.contentEquals(current.readerEncPub)) return
        val cand = secrets.candidate
        if (cand != null && cand.sameBroker(target)) return // already on trial there
        if (cand == null && current.sameBroker(target)) return // already there
        secrets.setCandidate(code, System.currentTimeMillis() + TRIAL_MS, moveCmd)
        stalls.reset()
        rebuild(ctx)
        // An alarm, not an executor timer: executor time stops while the CPU sleeps.
        wakeCheckIn(ctx, TRIAL_ALARM, TRIAL_MS + 5_000)
    }

    /** Run check() after [ms] even if the phone is asleep. Each [slot] is one pending alarm. */
    private fun wakeCheckIn(ctx: Context, slot: Int, ms: Long) {
        Power.alarm(ctx, SystemClock.elapsedRealtime() + ms, WakeReceiver.pendingIntent(ctx, slot))
    }

    private fun cancelCheckIn(ctx: Context, slot: Int) {
        ctx.getSystemService(android.app.AlarmManager::class.java).cancel(WakeReceiver.pendingIntent(ctx, slot))
    }

    private fun networkKind(ctx: Context): String {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "other"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            else -> "other"
        }
    }

    private fun battery(ctx: Context): Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun charging(ctx: Context): Boolean = (battery(ctx)?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    private fun fail(where: String, t: Throwable) {
        lastError = "$where: ${t.javaClass.simpleName}"
        Log.w(TAG, "$where failed: ${t.javaClass.simpleName}") // never log message content
    }

    private fun status(ctx: Context): JSONObject {
        val bat = battery(ctx)
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return JSONObject()
            .put("bat", if (level >= 0) level * 100 / scale else -1)
            .put("chg", charging(ctx))
            .put("role", ctx.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_SMS) == true)
            // Without the battery exemption, Doze cuts the relay off while the phone is unplugged.
            .put("doze", ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName))
            .put("net", connectedOn)
            .put("up", (SystemClock.elapsedRealtime() - startedAt) / 1000)
            .put("err", lastError ?: "")
            .put("ver", BuildConfig.VERSION_NAME)
    }
}
