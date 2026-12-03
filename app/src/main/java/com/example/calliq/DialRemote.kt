package com.example.calliq

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The panel runs this phone's power dialer (Unified support → Calls → Dialer).
 *
 * Every few seconds the phone asks dialer.php for orders and tells it what its power dialer is
 * doing. Hanging up ("end", and "shift" — this call is not getting through, go to the next person)
 * happens right here, so it works while the phone's own call screen is in front. Every order is also
 * queued for the app's screen ([CrmBridgeModule] fires "CallIQRemote"; JS takes the queue), which
 * starts, skips, pauses or stops the power dialer. "start" brings the app to the front first.
 *
 * Runs while [CallMonitorService] runs (and while the app is open). Asks every 4 s when a dialer or
 * a call is on, every 12 s otherwise.
 */
object DialRemote {
    private const val TAG = "DialRemote"
    private const val FAST_MS = 4_000L
    private const val SLOW_MS = 12_000L

    data class Cmd(val id: Int, val cmd: String, val listId: Int?, val number: String? = null, val sim: Int? = null, val body: String? = null)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var app: Context? = null
    private var users = 0

    /** What the app's power dialer is doing (JSON from JS), sent with every poll. */
    @Volatile var state: String = "{}"
    val pending = ConcurrentLinkedQueue<Cmd>()

    @Synchronized
    fun start(ctx: Context) {
        users++
        if (thread != null) return
        app = ctx.applicationContext
        val t = HandlerThread("DialRemote").also { it.start() }
        thread = t
        handler = Handler(t.looper).also { it.post(loop) }
    }

    @Synchronized
    fun stop() {
        users = maxOf(0, users - 1)
        if (users > 0) return
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null; handler = null
    }

    private val loop = object : Runnable {
        override fun run() {
            val ctx = app ?: return
            var fast = false
            try {
                fast = dialerOn() || callActive(ctx)
                poll(ctx)
            } catch (e: Throwable) {
                Log.d(TAG, "poll failed: ${e.message}")
            }
            handler?.postDelayed(this, if (fast) FAST_MS else SLOW_MS)
        }
    }

    private fun dialerOn() = try { JSONObject(state).optBoolean("on", false) } catch (_: Throwable) { false }

    private fun callActive(ctx: Context): Boolean = try {
        @Suppress("DEPRECATION")
        (ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager).callState != TelephonyManager.CALL_STATE_IDLE
    } catch (_: Throwable) { false }

    private fun poll(ctx: Context) {
        val body = JSONObject().apply {
            put("action", "poll")
            put("app_key", CallIqConfig.APP_KEY)
            put("device_id", CallIqConfig.deviceId(ctx))
            put("state", try { JSONObject(state) } catch (_: Throwable) { JSONObject() })
        }.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL(CallIqConfig.siblingEndpoint(ctx, "dialer.php")).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true
            connectTimeout = 8_000; readTimeout = 8_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setFixedLengthStreamingMode(body.size)
        }
        try {
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode !in 200..299) return
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONObject(text).optJSONObject("data")?.optJSONArray("cmds") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                handle(ctx, Cmd(o.optInt("id"), o.optString("cmd"), if (o.isNull("list_id")) null else o.optInt("list_id"),
                    if (o.isNull("number")) null else o.optString("number"),
                    if (o.isNull("sim")) null else o.optInt("sim"),
                    if (o.isNull("body")) null else o.optString("body")))
            }
        } finally {
            conn.disconnect()
        }
    }

    private const val RETRY = "retry:"

    /** Up to 20 minutes, then a few seconds more so the network has let go of the call. */
    private fun waitForCallEnd(ctx: Context) {
        val end = System.currentTimeMillis() + 20 * 60_000L
        var was = false
        while (callActive(ctx) && System.currentTimeMillis() < end) { was = true; Thread.sleep(3_000) }
        if (was) Thread.sleep(4_000)
    }

    private fun handle(ctx: Context, c: Cmd) {
        Log.d(TAG, "order from the panel: ${c.cmd}")
        // "Call back" in the panel: ring the number right here, whatever screen the phone is on.
        if (c.cmd == "call") { c.number?.let { placeCall(ctx, it, c.sim) }; return }
        // "Send SMS" in the panel: text the student from this phone's SIM, then say whether it went.
        // The network refuses texts on a SIM that is on a call (seen: code 101, network error 38),
        // so an order that arrives mid-call waits for the call to end (the panel is told), and a
        // "try again" answer is retried once. Its own thread: waiting must not hold up other orders.
        if (c.cmd == "sms") {
            Thread {
                var note: String? = null
                val err = if (c.number.isNullOrBlank() || c.body.isNullOrBlank()) "No number or message" else {
                    // Mid-call: try anyway; if the network refuses on that SIM, use the other SIM;
                    // only if both refuse, hold it until the call ends.
                    var e = sendSms(ctx, c.number, c.body, c.sim)
                    if (e != null && e.startsWith(RETRY) && callActive(ctx)) {
                        val other = when (c.sim) { 1 -> 2; 2 -> 1; else -> null }
                        if (other != null && SimResolver.infoForSlot(ctx, other) != null) {
                            Log.d(TAG, "SIM ${c.sim} refused mid-call; trying SIM $other")
                            if (sendSms(ctx, c.number, c.body, other) == null) { e = null; note = "Sent from SIM $other: SIM ${c.sim} was on a call" }
                        }
                        if (e != null) {
                            report(ctx, c.id, null, waiting = true)
                            waitForCallEnd(ctx)
                            e = sendSms(ctx, c.number, c.body, c.sim)
                            if (e == null) note = "Sent after the call ended"
                        }
                    } else if (e != null && e.startsWith(RETRY)) {
                        Thread.sleep(8_000)
                        e = sendSms(ctx, c.number, c.body, c.sim)
                    }
                    e?.removePrefix(RETRY)
                }
                report(ctx, c.id, err, note = note)
            }.start()
            return
        }
        if (c.cmd == "end" || c.cmd == "shift") hangUp(ctx)
        pending.add(c)
        if (c.cmd == "start") bringToFront(ctx)
        CrmBridgeModule.emitRemote()
    }

    /** Android 9+, with "answer phone calls" allowed. */
    fun hangUp(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT < 28 ||
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) false
        else {
            @Suppress("DEPRECATION")
            (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).endCall()
        }
    } catch (_: Throwable) { false }

    /**
     * Rings [number] through the phone's own dialer, on SIM [sim] (1 or 2) when given, so a
     * dual-SIM phone does not stop to ask which SIM. Not while another call is up.
     */
    fun placeCall(ctx: Context, number: String, sim: Int? = null): Boolean {
        if (callActive(ctx)) { Log.d(TAG, "call order ignored: already on a call"); return false }
        if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            Log.d(TAG, "call order ignored: no permission to make calls"); return false
        }
        val uri = Uri.fromParts("tel", number, null)
        val account = sim?.let { accountForSlot(ctx, it) }
        if (sim != null && account == null) Log.d(TAG, "SIM $sim not found; the phone picks the SIM")
        val extras = Bundle().apply { account?.let { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) } }
        return try {
            (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).placeCall(uri, extras)
            Log.d(TAG, "calling from the panel's order" + (if (account != null) " on SIM $sim" else ""))
            true
        } catch (e: Throwable) {
            try {
                ctx.startActivity(Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply {
                    account?.let { putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
                }); true
            } catch (e2: Throwable) { Log.d(TAG, "could not call: ${e2.message}"); false }
        }
    }

    /**
     * Texts [body] to [number] from SIM [sim] (1 or 2; the phone's default SMS SIM when not given or
     * not found). Waits up to 30 s for the radio to say it went. Answers null when sent, else why not.
     */
    fun sendSms(ctx: Context, number: String, body: String, sim: Int? = null): String? {
        if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return "SMS permission is off in the CallerIQ app on this phone"
        }
        return try {
            val subId = sim?.let { SimResolver.infoForSlot(ctx, it)?.subscriptionId }
            val sms: SmsManager = when {
                Build.VERSION.SDK_INT >= 31 -> ctx.getSystemService(SmsManager::class.java).let { m -> if (subId != null) m.createForSubscriptionId(subId) else m }
                subId != null -> @Suppress("DEPRECATION") SmsManager.getSmsManagerForSubscriptionId(subId)
                else -> @Suppress("DEPRECATION") SmsManager.getDefault()
            }
            val parts = sms.divideMessage(body)
            val action = "com.example.calliq.SMS_SENT." + System.nanoTime()
            val left = AtomicInteger(parts.size)
            var failure: String? = null
            val done = CountDownLatch(1)
            val rx = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    if (resultCode != Activity.RESULT_OK && failure == null) failure = when (resultCode) {
                        SmsManager.RESULT_ERROR_NO_SERVICE -> "No mobile signal on that SIM"
                        SmsManager.RESULT_ERROR_RADIO_OFF -> "The phone's mobile network is off"
                        SmsManager.RESULT_ERROR_NULL_PDU -> "The message could not be built"
                        101, 102, SmsManager.RESULT_ERROR_GENERIC_FAILURE -> RETRY + "The network did not take it (code $resultCode); try again in a minute"
                        else -> "The SIM could not send it (code $resultCode); check its SMS balance"
                    }
                    if (left.decrementAndGet() <= 0) done.countDown()
                }
            }
            val filter = IntentFilter(action)
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") ctx.registerReceiver(rx, filter)
            try {
                val sent = ArrayList<PendingIntent>()
                for (k in parts.indices) sent += PendingIntent.getBroadcast(ctx, k, Intent(action).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
                if (parts.size == 1) sms.sendTextMessage(number, null, body, sent[0], null)
                else sms.sendMultipartTextMessage(number, null, parts, sent, null)
                Log.d(TAG, "texting from the panel's order" + (if (subId != null) " on SIM $sim" else ""))
                if (!done.await(30, TimeUnit.SECONDS)) null // handed to the radio; no answer yet counts as sent
                else failure
            } finally {
                try { ctx.unregisterReceiver(rx) } catch (_: Throwable) { }
            }
        } catch (e: Throwable) {
            Log.d(TAG, "could not text: ${e.message}")
            "Could not send: ${e.message ?: "unknown error"}"
        }
    }

    /** Tells dialer.php whether an sms order went out ([error] null = sent). */
    private fun report(ctx: Context, id: Int, error: String?, waiting: Boolean = false, note: String? = null) {
        try {
            val body = JSONObject().apply {
                put("action", "result"); put("app_key", CallIqConfig.APP_KEY); put("device_id", CallIqConfig.deviceId(ctx))
                put("id", id); put("ok", error == null); if (error != null) put("error", error) else if (note != null) put("error", note); if (waiting) put("waiting", true)
            }.toString().toByteArray(Charsets.UTF_8)
            val conn = (URL(CallIqConfig.siblingEndpoint(ctx, "dialer.php")).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true
                connectTimeout = 8_000; readTimeout = 8_000
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(body.size)
            }
            try { conn.outputStream.use { it.write(body) }; conn.responseCode } finally { conn.disconnect() }
        } catch (e: Throwable) { Log.d(TAG, "could not report the SMS: ${e.message}") }
    }

    /** The phone account (calling line) of the SIM in [slot] (1 or 2), or null. */
    private fun accountForSlot(ctx: Context, slot: Int): PhoneAccountHandle? = try {
        val subId = SimResolver.infoForSlot(ctx, slot)?.subscriptionId
        @Suppress("MissingPermission")
        val handles = (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).callCapablePhoneAccounts ?: emptyList()
        if (subId == null) null
        else handles.firstOrNull { SimResolver.subIdViaTelephony(ctx, it) == subId }
            ?: handles.firstOrNull { it.id == subId.toString() }
    } catch (e: Throwable) { Log.d(TAG, "could not find SIM $slot: ${e.message}"); null }

    private fun bringToFront(ctx: Context) {
        try {
            ctx.startActivity(Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        } catch (e: Throwable) {
            Log.d(TAG, "could not open the app: ${e.message}")
        }
    }
}
