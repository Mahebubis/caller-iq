package com.example.calliq

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue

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

    data class Cmd(val id: Int, val cmd: String, val listId: Int?)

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
                handle(ctx, Cmd(o.optInt("id"), o.optString("cmd"), if (o.isNull("list_id")) null else o.optInt("list_id")))
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun handle(ctx: Context, c: Cmd) {
        Log.d(TAG, "order from the panel: ${c.cmd}")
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
