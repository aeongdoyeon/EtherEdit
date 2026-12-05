package com.ourhome.ledger

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 폰 사용 패턴 수집 (본인이 「사용 정보 접근」을 허용한 폰만).
 * 날짜·앱별 사용 시간, 연 횟수, 시간대별 연 횟수만 모음 — 화면 내용·메시지·위치는 안 봄.
 * 내 가계부 구글시트의 숨긴 「폰사용」 탭에 저장 → Claude가 자주 하는 걸 알고 위젯·알림·비서 기능에 반영.
 */
class UsageWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        val prefs = Prefs(ctx)
        if (!prefs.configured || !prefs.usageOn || !granted(ctx)) return Result.success()
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val pm = ctx.packageManager
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
        val days = JSONArray()
        // 어제·오늘 (하루 몇 번 돌아도 같은 날은 덮어씀)
        for (back in 1 downTo 0) {
            val start = Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, -back); set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            val from = start.timeInMillis
            val to = minOf(from + 86_400_000L, System.currentTimeMillis())
            val fg = HashMap<String, Long>()      // 앞에 떠 있던 시간(ms)
            val opens = HashMap<String, Int>()
            val hours = HashMap<String, IntArray>()
            val since = HashMap<String, Long>()
            var lastPkg: String? = null
            val ev = usm.queryEvents(from, to)
            val e = UsageEvents.Event()
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                val p = e.packageName ?: continue
                when (e.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> {
                        if (p != lastPkg) {   // 같은 앱 안에서 화면만 바뀐 건 한 번으로
                            opens[p] = (opens[p] ?: 0) + 1
                            val h = Calendar.getInstance().apply { timeInMillis = e.timeStamp }.get(Calendar.HOUR_OF_DAY)
                            hours.getOrPut(p) { IntArray(24) }[h]++
                        }
                        lastPkg = p
                        if (since[p] == null) since[p] = e.timeStamp
                    }
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> {
                        since.remove(p)?.let { fg[p] = (fg[p] ?: 0L) + (e.timeStamp - it) }
                    }
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE -> { lastPkg = null }
                }
            }
            since.forEach { (p, t) -> fg[p] = (fg[p] ?: 0L) + (to - t) }
            val apps = JSONArray()
            (fg.keys + opens.keys).toSet()
                .filter { it != ctx.packageName && !isLauncherOrSystemUi(pm, it) }
                .map { p -> Triple(p, (fg[p] ?: 0L) / 60_000.0, opens[p] ?: 0) }
                .filter { it.second >= 1 || it.third >= 2 }
                .sortedByDescending { it.second }
                .take(60)
                .forEach { (p, min, n) ->
                    val label = try { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() } catch (_: Exception) { p }
                    apps.put(JSONObject().put("pkg", p).put("label", label).put("min", Math.round(min)).put("opens", n)
                        .put("hours", JSONArray((hours[p] ?: IntArray(24)).toList())))
                }
            days.put(JSONObject().put("date", fmt.format(start.time)).put("apps", apps))
        }
        return try {
            val res = Sender.post(prefs.url, JSONObject().put("key", prefs.key).put("who", prefs.who).put("phoneUsage", true).put("days", days))
            if (res.optBoolean("ok")) Result.success() else Result.retry()
        } catch (_: Exception) { Result.retry() }
    }

    private fun isLauncherOrSystemUi(pm: PackageManager, p: String): Boolean {
        if (p == "com.android.systemui" || p.endsWith(".launcher") || p.contains("launcher")) return true
        val home = pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
        return home?.activityInfo?.packageName == p
    }

    companion object {
        fun granted(ctx: Context): Boolean {
            val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            @Suppress("DEPRECATION")
            val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            return mode == AppOpsManager.MODE_ALLOWED
        }

        fun openSettings(ctx: Context) {
            ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        /** 6시간마다 */
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("phone-usage", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<UsageWorker>(6, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }
    }
}
