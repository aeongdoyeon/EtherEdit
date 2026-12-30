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
        var since = inputData.getLong("since", System.currentTimeMillis())
        var until = System.currentTimeMillis() + 9 * 60_000
        var fastUntil = System.currentTimeMillis() + 3 * 60_000
        val done = HashSet<Long>()
        while (System.currentTimeMillis() < until && !isStopped) {
            // 처음 3분(그리고 답이 온 뒤 3분)은 3초마다 — 폰 조작 주고받기가 빠르게. 그 뒤는 15초마다. 새 답이 있을 때만 목록을 읽음
            val fast = System.currentTimeMillis() < fastUntil
            try { Thread.sleep(if (fast) 3_000 else 15_000) } catch (_: InterruptedException) { return Result.success() }
            try {
                if (fast) { val l = Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k).put("args", JSONArray().put("last"))).optLong("result"); if (l in 1..since) continue }
                val res = Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k).put("args", JSONArray().put("msgs").put(8)))
                val arr = res.optJSONArray("result") ?: continue
                var newest = since
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i); val at = m.optLong("at")
                    if (m.optString("r") != "a" || at <= since || !done.add(at)) continue
                    newest = maxOf(newest, at)
                    val act = m.optJSONObject("act")
                    if (DashboardActivity.visible || ChatPopActivity.open) { MochiPoll.late(applicationContext, m); continue }   // 열린 화면이 먼저, 그새 닫히면 여기서
                    // 비서가 최근 스크린샷·다운로드를 달라고 하면 (앱이 닫혀 있어도) 올림 → uploadRecent가 새 ReplyWorker를 시작함
                    if (act != null && act.optString("type") == "upload_recent" && !DashboardActivity.visible && !ChatPopActivity.open) {
                        val r = Files.uploadRecent(applicationContext, k, act.optString("kind"), act.optInt("n", 1), at.toString())
                        if (r.startsWith("ok")) return Result.success()
                    }
                    if (act != null && act.optString("type") == "phone" && !DashboardActivity.visible && !VoiceActivity.open && !ChatPopActivity.open) {
                        PhoneAgent.handle(applicationContext, act, at.toString()); Pet.replied(); return Result.success()   // 폰이 결과를 보낼 때 새 ReplyWorker가 시작됨
                    }
                    if (act != null && act.optString("type") == "grab_room" && !DashboardActivity.visible && !ChatPopActivity.open)
                        ActivityLogService.grabRoom(applicationContext, act.optString("room"), act.optString("then"), at.toString())
                    if (!DashboardActivity.visible && !ChatPopActivity.open && act?.optString("type") != "phone" && m.optString("t").isNotBlank()) {
                        val id = "chat:$at"
                        prefs.seenAlerts = (prefs.seenAlerts + id).takeLast(300)
                        if (act?.optString("type") == "nav") ChatNotify.show(applicationContext, id, m.optString("t").replace("**", ""), act)
                        else AlertWorker.show(applicationContext, id, "모찌", m.optString("t").replace("**", ""), "", "chat")
                    }
                }
                if (newest > since) {
                    // 답이 와도 바로 끝내지 않음: 「찾아볼게냥」 다음에 폰 조작 지시가 이어서 오는 일이 많음 → 3분 더 빠르게 지켜봄
                    since = newest; Pet.replied()
                    fastUntil = System.currentTimeMillis() + 3 * 60_000; until = maxOf(until, fastUntil)
                }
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
