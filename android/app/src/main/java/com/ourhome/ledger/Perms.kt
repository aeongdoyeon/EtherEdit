package com.ourhome.ledger

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONObject

/** 폰 권한 한 곳에서: 상태 보기 + 누르면 바로 그 설정으로 */
object Perms {
    private fun has(a: Activity, p: String) = a.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun state(a: Activity): String {
        val listeners = Settings.Secure.getString(a.contentResolver, "enabled_notification_listeners") ?: ""
        val prefs = Prefs(a)
        return JSONObject()
            .put("push", listeners.split(":").any { it == ComponentName(a, PushListenerService::class.java).flattenToString() })
            .put("sms", has(a, Manifest.permission.RECEIVE_SMS))
            .put("notify", Build.VERSION.SDK_INT < 33 || has(a, Manifest.permission.POST_NOTIFICATIONS))
            .put("battery", (a.getSystemService(Activity.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(a.packageName))
            .put("calendar", has(a, Manifest.permission.READ_CALENDAR) && has(a, Manifest.permission.WRITE_CALENDAR))
            .put("mic", has(a, Manifest.permission.RECORD_AUDIO))
            .put("files", Files.allowed())
            .put("overlay", Settings.canDrawOverlays(a))
            .put("grab", ActivityLogService.enabled(a))
            .put("usage", UsageWorker.granted(a) && prefs.usageOn)
            .put("activity", ActivityLogService.enabled(a) && prefs.activityOn)
            .put("restricted", Build.VERSION.SDK_INT >= 33)
            .toString()
    }

    fun open(a: Activity, key: String) {
        val pkg = Uri.parse("package:" + a.packageName)
        fun go(i: Intent) = try { a.startActivity(i) } catch (_: Exception) { a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) }
        val prefs = Prefs(a)
        when (key) {
            "push" -> go(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "sms" -> a.requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 21)
            "notify" -> if (Build.VERSION.SDK_INT >= 33) a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 22)
            "battery" -> go(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
            "calendar" -> a.requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR), 23)
            "mic" -> a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 24)
            "files" -> go(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg))
            "overlay" -> go(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))
            "usage" -> { prefs.usageOn = true; if (!UsageWorker.granted(a)) UsageWorker.openSettings(a) }
            "activity" -> { prefs.activityOn = true; if (!ActivityLogService.enabled(a)) ActivityLogService.openSettings(a) }
            "grab" -> ActivityLogService.openSettings(a)
            "appinfo" -> go(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
            "setup" -> a.startActivity(Intent(a, MainActivity::class.java))
        }
    }

    /** 한 번 거절해서 더 이상 창이 안 뜨는 권한이면 앱 정보로 */
    fun denied(a: Activity, code: Int, res: IntArray) {
        if (code in 21..24 && res.any { it != PackageManager.PERMISSION_GRANTED }) open(a, "appinfo")
    }
}
