package com.ourhome.ledger

import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 모찌가 먼저 보낸 것(아침 루틴 알림, 폰 조작 지시 등)을 바로 받기.
 * 전에는 주인이 말을 건 뒤 9분 동안만(ReplyWorker) 확인하고, 그 밖엔 15분마다(AlertWorker)라 늦었음.
 * 접근성 서비스가 살아 있는 동안: 화면 켜져 있으면 5초(모찌가 방금 말했으면 2초), 꺼져 있으면 2분마다 「마지막 말한 시각」만 가볍게 확인.
 */
object MochiPoll {
    @Volatile private var th: Thread? = null
    /** 이 시각까지는 빠르게 확인 (모찌가 말을 걸었거나 폰 조작 지시가 온 뒤) */
    @Volatile var hotUntil = 0L

    fun start(ctx: Context) {
        if (th?.isAlive == true) return
        val app = ctx.applicationContext
        th = Thread {
            val prefs = Prefs(app); var seen = 0L; var held = false
            val pm = app.getSystemService(PowerManager::class.java)
            while (!Thread.currentThread().isInterrupted) {
                if (pm.isInteractive) { Pet.check(app); WakeService.heal(app) }   // 모찌가 사라졌거나 「모찌야」 듣기가 꺼졌으면 다시
                held = false
                try {
                    val k = prefs.viewKey
                    if (k.isNotEmpty() && prefs.url.isNotEmpty()) {
                        // 새 말이 있으면 한 번에 같이 받음. 빠른 때에는 서버가 새 말이 올 때까지 잡고 있다가 바로 줌 (최대 20초)
                        val hold = if (seen > 0 && pm.isInteractive && fast()) 20 else 0
                        held = hold > 0
                        val r = Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k)
                            .put("args", JSONArray().put("poll").put(JSONObject().put("since", seen).put("hold", hold)))).optJSONObject("result")
                        val l = r?.optLong("last") ?: seen
                        if (r == null) held = false
                        if (seen == 0L) seen = l   // 처음엔 지금까지 것은 건너뜀 (이미 본 것)
                        else if (l > seen) { check(app, prefs, r?.optJSONArray("msgs"), k, seen); seen = l; hotUntil = System.currentTimeMillis() + 5 * 60_000 }
                    }
                } catch (_: Exception) {}
                // 화면 켜짐: 모찌가 방금 말했거나 폰을 다루는 중(5분)이면 2초, 아니면 5초. 꺼짐: 2분 (「last」는 가벼운 확인 한 번)
                try { Thread.sleep(if (!pm.isInteractive) 120_000 else if (held) 100 else if (fast()) 2_000 else 5_000) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun fast() = System.currentTimeMillis() < hotUntil || PhoneAgent.busy()

    fun stop() { th?.interrupt(); th = null }

    private fun check(app: Context, prefs: Prefs, got: JSONArray?, k: String, since: Long) {
        val arr = got ?: return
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
                if (act?.optString("type") == "nav") ChatNotify.show(app, id, t, act) else AlertWorker.show(app, id, "모찌", t, "", "chat")
                Pet.replied()
            }
        }
    }
}
