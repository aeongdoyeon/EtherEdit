package com.ourhome.ledger

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * 비서가 폰을 직접 다룸 (하드코딩 대신 비서가 화면을 보고 판단).
 * 비서가 보낸 한 동작(열기·누르기·넘기기·뒤로·글 넣기·화면 가져오기)을 하고, 바뀐 화면을 글로 정리해 비서에게 돌려보냄.
 * 비서는 그걸 읽고 다음 동작을 정함 → 원하는 방에 들어갈 때까지 반복.
 *
 * 안전: 「전송·보내기·결제·송금·삭제·나가기·차단」 같은 버튼은 폰이 절대 누르지 않음 (마지막 보내기는 주인이 직접).
 * 조작하는 동안 화면 위에 「모찌가 폰을 다루는 중 · 멈추기」 표시가 뜨고, 멈추기를 누르면 바로 그만둠.
 */
object PhoneAgent {
    private val ui = Handler(Looper.getMainLooper())
    private val BLOCK = Regex("^(전송|보내기|send|결제|결제하기|구매|구매하기|송금|이체|삭제|삭제하기|나가기|채팅방 나가기|차단|신고|탈퇴|확인 후 송금)$", RegexOption.IGNORE_CASE)
    /** 주인이 「직접 보내도 돼」라고 한 경우(send=true): 보내기·전송은 눌러도 됨. 돈·삭제·나가기·차단은 여전히 절대 안 됨 */
    private val BLOCK_ALWAYS = Regex("^(결제|결제하기|구매|구매하기|송금|이체|삭제|삭제하기|나가기|채팅방 나가기|차단|신고|탈퇴|확인 후 송금)$", RegexOption.IGNORE_CASE)
    /** 방해 창 닫는 버튼: 이것만 누름 (「취소」, 「확인」은 하던 일을 망칠 수 있어 안 누름) */
    private val DISMISS = Regex("^(닫기|닫기 버튼|창 닫기|팝업 닫기|close|나중에|나중에 하기|나중에 할게요|다음에|다음에 하기|다음에 할게요|괜찮아요|괜찮습니다|아니요|아니오|아니요, 괜찮아요|건너뛰기|skip|오늘 하루 보지 않기|오늘 그만 보기|다시 보지 않기|다시 보지 않음|일주일간 보지 않기|not now|no thanks)$", RegexOption.IGNORE_CASE)
    /** 방해 창 문구가 안 보여도 눌러도 되는 버튼 (거절이 분명한 것) */
    private val STRONG_DISMISS = Regex("^(닫기|닫기 버튼|창 닫기|팝업 닫기|나중에|나중에 하기|다음에 하기|괜찮아요|오늘 하루 보지 않기|오늘 그만 보기|다시 보지 않기|일주일간 보지 않기|not now|no thanks)$", RegexOption.IGNORE_CASE)
    /** 방해 창 문구 */
    private val POPUP = Regex("의견 ?보내기|마음에 드셨나요|평가해|별점|리뷰를? 남겨|업데이트|새 버전|광고|이벤트|혜택|즐겨찾기에? 추가할까요|추가하시겠어요|알림을? 받으시겠|권한을? 허용|만족하셨나요|설문")
    @Volatile private var allowSend = false
    @Volatile private var shareText = ""
    @Volatile private var shareFiles = listOf<String>()
    private var last = listOf<Rect>()
    @Volatile private var stoppedAt = 0L
    /** 새 지시가 오면 하던 조작은 그만두고 새것부터 (말로 끼어들었을 때) */
    @Volatile private var gen = 0
    /** 음성 대화에서 시작한 조작이면, 다 가져온 뒤 음성 대화로 돌아감 */
    @Volatile var voice = false
    private var pill: LinearLayout? = null
    private var pillText: TextView? = null

    /** 비서가 시킨 동작 하나. 같은 동작은 한 번만. 결과: ok | done | noperm | stopped */
    fun handle(ctx: Context, a: JSONObject, actId: String): String {
        val sp = ctx.getSharedPreferences("acts", Context.MODE_PRIVATE)
        synchronized(this) {
            val done = sp.getStringSet("done", emptySet())!!
            if (actId in done) return "done"
            sp.edit().putStringSet("done", (done + actId).toList().takeLast(200).toSet()).apply()
        }
        val old = actId.toLongOrNull()?.let { (System.currentTimeMillis() - it) / 60_000 } ?: 0
        if (old in 31..100_000) { report(ctx, "[폰 화면] 지시가 ${old}분 늦게 도착해서 안 했어요. 아직 필요한지 보고 다시 시켜 주세요."); return "late" }
        finishLocal("다른 곳에서 새 폰 조작 지시가 와서 멈췄어요")
        val s = ActivityLogService.live() ?: run { report(ctx, "[폰 화면] 폰 조작을 못 했어요: 「화면 가져오기 버튼」(접근성)이 꺼져 있어요. 주인에게 켜 달라고 하세요."); return "noperm" }
        if (System.currentTimeMillis() - stoppedAt < 120_000) { report(ctx, "[폰 화면] 주인이 「멈추기」를 눌러서 폰 조작을 멈췄어요. 다시 할지 주인에게 물어보세요."); return "stopped" }
        // 화면이 꺼져 있거나 잠겨 있으면 폰을 못 다룸 → 주인이 잠금을 풀면 바로 이어서 (30분 안)
        val pm = ctx.getSystemService(android.os.PowerManager::class.java); val km = ctx.getSystemService(android.app.KeyguardManager::class.java)
        if (!pm.isInteractive || km.isKeyguardLocked) {
            waitUnlock(s, a); waitNote(ctx, true)
            Thread { report(ctx, "[폰 화면] 폰 화면이 꺼져(잠겨) 있어서 아직 못 했어요. 주인이 잠금을 풀면 폰이 바로 이어서 해요(30분 안). 그동안 알릴 게 있으면 say로 먼저 보내세요(알림은 화면이 꺼져도 가요).") }.start()
            return "locked"
        }
        val g = ++gen; orderAt = actId.toLongOrNull() ?: 0
        ui.post { if (g == gen) run(s, a) }
        return "ok"
    }

    /** 폰 안의 Claude가 시킨 조작이면 결과를 서버 대신 여기로 돌려줌 */
    @Volatile private var reply: ((String) -> Unit)? = null
    private fun finishLocal(t: String) { val r = synchronized(this) { reply.also { reply = null } }; r?.invoke(t) }

    /** 폰 안 통로(LocalServer)에서 온 조작. 보내기는 send일 때만, 메신저에서만 (도연님 허용 2026-12-30). 돈, 삭제는 언제나 막힘 */
    fun runLocal(s: ActivityLogService, steps: JSONArray, send: Boolean, done: (String) -> Unit) {
        if (stopped()) { done("도연님이 「멈추기」를 누르셨어요. 2분 동안은 폰을 못 다뤄요. 다시 할지 여쭤보세요."); return }
        val pm = s.getSystemService(android.os.PowerManager::class.java); val km = s.getSystemService(android.app.KeyguardManager::class.java)
        if (!pm.isInteractive || km.isKeyguardLocked) { done("폰 화면이 꺼져 있거나 잠겨 있어요."); return }
        ui.post { finishLocal("새 지시가 와서 멈췄어요"); reply = done; orderAt = 0; gen++; run(s, JSONObject().put("op", "run").put("steps", steps).put("send", send)) }
    }
    fun shotLocal(s: ActivityLogService, done: (java.io.File?) -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < 30) { done(null); return }
        ui.post { hidePill(); Live.hide(true); ui.postDelayed({ shot(s) { f -> Live.hide(false); done(f) } }, 160) }
    }

    /** 잠긴 동안 온 지시: 잠금을 풀면 이어서 한다고 소리 없이 알림. 풀거나 30분이 지나면 사라짐 */
    private fun waitNote(ctx: Context, on: Boolean) {
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        if (!on) { nm.cancel(7003); return }
        nm.createNotificationChannel(android.app.NotificationChannel("mochi_wait", "모찌가 기다리는 중", android.app.NotificationManager.IMPORTANCE_LOW))
        try { nm.notify(7003, android.app.Notification.Builder(ctx, "mochi_wait").setSmallIcon(R.drawable.ic_notify).setContentTitle("모찌가 폰을 기다리고 있어요")
            .setContentText("잠금을 풀면 시키신 일을 바로 이어서 해요").setTimeoutAfter(30 * 60_000L).build()) } catch (_: SecurityException) {}
    }
    private var unlockRx: android.content.BroadcastReceiver? = null
    private fun waitUnlock(s: ActivityLogService, a: JSONObject) {
        val since = System.currentTimeMillis()
        ui.post {
            unlockRx?.let { try { s.unregisterReceiver(it) } catch (_: Exception) {} }
            val rx = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    try { s.unregisterReceiver(this) } catch (_: Exception) {}; if (unlockRx === this) unlockRx = null
                    waitNote(c, false)
                    if (System.currentTimeMillis() - since > 30 * 60_000) return
                    val g = ++gen; ui.postDelayed({ if (g == gen) run(s, a) }, 900)
                }
            }
            unlockRx = rx
            val f = android.content.IntentFilter(Intent.ACTION_USER_PRESENT)
            if (android.os.Build.VERSION.SDK_INT >= 33) s.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED) else s.registerReceiver(rx, f)
        }
    }

    /**
     * 빠르게: 비서가 여러 단계를 한 번에 보내면(op=run, steps=[...]) 폰이 혼자 쭉 진행하고,
     * 끝나거나 막혔을 때만 화면을 보고함 → 비서와 주고받는 횟수가 1~2번으로 줄어듦.
     */
    @Volatile private var purpose = ""
    @Volatile private var local: JSONObject? = null

    /** 앱이 앞에 뜰 때까지 짧게 기다림 (고정 1.5~2초 대신): pkg가 뜨거나, before에서 바뀌거나, 최대 max */
    private fun waitApp(s: ActivityLogService, pkg: String?, before: String?, max: Long, g: Int, then: () -> Unit) {
        val t0 = System.currentTimeMillis()
        fun poll() {
            if (g != gen) return
            val cur = s.rootInActiveWindow?.packageName?.toString()
            val ok = cur != null && ((pkg != null && cur == pkg) || (pkg == null && before != null && cur != before) || (pkg == null && before == null))
            if (ok || System.currentTimeMillis() - t0 > max) then() else ui.postDelayed({ poll() }, 100)
        }
        ui.postDelayed({ poll() }, 100)
    }

    /**
     * local = { find: ["147", "강남07"], at: ["역삼", "선릉"], title: "🚌" }:
     * 화면 글에서 각 이름 바로 뒤의 「N분」(또는 「곧 도착」)을 찾아 바로 알림. 못 찾으면 false → 비서에게 화면을 보냄.
     */
    private fun localDone(s: ActivityLogService, lc: JSONObject): Boolean {
        val lines = screen(s).lines().drop(1).map { it.substringAfter(". ").removeSuffix(" ▸").trim() }
        val find = lc.optJSONArray("find") ?: return false; val at = lc.optJSONArray("at")
        val got = ArrayList<Triple<String, Int, String>>()   // 이름, 분, 내릴 곳
        for (k in 0 until find.length()) {
            val name = find.getString(k); val idx = lines.indexOfFirst { it == name || it.endsWith(" $name") || it.startsWith("$name ") }
            if (idx < 0) continue
            for (j in idx + 1 until minOf(lines.size, idx + 5)) {
                val l = lines[j]
                val m = Regex("(\\d+)\\s*분").find(l)
                if (l.contains("곧 도착") || l.contains("도착") && m == null) { got.add(Triple(name, 0, at?.optString(k) ?: "")); break }
                if (m != null) { got.add(Triple(name, m.groupValues[1].toInt(), at?.optString(k) ?: "")); break }
            }
        }
        if (got.isEmpty()) return false
        val best = got.minByOrNull { it.second }!!
        val text = lc.optString("title", "🚌") + " " + got.joinToString(", ") { "${it.first} ${if (it.second == 0) "곧 도착" else "${it.second}분"}" + if (it.third.isNotEmpty()) "(${it.third})" else "" } +
            (if (got.size > 1 && best.third.isNotEmpty()) " → ${best.third}에서 내려!" else "")
        hidePill(); s.relockAll()
        ui.post { android.widget.Toast.makeText(s, text, android.widget.Toast.LENGTH_LONG).show() }
        ChatNotify.show(s, "local:" + System.currentTimeMillis(), text)
        Pet.poke("talk", 5000)
        return true
    }
    private fun run(s: ActivityLogService, a: JSONObject) {
        val steps = if (a.optString("op") == "run") a.optJSONArray("steps") ?: JSONArray() else JSONArray().put(a)
        allowSend = a.optBoolean("send")
        shareText = a.optString("shareText")
        purpose = a.optString("why")
        local = a.optJSONObject("local")   // 폰이 화면에서 바로 답을 찾음 (비서 왕복 없음) — 예: 버스 도착 몇 분   // 끝나고 화면을 보낼 때 비서가 무엇을 봐야 하는지 (예: 버스 도착 확인)
        shareFiles = a.optJSONArray("shareFiles")?.let { j -> (0 until j.length()).map { j.getString(it) } } ?: emptyList()
        Ask.close(); ui.removeCallbacks(autoHide)   // 새 조작이 시작되면 물음은 닫음 (모찌가 스스로 답을 누르지 못하게)
        s.unlockAll(); strayFixed = 0; notes.clear(); said = ""; startAt = System.currentTimeMillis()
        val g = gen
        exec(s, steps, 0, a.optBoolean("shot"), 0, g)
    }

    /** 말로 「그만」 했을 때 등: 조작을 멈추고 비서에게 알림 */
    fun stopAll(s: ActivityLogService, why: String) {
        gen++; stoppedAt = System.currentTimeMillis(); ui.post { Ask.close(); hidePill(); s.relockAll(); s.stopGrab() }
        Thread { report(s, "[폰 화면] $why") }.start()
    }

    private fun label(st: JSONObject): String = st.optString("note").ifEmpty {
        when (st.optString("op")) { "open" -> "앱 여는 중"; "tap" -> "「${st.optString("text")}」 누르는 중".replace("「」 ", ""); "find" -> "「${st.optString("text")}」 찾는 중"
            "waitfor" -> "「${st.optString("text")}」 기다리는 중"; "ask" -> if (st.optBoolean("login")) "로그인 부탁하는 중" else "물어보는 중"; "note" -> "화면 적어 두는 중"; "hold" -> "「${st.optString("text")}」 꾹 누르는 중".replace("「」 ", ""); "swipe" -> "화면 미는 중"; "drag" -> "끌어 옮기는 중"; "scroll" -> "넘기는 중"; "back" -> "뒤로"; "type" -> "입력하는 중"; "grab" -> "대화 가져오는 중"; else -> "화면 보는 중" } }

    private fun exec(s: ActivityLogService, steps: JSONArray, i: Int, shotFlag: Boolean, retry: Int, g: Int) {
        if (stopped() || g != gen) return
        lastStep = System.currentTimeMillis()
        if (i >= steps.length()) {
            val lc = local
            if (lc != null) { ui.postDelayed({ if (!localDone(s, lc)) sendScreen(s, if (purpose.isNotEmpty()) "($purpose) " else "", shotFlag, false) }, 300); return }
            ui.postDelayed({ sendScreen(s, if (purpose.isNotEmpty()) "($purpose) " else "", shotFlag, false) }, 250); return
        }   // 다 했으면 글로만 (사진은 --shot 일 때만 → 빠름)
        val st = steps.getJSONObject(i); val op = st.optString("op")
        showPill(s, "모찌가 폰을 다루는 중, " + (if (steps.length() > 1) "${i + 1}/${steps.length()}, " else "") + label(st))
        if (retry == 0 && op != "type" && st.optInt("rep") == 0 && movedKey != "$g:$i") Live.act(s, when (op) { "open" -> "📱"; "tap", "find", "hold" -> "👆"; "drag" -> "✊"; "swipe" -> "👋"; "scroll" -> "📜"; "back", "backif", "home" -> "↩️"; "wait", "waitfor" -> "⏳"; "ask" -> "🙋"; "note", "screen" -> "👀"; else -> "✨" }, label(st).removeSuffix(" 중"))
        // 누르기 전에 마우스가 그 자리로 먼저 움직임
        if (op == "tap" && movedKey != "$g:$i") { val r = locate(s, st); if (r != null) { movedKey = "$g:$i"
            Live.move(s, r, st.optString("text").split('|')[0].take(16).ifEmpty { "여기" }) { exec(s, steps, i, shotFlag, retry, g) }; return } }
        val next = { d: Long -> dismissed = 0; ui.postDelayed({
            if (g != gen) return@postDelayed
            // 엉뚱한 화면(네이버지도 지하철 노선도 등)이 떴으면 뒤로 가고: 앱 열기 단계는 한 번 더, 누르기 단계는 그냥 다음으로
            if (strayFixed < 2 && stray(s)) {
                strayFixed++; s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                ui.postDelayed({ exec(s, steps, if (op == "open") i else i + 1, shotFlag, 0, g) }, 700)
            } else exec(s, steps, i + 1, shotFlag, 0, g)
        }, d) }
        val fail = { why: String -> ui.postDelayed({ sendScreen(s, "(${i + 1}단계 「${label(st)}」에서 멈춤: $why — 이 화면을 보고 이어서 정해 주세요) ", shotFlag, true) }, 300) }
        try {
            when (op) {
                "grab" -> { hidePill(); val v = VoicePill.active; voice = false; s.grabFor(st.optString("then", "정리해 주세요"), v); return }
                "wait" -> { next(st.optLong("ms", 1000)); return }
                // 도연님께 묻고 쓰던 앱 위에서 답을 받음. 로그인 부탁은 끝나면 다음 단계로, 물음은 답을 모찌에게 돌려주고 끝
                "ask" -> {
                    val login = st.optBoolean("login"); val c = st.optJSONArray("choices"); val q = st.optString("text").ifEmpty { if (login) "로그인해 주세요" else "다 하셨어요?" }
                    hidePill()
                    val ok = Ask.show(s, q, (0 until (c?.length() ?: 0)).map { c!!.getString(it) }.take(3), login) { how, t ->
                        if (g != gen) return@show
                        lastStep = System.currentTimeMillis()
                        when (how) {
                            "stop" -> stopAll(s, "주인이 「그만하기」를 눌러서 폰 조작을 멈췄어요.")
                            "timeout" -> fail("20분 동안 답이 없어서 물음을 닫았어요")
                            "auto" -> { said = "(로그인 화면이 사라져서 이어서 했어요)\n"; next(500) }
                            else -> { said = "$ANSWER " + (if (login) Auth.clean(t) else t).replace(Regex("\\s+"), " ") + "\n"
                                Live.act(s, "🙋", if (how == "text") "답했어요" else t.take(30))
                                if (login && how == "button") next(500) else { showPill(s, "모찌가 답을 읽는 중"); ui.postDelayed({ if (g == gen) sendScreen(s, "", shotFlag && !login, false) }, 500) } }
                        }
                    }
                    if (ok) Live.redraw() else fail("물음 막대를 못 띄웠어요")
                    return
                }
                // 글이 보일 때까지만 기다림 (A|B|C 중 하나면 됨). 시간이 넘으면 멈춤, 「waitfor?」면 그냥 다음
                "waitfor" -> {
                    val end = System.currentTimeMillis() + st.optLong("ms", 8000)
                    fun look() { if (stopped() || g != gen) return
                        if (seen(s, st.optString("text")) != null) { next(120); return }
                        if (System.currentTimeMillis() > end) { if (st.optBoolean("opt")) next(0) else fail("${st.optLong("ms", 8000) / 1000}초 동안 안 보여요"); return }
                        ui.postDelayed({ look() }, 150) }
                    look(); return
                }
                // 이 글이 보이면 뒤로 (엉뚱한 화면, 가입 권유 등)
                "backif" -> {
                    val to = st.optString("to")
                    if (to.isNotEmpty()) { backTo(s, to, g) { why -> if (why.isEmpty()) next(150) else fail(why) }; return }
                    if (seen(s, st.optString("text")) != null) { s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); next(450) } else next(0); return
                }
                // 이 글이 보일 때만 단계 하나를 함
                "if" -> {
                    val sub = st.optJSONObject("step")
                    if (sub == null || seen(s, st.optString("text")) == null) { next(0); return }
                    exec(s, JSONArray((0 until steps.length()).map { k -> if (k == i) sub else steps.getJSONObject(k) }), i, shotFlag, 0, g); return
                }
                // 멈추지 않고 지금 화면 글을 모아 둠 → 마지막에 한꺼번에 보냄
                "note" -> { if (notes.size < 12) notes.add("[모아 둔 화면 ${notes.size + 1}] " + screen(s)); next(0); return }
                // 카톡 공유창 열기: share text = 정리한 글, share files = 사진·파일 (서버 첨부 id)
                "share" -> {
                    val what = st.optString("text", "text")
                    Thread {
                        try {
                            val p = Prefs(s)
                            val (uris, type) = if (what == "files") Share.fetch(s, p.viewKey, shareFiles) else (ArrayList<android.net.Uri>() to "text/plain")
                            if (what == "files" && uris.isEmpty()) { ui.post { fail("보낼 파일을 못 받았어요") }; return@Thread }
                            ui.post { try { s.startActivity(Share.kakaoIntent(s, shareText, uris, type))
                                // 공유창에 「나」 등이 미리 선택돼 있으면 모두 해제 (엉뚱한 데로 가지 않게)
                                ui.postDelayed({ if (g == gen) { clearPicked(s); next(700) } }, 1800) } catch (e: Exception) { fail("카톡 공유창을 못 열었어요") } }
                        } catch (e: Exception) { ui.post { fail("공유 준비 실패: ${e.message}") } }
                    }.start(); return
                }
                "find" -> { find(s, st.optString("text"), 0) { err -> if (g != gen) return@find
                    if (err.isEmpty()) next(350)
                    else if (dismissed < 3 && dismissPopup(s)) { dismissed++; ui.postDelayed({ exec(s, steps, i, shotFlag, 0, g) }, 600) }
                    else fail(err) }; return }
                "open" -> {
                    val app = st.optString("app")
                    if (app.contains("://") || app.startsWith("intent:")) {   // 바로가기 주소 (nmap://…, https://…): 앱 안 원하는 화면을 한 번에
                        val vi = if (app.startsWith("intent:")) Intent.parseUri(app, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, android.net.Uri.parse(app))
                        val before = s.rootInActiveWindow?.packageName?.toString()
                        try { s.startActivity(vi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { fail("바로가기를 못 열었어요: ${e.message}"); return }
                        waitApp(s, null, before, 3500, g) { next(250) }; return
                    }
                    // 패키지 이름이 아니면(「하나은행」) 깔린 앱 이름에서 찾음
                    var pkg = app
                    var li = s.packageManager.getLaunchIntentForPackage(app)
                    if (li == null) {
                        val hits = Apps.find(s, app)
                        if (hits.size > 1) { fail("「$app」에 맞는 앱이 여러 개예요: ${hits.take(6).joinToString(", ") { it.label }}. 정확한 이름으로 open 하세요"); return }
                        hits.firstOrNull()?.let { pkg = it.pkg; li = s.packageManager.getLaunchIntentForPackage(pkg) }
                    }
                    val go = li
                    if (go == null) { fail("앱을 못 찾았어요: $app${Apps.near(s, app)}. 패키지 이름을 짐작하지 말고 앱 이름으로 open 하세요"); return }
                    s.startActivity(go.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); waitApp(s, pkg, null, 3000, g) { next(200) }; return
                }
                "tap" -> {
                    val before = print(s)
                    val r = tap(s, st)
                    // 화면이 아직 안 떴을 수 있으니 짧게 여러 번 더 찾아봄 (「tap?」은 잠깐만)
                    val opt = st.optBoolean("opt")
                    if (r == NOT_FOUND && retry < (if (opt) 2 else 7)) {
                        // 찾는 게 안 보이고 의견, 광고, 업데이트 같은 방해 창이 떠 있으면 먼저 닫고 같은 단계를 다시 (비서에게 묻는 왕복을 줄임)
                        if (!opt && retry >= 2 && dismissed < 3 && dismissPopup(s)) { dismissed++; ui.postDelayed({ exec(s, steps, i, shotFlag, 0, g) }, 600); return }
                        ui.postDelayed({ exec(s, steps, i, shotFlag, retry + 1, g) }, if (opt) 350 else 300); return
                    }
                    if (r == NOT_FOUND && opt) { next(100); return }   // 「tap?」: 창이 안 떴으면 그냥 다음
                    if (r == NOT_FOUND && dismissed < 3 && dismissPopup(s)) { dismissed++; ui.postDelayed({ exec(s, steps, i, shotFlag, 0, g) }, 600); return }
                    if (r.isNotEmpty()) { fail(r); return }
                    // 글은 찾아 눌렀는데 화면이 그대로면, 그 자리 가운데를 손가락처럼 한 번 더 (하나은행 검색 결과 등). 두 번 눌리면 안 되는 버튼은 뺌
                    val b = again; again = null
                    if (b != null) { val was = print(s); ui.postDelayed({
                        if (g != gen || stopped()) return@postDelayed
                        if (print(s) == was && was == before) poke(s, b)
                        next(250) }, 650); return }
                    next(300); return
                }
                // 꾹 누르기, 화면 밀기, 끌어다 놓기 (도연님 허락 2026-12-30). 금지 버튼 잠금은 누르기와 똑같이 지킴
                "hold" -> {
                    val r = locate(s, st); if (r == null) { if (retry < 6) ui.postDelayed({ exec(s, steps, i, shotFlag, retry + 1, g) }, 300) else fail(NOT_FOUND); return }
                    banned(s, r)?.let { fail(it); return }
                    Live.move(s, r, "꾹 누르기") { if (g != gen || stopped()) return@move
                        var n = if (st.has("x")) null else s.rootInActiveWindow?.let { at(it, r) }; var d = 0
                        while (n != null && !n.isLongClickable && d < 5) { n = n.parent; d++ }
                        if (n?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) == true) next(550) else gesture(s, listOf(r.exactCenterX() to r.exactCenterY()), 750) { ok -> if (ok) next(450) else fail("꾹 못 눌렀어요") } }
                    return
                }
                "swipe" -> {
                    val dm = s.resources.displayMetrics; val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
                    val p = when (st.optString("dir")) { "left" -> listOf(w * .88f to h * .5f, w * .12f to h * .5f); "right" -> listOf(w * .12f to h * .5f, w * .88f to h * .5f)
                        "down" -> listOf(w * .5f to h * .3f, w * .5f to h * .78f); else -> listOf(w * .5f to h * .78f, w * .5f to h * .3f) }
                    Live.path(s, p[0].first, p[0].second, p[1].first, p[1].second, "밀기", 280)
                    gesture(s, p, 260) { ok -> if (ok) next(500) else fail("못 밀었어요") }; return
                }
                "drag" -> {
                    val pts = st.optJSONArray("pts") ?: JSONArray(); val a = if (pts.length() > 1) locate(s, pts.getJSONObject(0)) else null
                    if (a == null) { if (retry < 6) ui.postDelayed({ exec(s, steps, i, shotFlag, retry + 1, g) }, 300) else fail("끌 것을 못 찾았어요"); return }
                    val b = locate(s, pts.getJSONObject(1)); if (b == null) { if (retry < 6) ui.postDelayed({ exec(s, steps, i, shotFlag, retry + 1, g) }, 300) else fail("놓을 곳을 못 찾았어요"); return }
                    (banned(s, a) ?: trash(s, b))?.let { fail(it); return }
                    Live.move(s, a, "잡기") { if (g == gen && !stopped()) drag(s, a, b, (1 until pts.length()).map { pts.getJSONObject(it) }) { why -> if (why.isEmpty()) next(700) else fail(why) } }
                    return
                }
                "scroll" -> {
                    val list = biggestScrollable(s.rootInActiveWindow); Live.swipe(s, st.optString("dir", "down") == "up")
                    val act = if (st.optString("dir", "down") == "up") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    if (list == null || !list.performAction(act)) { fail("더 넘길 수 없어요"); return }
                    next(300); return
                }
                "back" -> { s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); next(300); return }
                "home" -> { s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); next(300); return }
                "type" -> {
                    val f = s.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(s.rootInActiveWindow)
                    if (f == null) { fail("글 넣을 칸이 없어요"); return }
                    Live.type(s, st.optString("text"), f.isPassword) {
                        if (g == gen && !stopped()) { f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, st.optString("text")) }); next(400) } }
                    return
                }
                "screen" -> { next(0); return }
                else -> { fail("모르는 동작: $op"); return }
            }
        } catch (e: Exception) { fail("실패: ${e.message}") }
    }

    /** 물음에 도연님이 단 답. 결과 맨 앞에 붙음 (화면에 적힌 같은 글과 헷갈리지 않게 화면 글에서는 지움) */
    private var said = ""
    private const val ANSWER = "[도연님 답]"
    /** note 단계로 모아 둔 화면 글 */
    private val notes = ArrayList<String>()
    @Volatile private var startAt = 0L
    /** 지시가 서버에 적힌 시각 (받기까지 걸린 시간 재기) */
    @Volatile private var orderAt = 0L
    /** 방금 글로 찾아 누른 자리 (화면이 안 바뀌면 한 번 더 누를 곳). 두 번 누르면 안 되는 버튼이면 null */
    private var again: Rect? = null
    private val ONCE = Regex("보내|전송|결제|구매|송금|이체|신청|가입|해지|삭제|탈퇴|차단|신고|확인|동의|완료|제출|등록|발급|출금|입금|주문|예약|저장|좋아요|send|pay|submit|ok", RegexOption.IGNORE_CASE)
    /** A|B|C 중 화면에 보이는 첫 번째 */
    private fun seen(s: ActivityLogService, t: String): String? { val root = s.rootInActiveWindow ?: return null
        return t.split('|').map { it.trim() }.firstOrNull { it.isNotEmpty() && pick(root, it) != null } }
    /** 이 글이 보일 때까지 뒤로 (앱이 예전에 보던 화면으로 열릴 때). 뒤로 가다 앱이 닫히면 한 번 다시 엶 */
    private fun backTo(s: ActivityLogService, to: String, g: Int, done: (String) -> Unit) {
        val home = s.rootInActiveWindow?.packageName?.toString(); var n = 0; var reopened = false
        fun look(until: Long) {
            if (stopped() || g != gen) return
            lastStep = System.currentTimeMillis()
            if (seen(s, to) != null) { done(""); return }
            if (System.currentTimeMillis() < until) { ui.postDelayed({ look(until) }, 150); return }
            val cur = s.rootInActiveWindow?.packageName?.toString()
            if (home != null && cur != null && cur != home) {
                val go = if (reopened) null else s.packageManager.getLaunchIntentForPackage(home)
                if (go == null) { done("뒤로 가다가 앱이 닫혔어요"); return }
                reopened = true; s.startActivity(go.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); look(System.currentTimeMillis() + 4000); return
            }
            if (reopened || n >= 7) { done("뒤로 ${n}번 갔는데 「$to」 글이 안 보여요"); return }
            n++; s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); look(System.currentTimeMillis() + 900)
        }
        look(System.currentTimeMillis() + 1200)
    }
    /** 화면이 바뀌었는지 볼 때 쓰는 지문 (글과 자리) */
    private fun print(s: ActivityLogService): Int { val root = s.rootInActiveWindow ?: return 0; var h = 7; val r = Rect()
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40) return
            if (n.isVisibleToUser) { val v = n.text ?: n.contentDescription; if (v != null) { n.getBoundsInScreen(r); h = h * 31 + v.toString().hashCode(); h = h * 31 + r.top; h = h * 31 + (if (n.isSelected || n.isChecked) 1 else 0) } }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return h }
    private fun poke(s: ActivityLogService, b: Rect) { val p = Path().apply { moveTo(b.exactCenterX(), b.exactCenterY()) }
        s.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null) }

    /** 길안내 중 잘못 들어간 화면을 되돌린 횟수 (한 번 실행에 최대 2번) */
    private var strayFixed = 0
    /** 길안내 단계에서 나오면 안 되는 화면: 네이버지도 「지하철노선도」 (지하철 탭이 마지막 화면으로 남아 있을 때) */
    private fun stray(s: ActivityLogService): Boolean {
        val root = s.rootInActiveWindow ?: return false
        if (root.packageName?.toString() != "com.nhn.android.nmap") return false
        return findText(root, "지하철노선도") != null && findText(root, "전체 노선") != null
    }

    /** 한 단계에서 방해 창을 닫은 횟수 (무한 반복 막기) */
    private var dismissed = 0
    /**
     * 흔한 방해 창(의견 보내기, 평가, 광고, 업데이트, 즐겨찾기 추가할까요 등)을 닫음. 닫았으면 true.
     * 「닫기, 나중에, 괜찮아요, 아니요」 같은 거절 버튼만 누르고, 보내기, 결제, 삭제, 확인 같은 건 절대 안 누름.
     * 그런 버튼이 없어도 방해 창 문구가 보이면 뒤로 가기 한 번.
     */
    private fun dismissPopup(s: ActivityLogService): Boolean {
        val root = s.rootInActiveWindow ?: return false
        var btn: AccessibilityNodeInfo? = null; var sign = false
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40) return
            if (n.isVisibleToUser) {
                val v = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
                if (btn == null && v.isNotEmpty() && DISMISS.matches(v) && !BLOCK_ALWAYS.matches(v)) btn = n
                if (!sign && v.isNotEmpty() && POPUP.containsMatchIn(v)) sign = true
            }
            for (k in 0 until n.childCount) walk(n.getChild(k), d + 1) }
        walk(root, 0)
        val b = btn
        if (b != null && (sign || STRONG_DISMISS.matches((b.text ?: b.contentDescription).toString().trim()))) {
            var c: AccessibilityNodeInfo? = b; var d = 0
            while (c != null && !c.isClickable && d < 6) { c = c.parent; d++ }
            if (c?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
            val r = Rect(); b.getBoundsInScreen(r)
            val p = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
            return s.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null)
        }
        if (sign) return s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        return false
    }

    /** 글자가 보일 때까지 목록을 넘기며 찾아서 누름 (최대 12번 넘김) */
    private fun find(s: ActivityLogService, text: String, n: Int, done: (String) -> Unit) {
        if (stopped()) return
        val root = s.rootInActiveWindow ?: run { ui.postDelayed({ find(s, text, n + 1, done) }, 500); return }
        pick(root, text)?.let { p -> val b = Rect(); p.getBoundsInScreen(b); Live.move(s, b, text.take(16)) { if (!stopped()) done(tap(s, JSONObject().put("text", text))) }; return }
        if (n >= 12) { done("「$text」이(가) 화면에 안 보여요"); return }
        val list = biggestScrollable(root)
        if (n > 0 && (list == null || !list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))) { done("「$text」을(를) 끝까지 넘겨도 못 찾았어요"); return }
        ui.postDelayed({ find(s, text, n + 1, done) }, if (n == 0) 400 else 550)
    }

    /** 화면을 글(+필요하면 사진)로 비서에게 보고 */
    private fun sendScreen(s: ActivityLogService, head0: String, shotFlag: Boolean, auto: Boolean = true) {
        if (stopped()) return
        Live.thinking(s)
        val now = System.currentTimeMillis()
        val sec = { ms: Long -> "%.1f".format(ms / 1000.0) }
        val time = (if (orderAt > 0 && startAt - orderAt in 0..120_000) "지시 받기 ${sec(startAt - orderAt)}초, " else "") + "폰 조작 ${sec(now - startAt)}초"
        val txt = screen(s) + "\n[시간] $time"
        val head = "[폰 화면] $said$head0" + if (notes.isEmpty()) "" else notes.joinToString("\n") + "\n[지금 화면] "
        notes.clear(); said = ""
        if (reply != null) { showPill(s, "모찌가 화면을 보고 다음을 정하는 중"); finishLocal(head + txt + if (last.size < 8) "\n(글이 적게 잡혀요. 필요하면 phone shot)" else "")
            ui.removeCallbacks(autoHide); ui.postDelayed(autoHide, 45_000); return }
        // 글로 잡히는 게 적으면(카톡 목록처럼) 화면 사진도 같이 보냄 → 비서가 사진을 보고 좌표로 누름
        if (android.os.Build.VERSION.SDK_INT >= 30 && (shotFlag || (auto && last.size < 15))) {
            hidePill(); Live.hide(true)
            ui.postDelayed({ shot(s) { f -> Live.hide(false)
                showPill(s, "모찌가 화면을 보고 다음을 정하는 중")
                Thread {
                    val id = if (f != null) Files.uploadFileId(s, Prefs(s).viewKey, f, "폰 화면") else ""
                    report(s, head + txt + if (id.isNotEmpty()) "\n[화면 사진: file $id — 글 목록에 없는 건 사진을 보고 tap --x --y (0~1000 비율)로]" else "")
                }.start()
            } }, 120)
        } else { showPill(s, "모찌가 화면을 보고 다음을 정하는 중"); Thread { report(s, head + txt) }.start() }
        ui.removeCallbacks(autoHide); ui.postDelayed(autoHide, 45_000)
    }

    private val autoHide = Runnable { ActivityLogService.live()?.let {
        // 음성으로 대화 중이면 표시는 남겨 둠 (계속 듣는 중)
        if (VoicePill.active) showPill(it, "모찌가 다음 일을 정하는 중, 말씀하시면 들어요") else hidePill()
        it.relockAll() } }

    /** 카톡 공유창에서 미리 선택된 대상(「선택함, …」)을 모두 해제 */
    private fun clearPicked(s: ActivityLogService) {
        val root = s.rootInActiveWindow ?: return
        for (n in picked(root)) { var c: AccessibilityNodeInfo? = n; var d = 0
            while (c != null && !c.isClickable && d < 4) { c = c.parent; d++ }
            c?.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }
    private fun picked(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40) return
            val t = (n.contentDescription ?: n.text)?.toString().orEmpty()
            if (t.startsWith("선택함")) out.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return out
    }
    private var sentTo = ""
    /** 보내기 버튼 (「보내기」「1 보내기」「전송」 등) */
    private val SEND = Regex("^(\\d+\\s*)?(보내기|전송|send)$|^(\\d+\\s*)보내기$", RegexOption.IGNORE_CASE)

    /** 번호(지난 화면의 n번) 또는 글자로 누르기 */
    private val TRASH = Regex("삭제|제거|휴지통|설치 ?해제|uninstall|remove|delete|trash", RegexOption.IGNORE_CASE)
    /** 이 자리가 금지 버튼이면 그 까닭 */
    private fun banned(s: ActivityLogService, r: Rect): String? { val root = s.rootInActiveWindow ?: return null
        return labelsAt(root, r.centerX(), r.centerY()).firstOrNull { BLOCK_ALWAYS.matches(it) || SEND.matches(it) }?.let { "「$it」은 주인이 직접 눌러야 해서 안 눌렀어요" } }
    /** 휴지통, 「삭제」 자리에는 놓지 않음 */
    private fun trash(s: ActivityLogService, r: Rect): String? { val root = s.rootInActiveWindow ?: return null
        return labelsAt(root, r.centerX(), r.centerY()).firstOrNull { it.length <= 20 && TRASH.containsMatchIn(it) }?.let { "「$it」 자리에는 끌어다 놓지 않아요 (주인이 직접)" } }
    private fun line(p: List<Pair<Float, Float>>) = Path().apply { moveTo(p[0].first, p[0].second); p.drop(1).forEach { lineTo(it.first, it.second) } }
    private fun cb(done: (Boolean) -> Unit) = object : AccessibilityService.GestureResultCallback() { override fun onCompleted(d: GestureDescription?) { done(true) }; override fun onCancelled(d: GestureDescription?) { done(false) } }
    private fun gesture(s: ActivityLogService, p: List<Pair<Float, Float>>, ms: Long, done: (Boolean) -> Unit) {
        if (!s.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(line(p), 0, ms)).build(), cb(done), ui)) done(false) }
    /**
     * 꾹 잡고 → 들르는 곳마다 옮겨서 머물고 → 마지막에 놓기. 어느 방향이든 됨.
     * 첫 자리는 잡기 전에 찾아 둠 (꾹 누르면 뜨는 메뉴가 가려서). 가장자리에 머물면 옆 페이지로 넘어가므로, 그다음 자리는 그때 화면에서 새로 찾음.
     * 휴지통, 「삭제」는 잡은 뒤에야 생기기도 해서 잡기 전과 놓기 바로 전에 확인하고, 그 자리면 처음 자리로 돌아가 내려놓음 (좌표로 끌 때도 같음)
     */
    private fun drag(s: ActivityLogService, a: Rect, first: Rect, to: List<JSONObject>, done: (String) -> Unit) {
        val x0 = a.exactCenterX(); val y0 = a.exactCenterY(); var x = x0; var y = y0
        var cur = GestureDescription.StrokeDescription(line(listOf(x to y)), 0, 750, true)
        fun step(st: GestureDescription.StrokeDescription, then: (Boolean) -> Unit) { cur = st; if (!s.dispatchGesture(GestureDescription.Builder().addStroke(st).build(), cb(then), ui)) then(false) }
        fun home(why: String) { val p = if (x == x0 && y == y0) listOf(x to y) else listOf(x to y, x0 to y0); step(cur.continueStroke(line(p), 0, 260, false)) { done(why) } }
        fun leg(k: Int) {
            if (stopped()) { home("멈췄어요"); return }
            val r = if (k == 0) first else locate(s, to[k]); if (r == null) { home("놓을 곳을 못 찾아서 제자리에 뒀어요"); return }
            val nx = r.exactCenterX(); val ny = r.exactCenterY(); val last = k == to.size - 1; val stay = to[k].optLong("hold", if (last) 700 else 900).coerceIn(100, 5000)
            Live.path(s, x, y, nx, ny, "끌기", 620)
            step(cur.continueStroke(line(listOf(x to y, nx to ny)), 0, 620, true)) { ok -> x = nx; y = ny
                if (!ok) { done("끌다가 놓쳤어요"); return@step }
                step(cur.continueStroke(line(listOf(x to y)), 0, stay, true)) { ok2 ->
                    if (!ok2) { done("끌다가 놓쳤어요"); return@step }
                    if (!last) { leg(k + 1); return@step }
                    val bad = trash(s, r); if (bad != null || stopped()) { home(bad ?: "멈췄어요"); return@step }
                    step(cur.continueStroke(line(listOf(x to y)), 0, 40, false)) { ok3 -> done(if (ok3) "" else "놓지 못했어요") } } }
        }
        step(cur) { ok -> if (ok) leg(0) else done("꾹 잡지 못했어요") }
    }
    /** 마우스가 이미 그 자리에 간 단계 (세대:번호) */
    private var movedKey = ""
    private fun locate(s: ActivityLogService, a: JSONObject): Rect? {
        val root = s.rootInActiveWindow ?: return null; val n = a.optInt("n", 0)
        if (a.has("x") && a.has("y")) { val dm = s.resources.displayMetrics; val x = (a.optDouble("x") / 1000 * dm.widthPixels).toInt(); val y = (a.optDouble("y") / 1000 * dm.heightPixels).toInt(); return Rect(x, y, x, y) }
        if (n in 1..last.size) return last[n - 1]
        return a.optString("text").split('|').map { it.trim() }.filter { it.isNotEmpty() }.firstNotNullOfOrNull { pick(root, it) }?.let { Rect().apply { it.getBoundsInScreen(this) } }
    }
    /** 좌표로 누를 자리에 있는 버튼 글 (사진만 보고 누를 때도 금지 버튼을 알아보게) */
    private fun labelsAt(root: AccessibilityNodeInfo, x: Int, y: Int): List<String> {
        var hit: AccessibilityNodeInfo? = null; var area = Long.MAX_VALUE; val r = Rect()
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40) return
            n.getBoundsInScreen(r); val a = r.width().toLong() * r.height()
            if (n.isVisibleToUser && r.contains(x, y) && a in 1..area && (n.isClickable || n.text != null || n.contentDescription != null)) { hit = n; area = a }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0)
        val out = ArrayList<String>(); var p = hit; var d = 0
        while (p != null && d < 3) { listOf(p.text, p.contentDescription).forEach { t -> if (t != null) out.add(t.toString().trim()) }; if (p.isClickable) { for (i in 0 until p.childCount) p.getChild(i)?.let { k -> (k.text ?: k.contentDescription)?.let { out.add(it.toString().trim()) } }; break }; p = p.parent; d++ }
        return out
    }
    private fun tap(s: ActivityLogService, a: JSONObject): String {
        again = null
        val root = s.rootInActiveWindow ?: return "화면을 못 읽었어요"
        // 화면 사진을 보고 좌표로 누르기 (0~1000 비율)
        if (a.has("x") && a.has("y")) {
            val dm = s.resources.displayMetrics
            val px = a.optDouble("x") / 1000 * dm.widthPixels; val py = a.optDouble("y") / 1000 * dm.heightPixels
            labelsAt(root, px.toInt(), py.toInt()).firstOrNull { BLOCK.matches(it) || SEND.matches(it) }?.let { return if (allowSend && SEND.matches(it)) "「$it」은 좌표 말고 글자로 눌러 주세요 (tap $it)" else "「$it」은 주인이 직접 눌러야 해서 안 눌렀어요" }
            val p = Path().apply { moveTo(px.toFloat(), py.toFloat()) }
            return if (s.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null)) "" else "못 눌렀어요"
        }
        val n = a.optInt("n", 0); val want = a.optString("text")
        var target: AccessibilityNodeInfo? = null; var box: Rect? = null
        if (n in 1..last.size) { box = last[n - 1]; target = at(root, box) }
        else if (want.isNotEmpty()) target = want.split('|').map { it.trim() }.filter { it.isNotEmpty() }.firstNotNullOfOrNull { pick(root, it) }?.also { box = Rect().apply { it.getBoundsInScreen(this) } }
        if (target == null && box == null) return NOT_FOUND
        // 보내기·결제 같은 버튼은 절대 안 누름
        var x = target; var d = 0
        val block = if (allowSend) BLOCK_ALWAYS else BLOCK
        while (x != null && d < 4) { val t = (x.text ?: x.contentDescription)?.toString()?.trim().orEmpty(); if (block.matches(t)) return "「$t」은 주인이 직접 눌러야 해서 안 눌렀어요"; x = x.parent; d++ }
        // 보내기: 받는 사람이 꼭 1명일 때만, 그리고 화면의 진짜 버튼을 누를 때만 (좌표로 대신 누르지 않음)
        val tt = (target?.text ?: target?.contentDescription)?.toString()?.trim().orEmpty()
        val isSend = SEND.matches(tt)
        if (isSend) {
            if (!allowSend) return "「$tt」은 주인이 직접 눌러야 해서 안 눌렀어요"
            // 같은 사람이 목록·위쪽 칩에 두 번 나올 수 있어 이름으로 셈
            val who = picked(root).map { (it.contentDescription ?: it.text).toString().removePrefix("선택함").trim(',', ' ') }.toSet()
            val cnt = who.size; sentTo = who.firstOrNull().orEmpty()
            val num = Regex("^(\\d+)").find(tt)?.groupValues?.get(1)?.toIntOrNull()
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg !in AppLog.MESSENGERS) return "메신저가 아닌 앱의 「$tt」은 송금일 수 있어서 안 눌렀어요"
            // 이미 열린 대화방에서 보내기: 받는 사람을 고르는 화면이 아니고 글 쓰는 칸이 있을 때. 카톡 송금 화면의 「보내기」는 안 됨 (대화방 버튼은 「전송」)
            val room = cnt == 0 && num == null && shareText.isEmpty() && shareFiles.isEmpty() && findEditable(root) != null && !(pkg == "com.kakao.talk" && !tt.equals("전송", true))
            if (!room && (cnt != 1 || (num != null && num != 1))) return "받는 사람이 ${maxOf(cnt, num ?: 0)}명 선택돼 있어서 안 보냈어요 (1명만 골라야 보냄)"
        }
        var c = target; d = 0
        while (c != null && !c.isClickable && d < 6) { c = c.parent; d++ }
        if (c?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { if (isSend) Pet.sent(s, sentTo)
            var danger = false; var y = target; var e = 0
            while (y != null && e < 4) { if (ONCE.containsMatchIn((y.text ?: y.contentDescription)?.toString().orEmpty())) danger = true; if (y === c) break; y = y.parent; e++ }
            again = if (isSend || allowSend || danger || tt.isEmpty()) null else box
            return "" }
        if (isSend || target == null && allowSend) return "보내기 버튼을 못 눌렀어요 (글자로 「tap 보내기」를 써 주세요)"
        val b = box ?: return "못 눌렀어요"
        val p = Path().apply { moveTo(b.exactCenterX(), b.exactCenterY()) }
        return if (s.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null)) "" else "못 눌렀어요"
    }

    /** 화면 사진 (가로 1080 이하 JPEG) */
    private fun shot(s: ActivityLogService, done: (java.io.File?) -> Unit) {
        if (s.rootInActiveWindow?.let { authScreen(it) } == true) { done(null); return }   // 비밀번호, 인증번호 화면은 안 찍음
        try {
            s.takeScreenshot(android.view.Display.DEFAULT_DISPLAY, s.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    val f = try {
                        val hw = android.graphics.Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                        val bm = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false); r.hardwareBuffer.close()
                        if (bm == null) null else {
                            val k = minOf(1f, 720f / bm.width)
                            val sc = if (k < 1f) android.graphics.Bitmap.createScaledBitmap(bm, (bm.width * k).toInt(), (bm.height * k).toInt(), true) else bm
                            java.io.File(s.cacheDir, "phone_screen.jpg").also { o -> o.outputStream().use { sc.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, it) } }
                        }
                    } catch (_: Exception) { null }
                    done(f)
                }
                override fun onFailure(code: Int) { done(null) }
            })
        } catch (_: Exception) { done(null) }
    }

    private fun at(root: AccessibilityNodeInfo, box: Rect): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40) return
            val r = Rect(); n.getBoundsInScreen(r); if (r == box) hit = n
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return hit
    }
    private const val NOT_FOUND = "누를 곳을 못 찾았어요"

    /** 글자로 칸 고르기: 똑같은 것 > 그 글자로 시작 > 그 글자를 품은 것 중 가장 짧은 것 (띄어쓰기 무시) */
    private fun pick(root: AccessibilityNodeInfo, t: String): AccessibilityNodeInfo? {
        val want = t.replace(" ", ""); if (want.isEmpty()) return null
        var best: AccessibilityNodeInfo? = null; var score = 0; var len = Int.MAX_VALUE
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40) return
            if (n.isVisibleToUser) {
                val v = (n.text ?: n.contentDescription)?.toString()?.replace(Regex("\\s+"), "").orEmpty()
                val sc = when { v == want -> 3; v.startsWith(want) -> 2; v.contains(want) -> 1; else -> 0 }
                if (sc > score || (sc == score && sc > 0 && v.length < len)) { best = n; score = sc; len = v.length }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return best
    }

    private fun findText(root: AccessibilityNodeInfo, t: String): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40 || hit != null) return
            val s = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty(); if (s == t || (t.length >= 3 && s.contains(t))) { hit = n; return }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return hit
    }
    private fun findEditable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40 || hit != null) return
            if (n.isEditable && !n.isPassword) { hit = n; return }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return hit
    }
    private fun biggestScrollable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null; var area = 0
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 30) return
            if (n.isScrollable) { val r = Rect(); n.getBoundsInScreen(r); if (r.width() * r.height() > area) { area = r.width() * r.height(); best = n } }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return best
    }

    /** 음성 인식이 잘 알아듣게 넣어 줄 이름들: 메신저 화면에서 본 짧은 이름(방·사람) */
    fun words(ctx: Context): List<String> =
        (listOf("령기오빠", "령기 오빠", "도연", "비서", "카톡", "보관함") + (ctx.getSharedPreferences("acts", Context.MODE_PRIVATE).getString("words", "") ?: "").split('\n')).filter { it.isNotBlank() }.distinct().take(100)

    private fun learn(ctx: Context, names: List<String>) {
        val sp = ctx.getSharedPreferences("acts", Context.MODE_PRIVATE)
        val cur = (sp.getString("words", "") ?: "").split('\n').filter { it.isNotBlank() }
        val add = names.map { it.replace(Regex("\\(.*?\\)"), "").trim() }.filter { it.length in 2..20 && !it.any { c -> c.isDigit() } }
        sp.edit().putString("words", (add + cur).distinct().take(94).joinToString("\n")).apply()
    }

    /** 비밀번호나 인증번호를 넣는 화면인지 (칸에 적힌 값은 안 봄) */
    private fun authScreen(root: AccessibilityNodeInfo): Boolean {
        var pw = false; var word = false; var box = false
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40 || pw) return
            if (n.isVisibleToUser) { if (n.isPassword) pw = true; if (n.isEditable) { box = true; if (Auth.secret(n.hintText?.toString().orEmpty())) word = true }
                else if (!word) (n.text ?: n.contentDescription)?.toString()?.let { if (it.length <= 60 && Auth.secret(it)) word = true } }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return pw || (word && box)
    }

    /** 지금 화면을 번호 붙은 글 목록으로 (비밀번호 칸 제외, 긴 숫자는 가림). ▸ = 누를 수 있음 */
    private fun screen(s: ActivityLogService): String {
        val root = s.rootInActiveWindow ?: return "화면을 못 읽었어요"
        val pkg = root.packageName?.toString().orEmpty()
        val app = try { s.packageManager.getApplicationLabel(s.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val items = mutableListOf<Pair<Rect, String>>()
        val auth = authScreen(root)
        fun clickable(n: AccessibilityNodeInfo): Boolean { var x: AccessibilityNodeInfo? = n; var d = 0; while (x != null && d < 4) { if (x.isClickable) return true; x = x.parent; d++ }; return false }
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40 || items.size >= 90) return
            if (n.isVisibleToUser && !n.isPassword) {
                // 비밀번호, 인증번호를 넣는 화면이면 칸에 적힌 글과 숫자판은 안 읽음
                val raw = if (auth && n.isEditable && !n.isShowingHintText) n.hintText ?: "(적힌 글은 안 읽음)" else n.text ?: n.contentDescription
                val t = Auth.hide(raw?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()).replace(ANSWER, "")
                if (t.isNotEmpty() && t.length <= 200 && !(auth && t.length <= 8 && t.all { it.isDigit() || it == ' ' })) { val r = Rect(); n.getBoundsInScreen(r)
                    items.add(r to ((if (n.isEditable) "[입력칸] " else "") + AppLog.mask(t) + if (clickable(n)) " ▸" else "")) }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0)
        items.sortWith(compareBy({ it.first.top / 20 }, { it.first.left }))
        last = items.map { it.first }
        if (pkg in AppLog.MESSENGERS) learn(s, items.map { it.second.removeSuffix(" ▸") })
        return "$app ($pkg)\n" + items.mapIndexed { i, p -> "${i + 1}. ${p.second}" }.joinToString("\n")
    }

    private fun report(ctx: Context, text: String) {
        if (reply != null) { finishLocal(text); return }
        val p = Prefs(ctx); val k = p.viewKey; if (k.isEmpty()) return
        try {
            Sender.post(p.url, JSONObject().put("rpc", "apiAssist").put("h", p.key).put("k", k).put("args", JSONArray().put("ask").put(text.take(12000))))
            ReplyWorker.start(ctx, k)   // 비서의 다음 지시를 받음
        } catch (_: Exception) {}
    }

    // ── 화면 위 표시 「모찌가 폰을 다루는 중 · 멈추기」 (접근성 표시창이라 다른 앱 조작을 안 막음) ──
    private fun showPill(s: ActivityLogService, t: String) {
        Pet.poke("work", 8000)
        if (pill != null) { pillText?.text = t; return }
        val dp = s.resources.displayMetrics.density
        val tv = TextView(s).apply { text = t; textSize = 13f; setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener { val v = !Live.on(s); Live.set(s, v); android.widget.Toast.makeText(s, if (v) "실시간 보기를 켰어요" else "실시간 보기를 껐어요", android.widget.Toast.LENGTH_SHORT).show() } }
        val stop = TextView(s).apply { text = "  멈추기"; textSize = 13f; setTextColor(0xFFFFD54F.toInt()); paint.isFakeBoldText = true
            setOnClickListener { stoppedAt = System.currentTimeMillis(); gen++; hidePill(); s.relockAll(); s.stopGrab(); VoicePill.stop()
                Thread { report(s, "[폰 화면] 주인이 「멈추기」를 눌러서 폰 조작을 멈췄어요.") }.start() } }
        val l = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply { setColor(0xE6222228.toInt()); cornerRadius = 40 * dp }
            addView(tv); addView(stop) }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = (90 * dp).toInt() }
        try { s.getSystemService(WindowManager::class.java).addView(l, lp); pill = l; pillText = tv } catch (_: Exception) {}
    }
    fun showStatus(s: ActivityLogService, t: String) = ui.post { showPill(s, t) }
    fun hidePill() {
        val l = pill ?: return; pill = null; pillText = null
        try { l.context.getSystemService(WindowManager::class.java).removeView(l) } catch (_: Exception) {}
    }
    fun stopped() = System.currentTimeMillis() - stoppedAt < 120_000
    /** 지금 폰 조작 중인지 (최근 2분 안에 단계를 실행함) */
    @Volatile var lastStep = 0L
    fun working() = System.currentTimeMillis() - lastStep < 8_000
    fun busy() = System.currentTimeMillis() - lastStep < 120_000
}
