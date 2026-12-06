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
 * 조작하는 동안 화면 위에 「비서가 폰을 다루는 중 · 멈추기」 표시가 뜨고, 멈추기를 누르면 바로 그만둠.
 */
object PhoneAgent {
    private val ui = Handler(Looper.getMainLooper())
    private val BLOCK = Regex("^(전송|보내기|send|결제|결제하기|구매|구매하기|송금|이체|삭제|삭제하기|나가기|채팅방 나가기|차단|신고|탈퇴|확인 후 송금)$", RegexOption.IGNORE_CASE)
    private var last = listOf<Rect>()
    @Volatile private var stoppedAt = 0L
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
        val s = ActivityLogService.live() ?: run { report(ctx, "[폰 화면] 폰 조작을 못 했어요: 「화면 가져오기 버튼」(접근성)이 꺼져 있어요. 주인에게 켜 달라고 하세요."); return "noperm" }
        if (System.currentTimeMillis() - stoppedAt < 120_000) { report(ctx, "[폰 화면] 주인이 「멈추기」를 눌러서 폰 조작을 멈췄어요. 다시 할지 주인에게 물어보세요."); return "stopped" }
        ui.post { run(s, a) }
        return "ok"
    }

    private fun run(s: ActivityLogService, a: JSONObject) {
        val op = a.optString("op")
        val say = a.optString("note").ifEmpty { when (op) { "open" -> "앱 여는 중"; "tap" -> "누르는 중"; "scroll" -> "넘기는 중"; "back" -> "뒤로"; "type" -> "입력하는 중"; "grab" -> "대화 가져오는 중"; else -> "화면 보는 중" } }
        showPill(s, "비서가 폰을 다루는 중 · $say")
        s.unlockAll()
        var result = ""
        try {
            when (op) {
                "open" -> {
                    val pkg = a.optString("app")
                    val li = s.packageManager.getLaunchIntentForPackage(pkg)
                    if (li == null) result = "앱을 못 찾았어요: $pkg" else s.startActivity(li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                "tap" -> result = tap(s, a)
                "scroll" -> {
                    val list = biggestScrollable(s.rootInActiveWindow)
                    val act = if (a.optString("dir", "down") == "up") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    if (list == null || !list.performAction(act)) result = "더 넘길 수 없어요"
                }
                "back" -> s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                "home" -> s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                "type" -> {
                    val f = s.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(s.rootInActiveWindow)
                    if (f == null) result = "글 넣을 칸이 없어요"
                    else f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, a.optString("text")) })
                }
                "grab" -> { hidePill(); val v = voice || a.optBoolean("voice"); voice = false; s.grabFor(a.optString("then", "정리해 주세요"), v); return }
                "screen" -> {}
                else -> result = "모르는 동작: $op"
            }
        } catch (e: Exception) { result = "실패: ${e.message}" }
        // 화면이 바뀔 시간을 주고 새 화면을 보고
        ui.postDelayed({
            if (System.currentTimeMillis() - stoppedAt < 120_000) return@postDelayed
            val txt = screen(s)
            Thread { report(s, "[폰 화면] " + (if (result.isNotEmpty()) "($result) " else "") + txt) }.start()
            showPill(s, "비서가 화면을 보고 다음을 정하는 중")
            ui.removeCallbacks(autoHide); ui.postDelayed(autoHide, 45_000)
        }, if (op == "open") 2200 else 1300)
    }

    private val autoHide = Runnable { ActivityLogService.live()?.let { hidePill(); it.relockAll() } }

    /** 번호(지난 화면의 n번) 또는 글자로 누르기 */
    private fun tap(s: ActivityLogService, a: JSONObject): String {
        val root = s.rootInActiveWindow ?: return "화면을 못 읽었어요"
        val n = a.optInt("n", 0); val want = a.optString("text")
        var target: AccessibilityNodeInfo? = null; var box: Rect? = null
        if (n in 1..last.size) { box = last[n - 1]; target = at(root, box) }
        else if (want.isNotEmpty()) target = findText(root, want)?.also { box = Rect().apply { it.getBoundsInScreen(this) } }
        if (target == null && box == null) return "누를 곳을 못 찾았어요"
        // 보내기·결제 같은 버튼은 절대 안 누름
        var x = target; var d = 0
        while (x != null && d < 4) { val t = (x.text ?: x.contentDescription)?.toString()?.trim().orEmpty(); if (BLOCK.matches(t)) return "「$t」은 주인이 직접 눌러야 해서 안 눌렀어요"; x = x.parent; d++ }
        var c = target; d = 0
        while (c != null && !c.isClickable && d < 6) { c = c.parent; d++ }
        if (c?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return ""
        val b = box ?: return "못 눌렀어요"
        val p = Path().apply { moveTo(b.exactCenterX(), b.exactCenterY()) }
        return if (s.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null)) "" else "못 눌렀어요"
    }

    private fun at(root: AccessibilityNodeInfo, box: Rect): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40) return
            val r = Rect(); n.getBoundsInScreen(r); if (r == box) hit = n
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return hit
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

    /** 지금 화면을 번호 붙은 글 목록으로 (비밀번호 칸 제외, 긴 숫자는 가림). ▸ = 누를 수 있음 */
    private fun screen(s: ActivityLogService): String {
        val root = s.rootInActiveWindow ?: return "화면을 못 읽었어요"
        val pkg = root.packageName?.toString().orEmpty()
        val app = try { s.packageManager.getApplicationLabel(s.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val items = mutableListOf<Pair<Rect, String>>()
        fun clickable(n: AccessibilityNodeInfo): Boolean { var x: AccessibilityNodeInfo? = n; var d = 0; while (x != null && d < 4) { if (x.isClickable) return true; x = x.parent; d++ }; return false }
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40 || items.size >= 90) return
            if (!n.isVisibleToUser) return
            if (!n.isPassword) {
                val t = (n.text ?: n.contentDescription)?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                if (t.isNotEmpty() && t.length <= 200) { val r = Rect(); n.getBoundsInScreen(r)
                    items.add(r to ((if (n.isEditable) "[입력칸] " else "") + AppLog.mask(t) + if (clickable(n)) " ▸" else "")) }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0)
        items.sortWith(compareBy({ it.first.top / 20 }, { it.first.left }))
        last = items.map { it.first }
        return "$app ($pkg)\n" + items.mapIndexed { i, p -> "${i + 1}. ${p.second}" }.joinToString("\n")
    }

    private fun report(ctx: Context, text: String) {
        val p = Prefs(ctx); val k = p.viewKey; if (k.isEmpty()) return
        try {
            Sender.post(p.url, JSONObject().put("rpc", "apiAssist").put("h", p.key).put("k", k).put("args", JSONArray().put("ask").put(text.take(6000))))
            ReplyWorker.start(ctx, k)   // 비서의 다음 지시를 받음
        } catch (_: Exception) {}
    }

    // ── 화면 위 표시 「비서가 폰을 다루는 중 · 멈추기」 (접근성 표시창이라 다른 앱 조작을 안 막음) ──
    private fun showPill(s: ActivityLogService, t: String) {
        if (pill != null) { pillText?.text = t; return }
        val dp = s.resources.displayMetrics.density
        val tv = TextView(s).apply { text = t; textSize = 13f; setTextColor(0xFFFFFFFF.toInt()) }
        val stop = TextView(s).apply { text = "  멈추기"; textSize = 13f; setTextColor(0xFFFFD54F.toInt()); paint.isFakeBoldText = true
            setOnClickListener { stoppedAt = System.currentTimeMillis(); hidePill(); s.relockAll(); s.stopGrab()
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
}
