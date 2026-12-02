package com.example.calliq

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * "Share → CallIQ" for a call recording.
 *
 * Google's Phone app (the dialer on many phones, OnePlus included) records calls but keeps the files
 * private, so [CallRecordingWorker] can never find them. The counselor can still tap Share on a
 * recording in the Phone app and pick CallIQ: this screen works out which call it belongs to (by its
 * length, and the number when it is in the file name), lets the counselor confirm or pick another
 * call, and uploads it to the panel exactly like an automatic upload, so the panel shows it beside
 * that call with a play button.
 */
class ShareRecordingActivity : Activity() {

    private data class Call(val number: String, val date: Long, val duration: Long, val type: String) {
        val key get() = "${number}_${date}"
    }

    private data class Shared(val uri: Uri, val name: String, val mime: String, val size: Long, val durationMs: Long)

    private lateinit var root: LinearLayout
    private var shared: Shared? = null
    private var calls: List<Call> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = sharedUri(intent)
        if (uri == null) { done("No recording was shared."); return }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(14))
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(22).toFloat() }
        }
        val outer = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setBackgroundColor(0x99000000.toInt())
            addView(root, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(outer)
        showBusy("Reading the recording…")

        thread {
            val s = describe(uri)
            val list = recentCalls()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                shared = s; calls = list
                if (list.isEmpty()) { done("No answered calls in the last 7 days to attach this recording to."); return@runOnUiThread }
                showChoice()
            }
        }
    }

    // ---------------------------------------------------------------- screens

    private fun showBusy(text: String) {
        root.removeAllViews()
        root.addView(title("Send to the panel"))
        root.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, dp(12))
            addView(ProgressBar(this@ShareRecordingActivity), LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(body(text).apply { setPadding(dp(12), 0, 0, 0) })
        })
    }

    private fun showChoice() {
        val s = shared ?: return
        val best = bestMatch(s, calls)
        root.removeAllViews()
        root.addView(title("Which call is this?"))
        val len = if (s.durationMs > 0) " (${mmss(s.durationMs / 1000)})" else ""
        root.addView(body("This recording$len will be saved in the panel beside the call you pick.").apply { setPadding(0, dp(6), 0, dp(10)) })

        val group = RadioGroup(this)
        calls.take(12).forEachIndexed { i, c ->
            group.addView(RadioButton(this).apply {
                id = 1000 + i
                text = line(c, s)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(6), dp(8), 0, dp(8))
                isChecked = c == best
            })
        }
        if (best == null) group.check(1000)
        root.addView(ScrollView(this).apply { addView(group) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(minOf(12, calls.size) * 64).coerceAtMost(dp(400))))

        val row = LinearLayout(this).apply { gravity = Gravity.END; setPadding(0, dp(12), 0, 0) }
        row.addView(Button(this).apply { text = "Cancel"; isAllCaps = false; setOnClickListener { finish() } })
        row.addView(Button(this).apply {
            text = "Upload"; isAllCaps = false
            setOnClickListener {
                val c = calls.getOrNull(group.checkedRadioButtonId - 1000) ?: return@setOnClickListener
                upload(s, c)
            }
        })
        root.addView(row)
    }

    private fun upload(s: Shared, c: Call) {
        showBusy("Uploading…")
        thread {
            val msg = try {
                val code = send(s, c)
                when {
                    code in 200..299 -> "Recording saved in the panel."
                    code == 413 -> "The recording is too big for the server."
                    else -> "The panel said no (error $code). Try again later."
                }
            } catch (e: Exception) {
                "Could not upload: ${e.message ?: e.javaClass.simpleName}. Check the internet and try again."
            }
            runOnUiThread { done(msg) }
        }
    }

    private fun done(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }

    // ---------------------------------------------------------------- data

    private fun sharedUri(i: Intent): Uri? {
        @Suppress("DEPRECATION")
        return when (i.action) {
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)
            Intent.ACTION_SEND_MULTIPLE -> (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.firstOrNull()
            else -> null
        } ?: i.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
    }

    private fun describe(uri: Uri): Shared {
        var name = "recording"
        var size = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }?.let { name = it }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                }
            }
        } catch (_: Exception) { }
        if (size < 0) size = try { contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L } catch (_: Exception) { -1L }
        var durMs = 0L
        try {
            val r = MediaMetadataRetriever()
            r.setDataSource(this, uri)
            durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            r.release()
        } catch (_: Exception) { }
        val mime = (contentResolver.getType(uri) ?: "").ifBlank { guessMime(name) }
        return Shared(uri, name, mime, size, durMs)
    }

    private fun guessMime(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "audio/mpeg"; "wav" -> "audio/wav"; "amr" -> "audio/amr"; "ogg" -> "audio/ogg"
        "opus" -> "audio/opus"; "aac" -> "audio/aac"; "3gp" -> "audio/3gpp"; else -> "audio/mp4"
    }

    /** Answered calls from the last 7 days, newest first. Same keys as [CallLogHelper]. */
    private fun recentCalls(): List<Call> {
        val out = ArrayList<Call>()
        try {
            contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE),
                "${CallLog.Calls.DATE} > ? AND ${CallLog.Calls.DURATION} > 0",
                arrayOf((System.currentTimeMillis() - 7L * 24 * 3600 * 1000).toString()),
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < 60) {
                    val type = when (c.getInt(3)) {
                        CallLog.Calls.INCOMING_TYPE -> "INCOMING"
                        CallLog.Calls.OUTGOING_TYPE -> "OUTGOING"
                        else -> continue
                    }
                    out.add(Call(c.getString(0) ?: "UNKNOWN", c.getLong(1), c.getLong(2), type))
                }
            }
        } catch (_: SecurityException) { }
        return out
    }

    /** The call whose talk time matches the file's length (a few seconds either way); the number in the file name wins. */
    private fun bestMatch(s: Shared, list: List<Call>): Call? {
        val digits = s.name.filter { it.isDigit() }
        val byName = list.firstOrNull { val n = it.number.filter { ch -> ch.isDigit() }.takeLast(10); n.length == 10 && digits.contains(n) }
        if (s.durationMs <= 0) return byName
        val sec = s.durationMs / 1000
        val fits = list.filter { abs(it.duration - sec) <= maxOf(3L, it.duration / 20) }
        return fits.firstOrNull { it == byName } ?: fits.minByOrNull { abs(it.duration - sec) * 1000 + (list.indexOf(it)) } ?: byName
    }

    private fun line(c: Call, s: Shared): String {
        val dir = if (c.type == "INCOMING") "Incoming" else "Outgoing"
        val whenTxt = DateUtils.getRelativeTimeSpanString(c.date, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        val near = s.durationMs > 0 && abs(c.duration - s.durationMs / 1000) <= maxOf(3L, c.duration / 20)
        return "${pretty(c.number)}\n$dir · $whenTxt · ${mmss(c.duration)}${if (near) "  ✓ same length" else ""}"
    }

    private fun pretty(n: String): String {
        val d = n.filter { it.isDigit() }
        return if (d.length >= 10) "+91 ${d.takeLast(10).substring(0, 5)} ${d.takeLast(5)}" else n
    }

    private fun mmss(sec: Long) = "%d:%02d".format(sec / 60, sec % 60)

    /** Same request as [CallRecordingWorker]'s automatic upload. */
    private fun send(s: Shared, c: Call): Int {
        val boundary = "ciq${System.currentTimeMillis()}"
        val fields = linkedMapOf(
            "action" to "upload",
            "app_key" to CallIqConfig.APP_KEY,
            "device_id" to CallIqConfig.deviceId(this),
            "call_key" to c.key,
            "number" to c.number,
            "call_at" to c.date.toString(),
            "duration" to c.duration.toString(),
            "call_type" to c.type,
            "file_duration_ms" to s.durationMs.toString(),
            "called_by" to CallIqConfig.calledBy(this),
        )
        val head = buildString {
            for ((k, v) in fields) append("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
            val safe = s.name.replace("\"", "").replace("\r", "").replace("\n", "")
            append("--$boundary\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"$safe\"\r\n")
            append("Content-Type: ${s.mime}\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        // Shared files can come without a size; read it into memory then (recordings are small).
        val bytes: ByteArray? = if (s.size < 0) contentResolver.openInputStream(s.uri)?.use { it.readBytes() } else null
        val size = bytes?.size?.toLong() ?: s.size

        val conn = (URL(CallIqConfig.siblingEndpoint(this, "recording.php")).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true
            connectTimeout = 20_000; readTimeout = 120_000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("Accept", "application/json")
            setFixedLengthStreamingMode(head.size + size + tail.size)
        }
        try {
            DataOutputStream(conn.outputStream).use { out ->
                out.write(head)
                if (bytes != null) out.write(bytes)
                else contentResolver.openInputStream(s.uri)?.use { input ->
                    val buf = ByteArray(64 * 1024)
                    var left = size
                    while (left > 0) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) break
                        out.write(buf, 0, n); left -= n
                    }
                    if (left > 0) throw java.io.IOException("the file ended early")
                } ?: throw java.io.FileNotFoundException(s.name)
                out.write(tail)
            }
            return conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    // ---------------------------------------------------------------- views

    private fun title(t: String) = TextView(this).apply {
        text = t; setTextColor(0xFF1C1917.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); typeface = Typeface.DEFAULT_BOLD
    }

    private fun body(t: String) = TextView(this).apply {
        text = t; setTextColor(0xFF57534E.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
