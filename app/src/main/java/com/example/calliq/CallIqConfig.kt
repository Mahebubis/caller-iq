package com.example.calliq

import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * Where calls are sent, who is sending them, and how the post-call popup behaves.
 *
 * The admin panel (Caller IQ page) groups calls per phone using device_id, so every payload
 * carries the handset's ANDROID_ID, model and app version, plus the SIM slot, carrier and the
 * nickname the counselor gave that slot. SIM detection itself lives in [SimResolver].
 */
object CallIqConfig {
    const val PREFS = "call_tracker_prefs"
    const val DEFAULT_ENDPOINT = "https://cit3.internshipstudio.com/admin/react-api/api/caller-iq/log_call.php"

    /*
     * Sent when the app READS company data from the panel (its calling list). The phone cannot log
     * in, so the panel accepts this key together with a device_id it already knows, and only for
     * read-only actions. It lives inside the APK, so it is a lock on the door, not a secret —
     * must match CALLER_IQ_APP_KEY in react-api/api/caller-iq/ciq_lib.php.
     */
    const val APP_KEY = "ciq_app_8f54beef49f064d2034ed5b47713c2f9996118ed9aa315aa"

    /** The panel endpoints all sit beside the call-log one, wherever that has been pointed. */
    fun siblingEndpoint(context: Context, file: String): String =
        endpoint(context).replace("log_call.php", file)

    /** The first build's default. Installs still holding it are moved to the live endpoint. */
    private const val LEGACY_ENDPOINT = "https://adp.internshipstudio.com/api/log_call.php"

    /* Post-call popup */
    const val KEY_POPUP_ENABLED = "POPUP_ENABLED"
    const val KEY_POPUP_MISSED = "POPUP_FOR_MISSED"
    const val KEY_POPUP_TIMEOUT = "POPUP_TIMEOUT_SEC"
    const val KEY_LAST_POPUP_KEY = "LAST_POPUP_KEY"

    /** The one-tap outcomes offered on the popup — the same four the app's own tag sheet shows. */
    val DISPOSITIONS: List<Pair<String, String>> = listOf(
        "Interested" to "#059669",
        "Callback Scheduled" to "#D97706",
        "Resolved" to "#0891B2",
        "Query" to "#2563EB",
    )

    /**
     * Who is on the phone: one handset is often shared, so every tag says who made the call.
     * The choice is remembered until someone else picks their name.
     */
    val CALLERS: List<String> = listOf("Samiya", "Karan Sir", "Priyanka Mam")
    private const val KEY_CALLED_BY = "CALLED_BY"

    fun calledBy(context: Context): String = prefs(context).getString(KEY_CALLED_BY, "") ?: ""

    fun setCalledBy(context: Context, name: String) {
        prefs(context).edit().putString(KEY_CALLED_BY, name).apply()
    }

    fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun endpoint(context: Context): String {
        val stored = prefs(context).getString("SYNC_ENDPOINT", null)
        return if (stored.isNullOrBlank() || stored == LEGACY_ENDPOINT) DEFAULT_ENDPOINT else stored
    }

    fun deviceId(context: Context): String =
        try { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "" } catch (e: Throwable) { "" }

    fun deviceModel(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    fun appVersion(context: Context): String =
        try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "" } catch (e: Throwable) { "" }

    /* What happened the last time a call ended — the app's own answer to "why did no popup show?" */
    private const val KEY_POPUP_NOTE = "POPUP_LAST_NOTE"
    private const val KEY_POPUP_NOTE_AT = "POPUP_LAST_NOTE_AT"

    fun notePopup(context: Context, note: String) {
        try {
            prefs(context).edit()
                .putString(KEY_POPUP_NOTE, note)
                .putLong(KEY_POPUP_NOTE_AT, System.currentTimeMillis())
                .apply()
        } catch (e: Throwable) { }
    }

    fun popupNote(context: Context): String = prefs(context).getString(KEY_POPUP_NOTE, "") ?: ""
    fun popupNoteAt(context: Context): Long = prefs(context).getLong(KEY_POPUP_NOTE_AT, 0L)

    /* Automatic SIM balance checks (USSD). Off until switched on: it runs a carrier code on the
       line, which is the counselor's phone, so it is asked for rather than assumed. */
    const val KEY_USSD_ENABLED = "USSD_ENABLED"
    fun ussdEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_USSD_ENABLED, false)

    /* Keep CallIQ running (CallMonitorService). On by default: without it Android freezes or kills
       the app between calls and live calls go missing. Switchable in the app for anyone who
       would rather not see its quiet notification. */
    const val KEY_MONITOR_ENABLED = "MONITOR_ENABLED"
    fun monitorEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_MONITOR_ENABLED, true)

    fun popupEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_POPUP_ENABLED, true)
    fun popupForMissed(context: Context): Boolean = prefs(context).getBoolean(KEY_POPUP_MISSED, true)
    fun popupTimeoutSec(context: Context): Int = prefs(context).getInt(KEY_POPUP_TIMEOUT, 45).coerceIn(10, 300)

    /*
     * Which SIM's calls this app tracks: 0 = every SIM (the default), 1 or 2 = only that slot.
     * For a phone with a personal and an office SIM: calls on the other SIM are never uploaded,
     * never recorded to the server, never shown live on the dashboard and get no popup.
     *
     * With a SIM chosen, a call whose SIM could not be identified is left out too — on a dual-SIM
     * phone it could just as well be a personal call, and those must not leave the phone.
     */
    const val KEY_TRACK_SIM_SLOT = "TRACK_SIM_SLOT"
    fun trackSimSlot(context: Context): Int = prefs(context).getInt(KEY_TRACK_SIM_SLOT, 0).let { if (it in 1..2) it else 0 }

    /** True when calls on this SIM should be tracked. */
    fun tracksSim(context: Context, sim: SimResolver.Sim?): Boolean {
        val only = trackSimSlot(context)
        if (only == 0) return true
        // Unknown SIM (slot null) is left out: it could be the personal SIM.
        return sim?.slot == only
    }
}
