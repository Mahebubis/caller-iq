package com.example.calliq

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.CallLog
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.facebook.react.bridge.*

class CallBridgeModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName(): String = "CallBridge"

    @ReactMethod
    fun checkPermissions(promise: Promise) {
        try {
            val readCallLog = ContextCompat.checkSelfPermission(
                reactApplicationContext,
                Manifest.permission.READ_CALL_LOG
            ) == PackageManager.PERMISSION_GRANTED

            val readPhoneState = ContextCompat.checkSelfPermission(
                reactApplicationContext,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED

            promise.resolve(readCallLog && readPhoneState)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun requestPermissions(promise: Promise) {
        try {
            val activity = currentActivity
            if (activity == null) {
                promise.resolve(false)
                return
            }

            val permissions = mutableListOf(
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_PHONE_STATE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                permissions.add(Manifest.permission.READ_PHONE_NUMBERS)
            }
            // Android 13+ needs consent before the post-call notification can appear.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }

            ActivityCompat.requestPermissions(activity, permissions.toTypedArray(), 1001)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun getTrackingStatus(promise: Promise) {
        try {
            val readCallLog = ContextCompat.checkSelfPermission(
                reactApplicationContext,
                Manifest.permission.READ_CALL_LOG
            ) == PackageManager.PERMISSION_GRANTED

            val readPhoneState = ContextCompat.checkSelfPermission(
                reactApplicationContext,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED

            val permissionsGranted = readCallLog && readPhoneState

            val result = Arguments.createMap().apply {
                putBoolean("permissionsGranted", permissionsGranted)
                putBoolean("trackingActive", permissionsGranted)
                putString("syncEndpoint", CallIqConfig.endpoint(reactApplicationContext))
                // Post-call popup state, so the app can nudge for what is missing.
                putBoolean("overlayGranted", CallPopupOverlay.canShow(reactApplicationContext))
                putBoolean("popupEnabled", CallIqConfig.popupEnabled(reactApplicationContext))
                putBoolean("popupForMissed", CallIqConfig.popupForMissed(reactApplicationContext))
                putInt("popupTimeoutSec", CallIqConfig.popupTimeoutSec(reactApplicationContext))
                putInt("simCount", SimResolver.activeSubscriptions(reactApplicationContext).size)
                putInt("trackSimSlot", CallIqConfig.trackSimSlot(reactApplicationContext))
            }
            promise.resolve(result)
        } catch (e: Throwable) {
            val result = Arguments.createMap().apply {
                putBoolean("permissionsGranted", false)
                putBoolean("trackingActive", false)
                putString("syncEndpoint", CallIqConfig.DEFAULT_ENDPOINT)
                putBoolean("overlayGranted", false)
                putBoolean("popupEnabled", true)
                putBoolean("popupForMissed", true)
                putInt("popupTimeoutSec", 45)
                putInt("simCount", 0)
            }
            promise.resolve(result)
        }
    }

    /* ── Post-call popup ──────────────────────────────────────────────────── */

    @ReactMethod
    fun canDrawOverlays(promise: Promise) {
        promise.resolve(CallPopupOverlay.canShow(reactApplicationContext))
    }

    /** Opens the system screen; Android gives no way to grant this silently. */
    @ReactMethod
    fun requestOverlayPermission(promise: Promise) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(reactApplicationContext)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${reactApplicationContext.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                reactApplicationContext.startActivity(intent)
            }
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun setPopupSettings(enabled: Boolean, forMissed: Boolean, timeoutSec: Int, promise: Promise) {
        try {
            CallIqConfig.prefs(reactApplicationContext).edit()
                .putBoolean(CallIqConfig.KEY_POPUP_ENABLED, enabled)
                .putBoolean(CallIqConfig.KEY_POPUP_MISSED, forMissed)
                .putInt(CallIqConfig.KEY_POPUP_TIMEOUT, timeoutSec)
                .apply()
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /** Which SIM's calls to track: 0 = all SIMs, 1 or 2 = only that slot. See CallIqConfig.trackSimSlot. */
    @ReactMethod
    fun setTrackSimSlot(slot: Int, promise: Promise) {
        try {
            CallIqConfig.prefs(reactApplicationContext).edit()
                .putInt(CallIqConfig.KEY_TRACK_SIM_SLOT, if (slot in 1..2) slot else 0)
                .apply()
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /** Shows the popup for the most recent call, so the counselor can see what it looks like. */
    @ReactMethod
    fun showPopupForLastCall(promise: Promise) {
        try {
            val record = CallLogHelper.latestCall(reactApplicationContext)
            if (record == null) {
                promise.resolve(false)
                return
            }
            CallIqConfig.prefs(reactApplicationContext).edit().remove(CallIqConfig.KEY_LAST_POPUP_KEY).apply()
            CallPopupLauncher.show(reactApplicationContext, record)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /**
     * Everything that decides whether the post-call popup can appear, so the app can show a
     * checklist instead of the counselor wondering why nothing happened.
     */
    @ReactMethod
    fun getPopupReadiness(promise: Promise) {
        try {
            val ctx = reactApplicationContext
            val notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else {
                androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
            }
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val result = Arguments.createMap().apply {
                putBoolean("enabled", CallIqConfig.popupEnabled(ctx))
                putBoolean("overlay", CallPopupOverlay.canShow(ctx))
                putBoolean("notifications", notifications)
                putBoolean("battery", pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: true)
                putBoolean("callLog", ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED)
                putBoolean("needsOemSteps", OemSettings.needsExtraSteps())
                putString("manufacturer", OemSettings.manufacturer())
                putString("oemSteps", OemSettings.extraStepsText())
                putString("lastNote", CallIqConfig.popupNote(ctx))
                putDouble("lastNoteAt", CallIqConfig.popupNoteAt(ctx).toDouble())
            }
            promise.resolve(result)
        } catch (e: Throwable) {
            promise.reject("readiness_failed", e)
        }
    }

    /* ── One-tap setup ────────────────────────────────────────────────────── */

    /**
     * Every step for THIS phone (Android version and maker), each read back from the system, plus
     * the phone's own evidence that it works: when calls last uploaded, and when CallIQ last ran
     * by itself in the background.
     */
    @ReactMethod
    fun getSetupState(promise: Promise) {
        try {
            val ctx = reactApplicationContext
            val p = CallIqConfig.prefs(ctx)
            val steps = SetupState.steps(ctx)
            val arr = Arguments.createArray()
            steps.forEach { s ->
                arr.pushMap(Arguments.createMap().apply {
                    putString("key", s.key); putString("title", s.title); putString("why", s.why)
                    putString("how", s.how); putString("status", s.status)
                    putBoolean("required", s.required); putString("kind", s.kind); putBoolean("ok", s.ok)
                })
            }
            promise.resolve(Arguments.createMap().apply {
                putString("deviceId", CallIqConfig.deviceId(ctx))
                putArray("steps", arr)
                putInt("requiredLeft", steps.count { it.required && !it.ok })
                putInt("optionalLeft", steps.count { !it.required && !it.ok })
                putBoolean("popupReady", SetupState.popupReady(ctx))
                putString("manufacturer", Build.MANUFACTURER ?: "")
                putString("model", CallIqConfig.deviceModel())
                putString("android", Build.VERSION.RELEASE ?: "")
                putInt("sdk", Build.VERSION.SDK_INT)
                putString("appVersion", CallIqConfig.appVersion(ctx))
                putDouble("syncOkAt", p.getLong(DeviceCheckin.KEY_SYNC_OK_AT, 0L).toDouble())
                putString("syncError", p.getString(DeviceCheckin.KEY_SYNC_ERR, "") ?: "")
                putDouble("syncErrorAt", p.getLong(DeviceCheckin.KEY_SYNC_ERR_AT, 0L).toDouble())
                putDouble("bgRunAt", p.getLong(DeviceCheckin.KEY_BG_RUN_AT, 0L).toDouble())
                putDouble("checkinAt", DeviceCheckin.lastAt(ctx).toDouble())
                putString("checkinError", DeviceCheckin.lastError(ctx))
                putBoolean("monitorEnabled", CallIqConfig.monitorEnabled(ctx))
                putBoolean("monitorRunning", CallMonitorService.isRunning)
                // What the app screen needs to read its calling list from the panel.
                putString("deviceId", CallIqConfig.deviceId(ctx))
                putString("appKey", CallIqConfig.APP_KEY)
                putString("importsUrl", CallIqConfig.siblingEndpoint(ctx, "imports.php"))
            })
        } catch (e: Throwable) {
            promise.reject("setup_state_failed", e)
        }
    }

    /**
     * Asks for every runtime permission still missing, in one go, and resolves with the ANSWER —
     * not the moment the dialog opens. A permission refused with "Don't ask again" can never be
     * asked for by an app again; it is reported as `blocked`, so the app can send the counselor
     * to App info → Permissions instead of tapping a button that silently does nothing.
     */
    @ReactMethod
    fun requestCorePermissions(promise: Promise) {
        val ctx = reactApplicationContext
        val wanted = SetupState.runtimeWanted(ctx)
        fun answer(error: String? = null) = Arguments.createMap().apply {
            putBoolean("granted", SetupState.phoneGranted(ctx))
            val blocked = Arguments.createArray()
            val act = currentActivity
            if (act != null) {
                SetupState.CORE.filter {
                    ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED &&
                        !ActivityCompat.shouldShowRequestPermissionRationale(act, it)
                }.forEach { blocked.pushString(it) }
            }
            putArray("blocked", blocked)
            if (error != null) putString("error", error)
        }
        if (wanted.isEmpty()) { promise.resolve(answer()); return }

        val act = currentActivity as? com.facebook.react.modules.core.PermissionAwareActivity
        if (act == null) { promise.resolve(answer("no_activity")); return }

        var settled = false
        try {
            act.requestPermissions(wanted.toTypedArray(), 4711, com.facebook.react.modules.core.PermissionListener { code, _, _ ->
                if (code != 4711) return@PermissionListener false
                if (!settled) { settled = true; promise.resolve(answer()) }
                true
            })
        } catch (e: Throwable) {
            if (!settled) { settled = true; promise.resolve(answer(e.message ?: "request_failed")) }
        }
    }

    /** Opens the exact screen for one step, from the app's own screen so Back returns here. */
    @ReactMethod
    fun openSetupStep(key: String, promise: Promise) {
        try {
            promise.resolve(SetupState.open(currentActivity ?: reactApplicationContext, key))
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /** For the switches a phone will not report: the counselor's word, until the phone says otherwise. */
    @ReactMethod
    fun confirmSetupStep(key: String, on: Boolean, promise: Promise) {
        try {
            SetupState.confirm(reactApplicationContext, key, on)
            DeviceCheckin.maybeSend(reactApplicationContext)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /**
     * What is installed: the note typed into BUILD_NOTE.txt when this APK was built, its version,
     * and when this exact APK was installed on the phone — which no build cache can fake, so even
     * with an unchanged note it proves the install is new.
     */
    @ReactMethod
    fun getBuildInfo(promise: Promise) {
        try {
            val ctx = reactApplicationContext
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            promise.resolve(Arguments.createMap().apply {
                putString("note", BuildConfig.BUILD_NOTE)
                putString("versionName", pi.versionName ?: "")
                putDouble("versionCode", DeviceCheckin.appBuild(ctx).toDouble())
                putDouble("installedAt", pi.lastUpdateTime.toDouble())
            })
        } catch (e: Throwable) {
            promise.reject("build_info_failed", e)
        }
    }

    /** "Keep CallIQ running": the foreground service that stops Android freezing the app between calls. */
    @ReactMethod
    fun setMonitorEnabled(on: Boolean, promise: Promise) {
        try {
            val ctx = reactApplicationContext
            CallIqConfig.prefs(ctx).edit().putBoolean(CallIqConfig.KEY_MONITOR_ENABLED, on).apply()
            if (on) CallMonitorService.start(currentActivity ?: ctx) else CallMonitorService.stop(ctx)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /** "Test connection": sends this phone's setup to the panel now, and says in words what happened. */
    @ReactMethod
    fun testConnection(promise: Promise) {
        val ctx = reactApplicationContext
        Thread {
            val (ok, msg) = try { DeviceCheckin.sendNow(ctx, DeviceCheckin.pendingUploads(ctx)) }
                            catch (e: Throwable) { false to (e.message ?: "failed") }
            promise.resolve(Arguments.createMap().apply { putBoolean("ok", ok); putString("message", msg) })
        }.start()
    }

    /**
     * Rehearse a real call ending, using the same code path the phone-state receiver takes — the
     * honest way to prove the popup works without having to call someone.
     */
    @ReactMethod
    fun simulateCallEnd(promise: Promise) {
        try {
            val ctx = reactApplicationContext
            CallIqConfig.prefs(ctx).edit().remove(CallIqConfig.KEY_LAST_POPUP_KEY).apply()
            val record = CallLogHelper.latestCall(ctx) ?: CallLogHelper.CallRecord(
                number = "", callType = "OUTGOING", duration = 0L,
                timestamp = System.currentTimeMillis(), idempotencyKey = "", accountId = "",
                sim = SimResolver.resolve(ctx, "", null, System.currentTimeMillis()), fromLog = false,
            )
            CallReceiver.maybePrompt(ctx, record.copy(timestamp = System.currentTimeMillis()))
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /* ── Calling and callback reminders ───────────────────────────────────── */

    /** Dials straight away with the Phone permission ("call"); without it, opens the dialer pre-filled ("dialer"). */
    @ReactMethod
    fun placeCall(number: String, promise: Promise) {
        try {
            val ctx = reactApplicationContext
            val canCall = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
            val intent = Intent(if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:$number"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            promise.resolve(if (canCall) "call" else "dialer")
        } catch (e: Throwable) {
            promise.reject("dial_failed", e)
        }
    }

    /**
     * Arms a reminder at [atMs]; the same id again replaces it. Resolves "exact", "inexact" (the
     * phone does not allow exact alarms for CallIQ) or "fired" (the time had already passed, so it
     * was shown at once).
     */
    @ReactMethod
    fun scheduleCallbackReminder(id: String, atMs: Double, title: String, body: String, number: String, promise: Promise) {
        try {
            promise.resolve(CallbackReminders.schedule(reactApplicationContext, id, atMs.toLong(), title, body, number))
        } catch (e: Throwable) {
            promise.reject("reminder_failed", e)
        }
    }

    @ReactMethod
    fun cancelCallbackReminder(id: String, promise: Promise) {
        try {
            CallbackReminders.cancel(reactApplicationContext, id)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.reject("reminder_cancel_failed", e)
        }
    }

    /** One notification sound and a short buzz, for alerts raised inside the app. */
    @ReactMethod
    fun playAlert(promise: Promise) {
        try {
            val ctx = reactApplicationContext
            android.media.RingtoneManager.getRingtone(
                ctx, android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
            )?.play()
            val pattern = longArrayOf(0, 250, 150, 250)
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION") ctx.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(android.os.VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION") vibrator.vibrate(pattern, -1)
                }
            }
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /** When the phone last rang, picked up or hung up. Synchronous: the intro decides on it at once. */
    @ReactMethod(isBlockingSynchronousMethod = true)
    fun lastCallEventAt(): Double =
        CallIqConfig.prefs(reactApplicationContext).getLong(CallReceiver.KEY_LAST_CALL_EVENT_AT, 0L).toDouble()

    /* ── Call recordings ──────────────────────────────────────────────────── */

    @ReactMethod
    fun getRecordingSettings(promise: Promise) {
        try {
            val st = CallRecordingWorker.status(reactApplicationContext)
            promise.resolve(Arguments.createMap().apply {
                putBoolean("enabled", st.enabled)
                putBoolean("permission", st.permission)
                putInt("today", st.today)
                putDouble("lastOkAt", st.lastOkAt.toDouble())
                putString("note", st.note)
                putDouble("noteAt", st.noteAt.toDouble())
            })
        } catch (e: Throwable) {
            promise.reject("recording_settings_failed", e)
        }
    }

    /**
     * Switches uploads on or off. Turning them on asks for the media permission first and resolves
     * with whether it is held; the last two days' calls are then picked up.
     */
    @ReactMethod
    fun setRecordingEnabled(enabled: Boolean, promise: Promise) {
        val ctx = reactApplicationContext
        CallRecordingWorker.setEnabled(ctx, enabled)
        if (!enabled || CallRecordingFinder.hasPermission(ctx)) { promise.resolve(CallRecordingFinder.hasPermission(ctx)); return }

        val act = currentActivity as? com.facebook.react.modules.core.PermissionAwareActivity
        if (act == null) { promise.resolve(false); return }
        var settled = false
        try {
            act.requestPermissions(arrayOf(CallRecordingFinder.permission()), 4712, com.facebook.react.modules.core.PermissionListener { code, _, _ ->
                if (code != 4712) return@PermissionListener false
                if (!settled) {
                    settled = true
                    val ok = CallRecordingFinder.hasPermission(ctx)
                    if (ok) CallRecordingWorker.backfill(ctx)
                    promise.resolve(ok)
                }
                true
            })
        } catch (e: Throwable) {
            if (!settled) { settled = true; promise.resolve(false) }
        }
    }

    /* ── SIM balance over USSD ────────────────────────────────────────────── */

    /** The codes, the switch, and what the operator last said — the SIM balance screen. */
    @ReactMethod
    fun getUssdSettings(promise: Promise) {
        try {
            val ctx = reactApplicationContext
            val out = Arguments.createArray()
            for (info in SimResolver.activeSubscriptions(ctx)) {
                val slot = info.simSlotIndex + 1
                val carrier = try { info.carrierName?.toString() ?: "" } catch (e: Throwable) { "" }
                out.pushMap(Arguments.createMap().apply {
                    putInt("slot", slot)
                    putString("carrier", carrier)
                    putString("code", UssdChecker.codeFor(ctx, slot, carrier))
                    putString("lastReply", UssdChecker.lastReply(ctx, slot))
                    putDouble("lastCheckedAt", UssdChecker.lastCheckedAt(ctx, slot).toDouble())
                })
            }
            promise.resolve(Arguments.createMap().apply {
                putBoolean("supported", UssdChecker.isSupported())
                putBoolean("enabled", CallIqConfig.ussdEnabled(ctx))
                putBoolean("callPermission",
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED)
                putArray("sims", out)
            })
        } catch (e: Throwable) {
            promise.reject("ussd_settings_failed", e)
        }
    }

    @ReactMethod
    fun setUssdSettings(enabled: Boolean, promise: Promise) {
        try {
            CallIqConfig.prefs(reactApplicationContext).edit()
                .putBoolean(CallIqConfig.KEY_USSD_ENABLED, enabled).apply()
            if (enabled) UssdWorker.scheduleDaily(reactApplicationContext) else UssdWorker.cancel(reactApplicationContext)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun setUssdCode(slot: Int, code: String, promise: Promise) {
        try {
            UssdChecker.setCode(reactApplicationContext, slot, code)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /** Each SIM's plan end date ({ "1": { date, source }, … }) for the SIM sheet. */
    @ReactMethod
    fun getSimValidity(promise: Promise) {
        try {
            val ctx = reactApplicationContext
            promise.resolve(Arguments.createMap().apply {
                for (slot in 1..2) putMap(slot.toString(), Arguments.createMap().apply {
                    putString("date", SimValidity.date(ctx, slot))
                    putString("source", SimValidity.source(ctx, slot))
                })
            })
        } catch (e: Throwable) {
            promise.reject("sim_validity_failed", e)
        }
    }

    /** Sets (yyyy-MM-dd) or clears ("") a SIM's plan end date by hand; arms its recharge reminder. */
    @ReactMethod
    fun setSimValidity(slot: Int, date: String, promise: Promise) {
        try {
            SimValidity.set(reactApplicationContext, slot, date, "manual")
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.reject("sim_validity_failed", e.message ?: "Not saved", e)
        }
    }

    /** Runs the code now and resolves with whatever the operator replied. */
    @ReactMethod
    fun checkSimBalance(slot: Int, promise: Promise) {
        try {
            val ctx = reactApplicationContext
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
                currentActivity?.let {
                    ActivityCompat.requestPermissions(it, arrayOf(Manifest.permission.CALL_PHONE), 1002)
                }
                promise.resolve(Arguments.createMap().apply {
                    putBoolean("ok", false)
                    putString("text", "Allow the Phone-calls permission, then try again — the carrier code runs on the line.")
                })
                return
            }
            var answered = false
            UssdChecker.check(ctx, slot, object : UssdChecker.Result {
                override fun onDone(s: Int, ok: Boolean, text: String) {
                    if (answered) return
                    answered = true
                    promise.resolve(Arguments.createMap().apply {
                        putBoolean("ok", ok)
                        putString("text", text)
                    })
                }
            })
            // USSD can hang silently; answer the UI either way.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (!answered) {
                    answered = true
                    promise.resolve(Arguments.createMap().apply {
                        putBoolean("ok", false)
                        putString("text", "No reply within 45 seconds. This operator may not answer this code automatically.")
                    })
                }
            }, 45_000)
        } catch (e: Throwable) {
            promise.reject("ussd_failed", e)
        }
    }

    /** Every SIM the phone reports, plus what this app has learned — the SIM diagnostics screen. */
    @ReactMethod
    fun getSimDiagnostics(promise: Promise) {
        try {
            promise.resolve(SimResolver.diagnostics(reactApplicationContext).toString())
        } catch (e: Throwable) {
            promise.resolve("{}")
        }
    }

    @ReactMethod
    fun setSyncEndpoint(endpoint: String, promise: Promise) {
        try {
            val prefs = reactApplicationContext.getSharedPreferences("call_tracker_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("SYNC_ENDPOINT", endpoint).apply()
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun triggerManualSync(promise: Promise) {
        try {
            CallLogHelper.processAndEnqueueRecentCalls(reactApplicationContext)
            val result = Arguments.createMap().apply {
                putBoolean("success", true)
                putString("message", "Manual call log sync initiated successfully.")
            }
            promise.resolve(result)
        } catch (e: Throwable) {
            val result = Arguments.createMap().apply {
                putBoolean("success", false)
                putString("message", "Sync trigger error: ${e.message}")
            }
            promise.resolve(result)
        }
    }

    @ReactMethod
    fun getRecentCalls(promise: Promise) {
        getRecentCallLogs(50, promise)
    }

    /*
     * Reading hundreds of calls (each matched to its SIM) takes seconds on a slow phone. React
     * Native runs every CallBridge method on one shared thread, so doing it there held up every
     * other call behind it — the saved calling lists, the build note, settings — and the first
     * screen stayed empty. It runs on its own thread instead; one read at a time.
     */
    private val callLogReader = java.util.concurrent.Executors.newSingleThreadExecutor()

    @ReactMethod
    fun getRecentCallLogs(limit: Int, promise: Promise) {
        callLogReader.execute { readCallLogs(limit, promise) }
    }

    private fun readCallLogs(limit: Int, promise: Promise) {
        try {
            val readCallLog = ContextCompat.checkSelfPermission(
                reactApplicationContext,
                Manifest.permission.READ_CALL_LOG
            ) == PackageManager.PERMISSION_GRANTED

            val array = Arguments.createArray()

            if (!readCallLog) {
                promise.resolve(array)
                return
            }

            val queryLimit = if (limit <= 0) 50 else limit

            val cursor = reactApplicationContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                null, // null projection to get all available columns (helps with OEM specific SIM columns)
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )

            cursor?.use {
                val numberIdx = it.getColumnIndex(CallLog.Calls.NUMBER)
                val typeIdx = it.getColumnIndex(CallLog.Calls.TYPE)
                val durationIdx = it.getColumnIndex(CallLog.Calls.DURATION)
                val dateIdx = it.getColumnIndex(CallLog.Calls.DATE)
                
                // Standard and OEM-specific SIM columns. The component name is what turns
                // PHONE_ACCOUNT_ID into a real PhoneAccountHandle — see SimResolver.
                val simIdIdx = it.getColumnIndex(CallLog.Calls.PHONE_ACCOUNT_ID)
                val componentIdx = it.getColumnIndex(CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME)
                val subIdIdx = it.getColumnIndex("subscription_id")
                val subIdAltIdx = it.getColumnIndex("sub_id")
                val simIdOemIdx = it.getColumnIndex("simid")
                val simIdOemAltIdx = it.getColumnIndex("sim_id")

                var count = 0
                var scanned = 0
                // How every row read was matched to a SIM, kept on the phone for Settings → SIM detection.
                val tally = sortedMapOf<String, Int>()
                // With a SIM chosen, rows on the other SIM are skipped, so cap how far back the read goes.
                while (it.moveToNext() && count < queryLimit && scanned++ < 1500) {
                    val number = if (numberIdx != -1) it.getString(numberIdx) ?: "UNKNOWN" else "UNKNOWN"
                    val rawType = if (typeIdx != -1) it.getInt(typeIdx) else -1
                    val duration = if (durationIdx != -1) it.getLong(durationIdx) else 0L
                    val date = if (dateIdx != -1) it.getLong(dateIdx) else System.currentTimeMillis()

                    val phoneAccountId = if (simIdIdx != -1) it.getString(simIdIdx) else null
                    val component = if (componentIdx != -1) it.getString(componentIdx) else null
                    val subId = if (subIdIdx != -1) it.getString(subIdIdx) else null
                    val subIdAlt = if (subIdAltIdx != -1) it.getString(subIdAltIdx) else null
                    val simIdOem = if (simIdOemIdx != -1) it.getString(simIdOemIdx) else null
                    val simIdOemAlt = if (simIdOemAltIdx != -1) it.getString(simIdOemAltIdx) else null

                    val rawSimId = listOf(phoneAccountId, subId, subIdAlt, simIdOem, simIdOemAlt)
                        .firstOrNull { v -> !v.isNullOrBlank() } ?: ""

                    val sim = SimResolver.resolve(reactApplicationContext, rawSimId, component, date,
                        oemIds = listOf(subId, subIdAlt, simIdOem, simIdOemAlt))
                    val tallyKey = "${sim.slot ?: 0}|${sim.source}"
                    tally[tallyKey] = (tally[tallyKey] ?: 0) + 1
                    // Calls on the SIM this phone does not track (e.g. personal) are not listed either.
                    if (!CallIqConfig.tracksSim(reactApplicationContext, sim)) continue
                    count++

                    val callTypeStr = when (rawType) {
                        CallLog.Calls.INCOMING_TYPE -> "INCOMING"
                        CallLog.Calls.OUTGOING_TYPE -> "OUTGOING"
                        CallLog.Calls.MISSED_TYPE -> "MISSED"
                        CallLog.Calls.REJECTED_TYPE -> "REJECTED"
                        else -> "UNKNOWN"
                    }

                    val idempotencyKey = "${number}_${date}"

                    val item = Arguments.createMap().apply {
                        putString("number", number)
                        putString("callType", callTypeStr)
                        putDouble("duration", duration.toDouble())
                        putDouble("timestamp", date.toDouble())
                        // "SIM 1" / "SIM 2", or "Unknown SIM" when nothing could identify it —
                        // never a guess dressed up as a fact.
                        putString("simId", if (sim.slot != null) "SIM ${sim.slot}" else "Unknown SIM")
                        putInt("simSlot", sim.slot ?: 0)
                        putString("simCarrier", sim.carrier)
                        putString("simSource", sim.source)
                        putString("rawSimId", rawSimId)
                        putString("idempotencyKey", idempotencyKey)
                    }
                    array.pushMap(item)
                }
                if (limit > 1) SimResolver.saveTally(reactApplicationContext, tally, scanned)
            }

            promise.resolve(array)
        } catch (e: Throwable) {
            promise.resolve(Arguments.createArray())
        }
    }

    @ReactMethod
    fun getPendingQueueCount(promise: Promise) {
        try {
            val workManager = WorkManager.getInstance(reactApplicationContext)
            val future = workManager.getWorkInfosByTag("CallSyncWorker")
            future.addListener({
                try {
                    val workInfos = future.get()
                    var enqueuedCount = 0
                    for (info in workInfos) {
                        if (info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.RUNNING) {
                            enqueuedCount++
                        }
                    }
                    promise.resolve(enqueuedCount)
                } catch (e: Throwable) {
                    promise.resolve(0)
                }
            }, { command -> Thread(command).start() })
        } catch (e: Throwable) {
            promise.resolve(0)
        }
    }

    @ReactMethod
    fun syncCallOutcome(
        number: String,
        callType: String,
        duration: Double,
        simId: String,
        timestamp: Double,
        idempotencyKey: String,
        outcome: String,
        promise: Promise
    ) {
        try {
            // simId here is the display label the JS list holds ("SIM 2"), not a phone-account id,
            // so re-read the slot from it and let the worker keep whatever it already knows.
            val slot = Regex("(\\d+)").find(simId)?.value?.toIntOrNull() ?: 0
            CallSyncWorker.schedule(
                context = reactApplicationContext,
                number = number,
                callType = callType,
                duration = duration.toLong(),
                simId = simId,
                timestamp = timestamp.toLong(),
                idempotencyKey = idempotencyKey,
                outcome = outcome,
                simSlot = slot,
                // No sim_source: this path re-sends a call the server already knows, and the
                // original detection source must not be overwritten with a weaker one.
                taggedVia = "app"
            )
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun saveSimNicknames(nicknamesJson: String, promise: Promise) {
        try {
            val prefs = reactApplicationContext.getSharedPreferences("call_tracker_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("SIM_NICKNAMES", nicknamesJson).apply()
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun getSimNicknames(promise: Promise) {
        try {
            val prefs = reactApplicationContext.getSharedPreferences("call_tracker_prefs", Context.MODE_PRIVATE)
            val nicknamesJson = prefs.getString("SIM_NICKNAMES", "{}") ?: "{}"
            promise.resolve(nicknamesJson)
        } catch (e: Throwable) {
            promise.resolve("{}")
        }
    }

    /** "Called by": the names offered, and who is picked now — shared with the post-call popup. */
    @ReactMethod
    fun getCalledBy(promise: Promise) {
        try {
            val names = Arguments.createArray()
            CallIqConfig.CALLERS.forEach { names.pushString(it) }
            promise.resolve(Arguments.createMap().apply {
                putArray("names", names)
                putString("current", CallIqConfig.calledBy(reactApplicationContext))
            })
        } catch (e: Throwable) {
            promise.resolve(null)
        }
    }

    @ReactMethod
    fun setCalledBy(name: String, promise: Promise) {
        try {
            CallIqConfig.setCalledBy(reactApplicationContext, name)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    /*
     * A small key → JSON store for the app screen (the calling lists it last read), so reopening
     * the app shows them at once instead of an empty screen while the panel answers. Kept in its
     * own prefs file so it can never collide with the tracker's settings.
     */
    @ReactMethod
    fun saveUiCache(key: String, json: String, promise: Promise) {
        try {
            reactApplicationContext.getSharedPreferences("calliq_ui_cache", Context.MODE_PRIVATE)
                .edit().putString(key, json).apply()
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun loadUiCache(key: String, promise: Promise) {
        try {
            promise.resolve(
                reactApplicationContext.getSharedPreferences("calliq_ui_cache", Context.MODE_PRIVATE).getString(key, "") ?: ""
            )
        } catch (e: Throwable) {
            promise.resolve("")
        }
    }

    /*
     * The app's light/dark theme reaches the parts React Native cannot draw: the window behind the
     * status and navigation bars (the app is edge to edge, see MainActivity) and the colour of the
     * icons on them. Called whenever the theme changes, including a choice made in Settings.
     */
    @ReactMethod
    fun setSystemBarsTheme(dark: Boolean, colorHex: String) {
        val activity = currentActivity ?: return
        activity.runOnUiThread {
            try {
                val color = android.graphics.Color.parseColor(colorHex)
                val window = activity.window
                window.decorView.setBackgroundColor(color)
                // Deprecated on Android 15, but OEM builds with 3-button navigation still paint the
                // bar from it — left alone, it kept the launch window's night colour under the app.
                @Suppress("DEPRECATION")
                window.statusBarColor = color
                @Suppress("DEPRECATION")
                window.navigationBarColor = color
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            } catch (_: Throwable) {}
        }
    }
}