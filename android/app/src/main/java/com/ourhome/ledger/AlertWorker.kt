package com.ourhome.ledger

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 가계부 푸시 알림.
 * 저장해 둔 가계부 화면을 보이지 않게 열어 pushAlerts()를 계산 → 처음 보는 알림만 폰에 띄움.
 * 알림 계산은 서버에서 받은 화면 코드에 있어서, 알림 종류를 바꿔도 앱 재설치가 필요 없음.
 */
class AlertWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    override fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        Pet.check(applicationContext)   // 접근성이 죽어 있어도 다른 앱 위 표시 권한이 있으면 모찌 다시 띄움
        try { UpdateActivity.check(applicationContext) } catch (_: Exception) {}   // 새 버전 있으면 알림 (6시간마다)
        val ui = File(applicationContext.filesDir, "ui.html")
        if (!prefs.configured || !prefs.alertsOn || !ui.exists()) return Result.success()
        val html = "<script>window.__headless=true</script>" + ui.readText()
        val done = CountDownLatch(1)
        var result = "[]"
        var web: WebView? = null

        main.post {
            try {
                @SuppressLint("SetJavaScriptEnabled")
                val w = WebView(applicationContext)
                web = w
                w.settings.javaScriptEnabled = true
                w.settings.domStorageEnabled = true
                w.addJavascriptInterface(object {
                    @JavascriptInterface
                    fun rpc(id: String, fn: String, k: String, args: String) {
                        io.execute {
                            val (ok, payload) = try {
                                val res = Sender.post(prefs.url, JSONObject().put("rpc", fn).put("h", prefs.key).put("k", k).put("args", JSONArray(args)))
                                if (!res.optBoolean("ok")) false to JSONObject.quote(res.optString("error", "서버 오류"))
                                else true to when (val r = res.opt("result")) {
                                    null, JSONObject.NULL -> "null"
                                    is String -> JSONObject.quote(r)
                                    else -> r.toString()
                                }
                            } catch (e: Exception) { false to JSONObject.quote(e.message ?: "연결 오류") }
                            main.post { w.evaluateJavascript("window.__rpc(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(payload) + ")", null) }
                        }
                    }
                    @JavascriptInterface
                    fun alerts(json: String) { result = json; done.countDown() }
                    @JavascriptInterface
                    fun calendar(from: Double, to: Double): String = Native.calendar(applicationContext, from.toLong(), to.toLong())
                    @JavascriptInterface
                    fun calendarAdd(title: String, start: Double, end: Double, allDay: Boolean, location: String, note: String): String =
                        Native.calendarAdd(applicationContext, title, start.toLong(), end.toLong(), allDay, location, note)
                    @JavascriptInterface
                    fun geocode(addr: String): String = Native.geocode(applicationContext, addr)
                }, "LedgerApp")
                w.loadDataWithBaseURL(DashboardActivity.BASE, html, "text/html", "utf-8", null)
            } catch (_: Exception) { done.countDown() }
        }
        val finished = done.await(120, TimeUnit.SECONDS)
        main.post { web?.destroy() }
        io.shutdown()
        if (!finished) return Result.retry()

        val list = try { JSONArray(result) } catch (_: Exception) { JSONArray() }
        val seen = prefs.seenAlerts.toMutableList()
        var shown = 0
        for (i in 0 until list.length()) {
            val a = list.optJSONObject(i) ?: continue
            val id = a.optString("id")
            if (id.isEmpty() || seen.contains(id)) continue
            seen.add(id)
            if (shown < 3) { notify(id, a.optString("title"), a.optString("body"), a.optString("url"), a.optString("open")); shown++ }
        }
        prefs.seenAlerts = seen.takeLast(300)
        return Result.success()
    }

    private fun notify(id: String, title: String, body: String, url: String, openTab: String = "") = show(applicationContext, id, title, body, url, openTab)

    companion object {
    fun show(ctx: Context, id: String, title: String, body: String, url: String, openTab: String = "") {
        if (openTab == "chat" && url.isEmpty()) { ChatNotify.show(ctx, id, body); return }
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(ctx)
        // url이 있으면 그 앱으로 (예: 네이버 지도 길안내), 없으면 가계부
        val target = if (url.isNotEmpty()) Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            else Intent(ctx, DashboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .apply { if (openTab.isNotEmpty()) putExtra("open", openTab) }
        val open = PendingIntent.getActivity(ctx, id.hashCode(), target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try { nm.notify(id.hashCode(), n) } catch (_: SecurityException) { /* 알림 권한 꺼짐 */ }
    }

        const val CHANNEL = "ledger_alerts"

        fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "가계부 알림", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "카드값 잔액 부족, 내일 나갈 돈, 예산, 구독, 법인카드 알림"
                })
        }

        private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** 15분마다 확인 (일정 30분 전·출퇴근 안내 시간을 맞추려고) */
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("ledger-alerts-15", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<AlertWorker>(15, TimeUnit.MINUTES).setConstraints(net).build())
            WorkManager.getInstance(ctx).cancelUniqueWork("ledger-alerts")
        }

        /** 결제 알림을 보낸 직후 한 번 더 확인 (예산 넘김 등 바로 알림) */
        fun soon(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork("ledger-alerts-now", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<AlertWorker>().setInitialDelay(2, TimeUnit.MINUTES).setConstraints(net).build())
        }
    }
}
