package com.ourhome.ledger

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject

/**
 * 비서에게 말을 보낸 뒤 9분 동안 15초마다 답이 왔는지 확인 → 앱 밖에 있으면 카톡처럼 알림.
 * (그 뒤에 오는 말은 15분마다 도는 AlertWorker가 알림)
 */
class ReplyWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        val k = inputData.getString("k") ?: return Result.success()
        val since = inputData.getLong("since", System.currentTimeMillis())
        val until = System.currentTimeMillis() + 9 * 60_000
        while (System.currentTimeMillis() < until && !isStopped) {
            // 처음 3분은 3초마다 (폰 조작 주고받기가 빠르게), 그 뒤는 15초마다. 새 답이 있을 때만 목록을 읽음
            val fast = System.currentTimeMillis() < until - 6 * 60_000
            try { Thread.sleep(if (fast) 3_000 else 15_000) } catch (_: InterruptedException) { return Result.success() }
            try {
                if (fast) { val l = Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k).put("args", JSONArray().put("last"))).optLong("result"); if (l in 1..since) continue }
                val res = Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k).put("args", JSONArray().put("msgs").put(5)))
                val arr = res.optJSONArray("result") ?: continue
                var got = false
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    if (m.optString("r") == "a" && m.optLong("at") > since) {
                        got = true
                        // 비서가 최근 스크린샷·다운로드를 달라고 하면 (앱이 닫혀 있어도) 올리고 계속 기다림
                        val act = m.optJSONObject("act")
                        if (act != null && act.optString("type") == "upload_recent" && !DashboardActivity.visible && !ChatPopActivity.open) {
                            val r = Files.uploadRecent(applicationContext, k, act.optString("kind"), act.optInt("n", 1), m.optLong("at").toString())
                            if (r.startsWith("ok")) return Result.success()   // uploadRecent가 새 ReplyWorker를 시작함
                        }
                        if (act != null && act.optString("type") == "phone" && !DashboardActivity.visible && !VoiceActivity.open && !ChatPopActivity.open)
                            PhoneAgent.handle(applicationContext, act, m.optLong("at").toString())
                        if (act != null && act.optString("type") == "grab_room" && !DashboardActivity.visible && !ChatPopActivity.open)
                            ActivityLogService.grabRoom(applicationContext, act.optString("room"), act.optString("then"), m.optLong("at").toString())
                        if (!DashboardActivity.visible && !ChatPopActivity.open && act?.optString("type") != "phone") {
                            val id = "chat:" + m.optLong("at")
                            prefs.seenAlerts = (prefs.seenAlerts + id).takeLast(300)
                            AlertWorker.show(applicationContext, id, "모찌", m.optString("t").replace("**", ""), "", "chat")
                        }
                    }
                }
                if (got) { Pet.replied(); return Result.success() }
            } catch (_: Exception) {}
        }
        return Result.success()
    }

    companion object {
        fun start(ctx: Context, k: String) {
            Pet.thinking()
            WorkManager.getInstance(ctx).enqueueUniqueWork("reply-wait", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ReplyWorker>()
                    .setInputData(workDataOf("k" to k, "since" to System.currentTimeMillis() - 5_000))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }
    }
}
