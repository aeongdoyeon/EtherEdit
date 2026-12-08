package com.ourhome.ledger

import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 모찌가 먼저 보낸 것(아침 루틴 알림, 폰 조작 지시 등)을 바로 받기.
 * 전에는 주인이 말을 건 뒤 9분 동안만(ReplyWorker) 확인하고, 그 밖엔 15분마다(AlertWorker)라 늦었음.
 * 접근성 서비스가 살아 있는 동안: 화면 켜져 있으면 12초, 꺼져 있으면 2분마다 「마지막 말한 시각」만 가볍게 확인.
 */
object MochiPoll {
    @Volatile private var th: Thread? = null

    fun start(ctx: Context) {
        if (th?.isAlive == true) return
        val app = ctx.applicationContext
        th = Thread {
            val prefs = Prefs(app); var seen = 0L
            val pm = app.getSystemService(PowerManager::class.java)
            while (!Thread.currentThread().isInterrupted) {
                if (pm.isInteractive) { Pet.check(app); WakeService.heal(app) }   // 모찌가 사라졌거나 「모찌야」 듣기가 꺼졌으면 다시
                try {
                    val k = prefs.viewKey
                    if (k.isNotEmpty() && prefs.url.isNotEmpty()) {
                        val l = Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k).put("args", JSONArray().put("last"))).optLong("result")
                        if (seen == 0L) seen = l   // 처음엔 지금까지 것은 건너뜀 (이미 본 것)
                        else if (l > seen) { check(app, prefs, k, seen); seen = l }
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(if (pm.isInteractive) 12_000 else 120_000) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }
    }

    fun stop() { th?.interrupt(); th = null }

    private fun check(app: Context, prefs: Prefs, k: String, since: Long) {
        val arr = Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k).put("args", JSONArray().put("msgs").put(8))).optJSONArray("result") ?: return
        // 앱 화면이나 채팅창이 열려 있으면 거기서 처리함
        if (DashboardActivity.visible || ChatPopActivity.open) return
        for (i in 0 until arr.length()) {
            val m = arr.getJSONObject(i); val at = m.optLong("at")
            if (m.optString("r") != "a" || at <= since) continue
            val act = m.optJSONObject("act")
            when (act?.optString("type")) {
                "phone" -> if (!VoiceActivity.open) PhoneAgent.handle(app, act, at.toString())   // 같은 지시는 한 번만 (handle이 걸러 줌)
                "grab_room" -> ActivityLogService.grabRoom(app, act.optString("room"), act.optString("then"), at.toString())
                "upload_recent" -> Files.uploadRecent(app, k, act.optString("kind"), act.optInt("n", 1), at.toString())
            }
            val t = m.optString("t").replace("**", "")
            val id = "chat:$at"
            if (t.isNotBlank() && act?.optString("type") != "phone" && id !in prefs.seenAlerts) {
                prefs.seenAlerts = (prefs.seenAlerts + id).takeLast(300)
                if (act?.optString("type") == "nav") ChatNotify.show(app, id, t, act.optJSONArray("steps")) else AlertWorker.show(app, id, "모찌", t, "", "chat")
                Pet.replied()
            }
        }
    }
}
