package com.ourhome.ledger

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/** 글자를 두벌식, 영문 자판의 어느 키로 치는지 */
object Keys {
    val ROWS = listOf("ㅂㅈㄷㄱㅅㅛㅕㅑㅐㅔ", "ㅁㄴㅇㄹㅎㅗㅓㅏㅣ", "ㅋㅌㅊㅍㅠㅜㅡ")
    private val EN = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private const val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private val JUNG = listOf("ㅏ", "ㅐ", "ㅑ", "ㅒ", "ㅓ", "ㅔ", "ㅕ", "ㅖ", "ㅗ", "ㅗㅏ", "ㅗㅐ", "ㅗㅣ", "ㅛ", "ㅜ", "ㅜㅓ", "ㅜㅔ", "ㅜㅣ", "ㅠ", "ㅡ", "ㅡㅣ", "ㅣ")
    private val JONG = listOf("", "ㄱ", "ㄲ", "ㄱㅅ", "ㄴ", "ㄴㅈ", "ㄴㅎ", "ㄷ", "ㄹ", "ㄹㄱ", "ㄹㅁ", "ㄹㅂ", "ㄹㅅ", "ㄹㅌ", "ㄹㅍ", "ㄹㅎ", "ㅁ", "ㅂ", "ㅂㅅ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ")
    private val SHIFT = mapOf('ㄲ' to 'ㄱ', 'ㄸ' to 'ㄷ', 'ㅃ' to 'ㅂ', 'ㅆ' to 'ㅅ', 'ㅉ' to 'ㅈ', 'ㅒ' to 'ㅐ', 'ㅖ' to 'ㅔ')

    /** 한 글자를 치는 키들 (자판에 없는 글자는 빈칸 = 스페이스 줄) */
    fun of(c: Char): String {
        if (c in '가'..'힣') { val n = c - '가'; return (CHO[n / 588].toString() + JUNG[n % 588 / 28] + JONG[n % 28]).map { SHIFT[it] ?: it }.joinToString("") }
        SHIFT[c]?.let { return it.toString() }
        if (ROWS.any { c in it }) return c.toString()
        val l = c.lowercaseChar(); EN.forEachIndexed { r, row -> val i = row.indexOf(l); if (i >= 0 && i < ROWS[r].length) return ROWS[r][i].toString() }
        return " "
    }
}

/**
 * 모찌가 폰에서 하는 일을 눈으로 보여 줌: 움직이는 마우스, 누르는 자리, 치는 글자(자판), 지금 하는 말과 도구, 도우미들.
 * 화면 위에 그리기만 하고 손길은 막지 않음. 사진 찍을 때는 잠깐 숨음.
 */
object Live {
    private val ui = Handler(Looper.getMainLooper())
    private var stage: Stage? = null
    private var panel: LinearLayout? = null
    private var head: TextView? = null; private var talk: TextView? = null; private var acts: TextView? = null; private var team: LinearLayout? = null
    private var state = ""; private var since = 0L; private var busyUntil = 0L; private var lastAt = 0L
    private var said = StringBuilder(); private var sayId = ""
    private val log = ArrayDeque<String>()
    private class Helper(val name: String, var doing: String, var done: Boolean = false)
    private val helpers = LinkedHashMap<String, Helper>()
    private val FACES = listOf("🐶", "🐰", "🐻", "🦊", "🐼", "🐸")
    /** 모찌와 직접 얘기하는 앱에서는 글이 거기 다 보이니 판을 숨김 */
    private val CHATS = setOf("com.anthropic.claude", "com.termux")

    private fun sp(c: Context) = c.getSharedPreferences("local", Context.MODE_PRIVATE)
    fun on(c: Context) = sp(c).getBoolean("live", true)
    fun set(c: Context, v: Boolean) { sp(c).edit().putBoolean("live", v).apply(); if (!v) ui.post { gone() } }

    // ── 폰 조작에서 부름 (모두 화면 스레드) ──
    fun act(s: ActivityLogService, icon: String, t: String) { if (!on(s)) return; push("$icon $t"); st("$icon $t"); show(s) }
    fun thinking(s: ActivityLogService) { if (!on(s)) return; st("생각하는 중"); show(s) }
    /** 마우스를 그 자리로 옮긴 뒤 then. 꺼져 있으면 바로 */
    fun move(s: ActivityLogService, r: Rect, label: String, then: () -> Unit) {
        if (!on(s)) { then(); return }
        show(s); stage?.go(r.exactCenterX(), r.exactCenterY(), label, then) ?: then()
    }
    fun path(s: ActivityLogService, x1: Float, y1: Float, x2: Float, y2: Float, l: String, ms: Long) { if (on(s)) { show(s); stage?.path(x1, y1, x2, y2, l, ms) } }
    fun swipe(s: ActivityLogService, up: Boolean) { if (on(s)) { show(s); stage?.swipe(up) } }
    fun type(s: ActivityLogService, t: String, secret: Boolean, then: () -> Unit) {
        if (!on(s)) { then(); return }
        push("⌨️ " + if (secret) "비밀 글자 (안 보여 줌)" else "「${t.take(40)}」"); st("글 쓰는 중"); show(s)
        stage?.type(if (secret) "•".repeat(minOf(t.length, 12)) else t, then) ?: then()
    }
    /** 화면 사진에 안 찍히게 */
    fun hide(h: Boolean) { val v = if (h) View.INVISIBLE else View.VISIBLE; stage?.visibility = v; panel?.visibility = v; hidden = h }
    private var hidden = false
    /** 물음 막대가 뜨면 판이 비켜 줌 */
    fun redraw() = ui.post { draw() }

    // ── 폰 안의 Claude가 보내는 것 (Claude Code 훅) ──
    fun hook(ctx: Context, j: JSONObject) { val s = ActivityLogService.live() ?: return; if (!on(ctx)) return; ui.post {
        val id = j.optString("agent_id"); val h = if (id.isEmpty()) null else helpers[id]
        when (j.optString("hook_event_name")) {
            "UserPromptSubmit" -> { helpers.clear(); log.clear(); said.setLength(0); push("🙋 " + line(j.optString("prompt"), 60)); st("생각하는 중") }
            "MessageDisplay" -> { if (j.optString("message_id") != sayId) { sayId = j.optString("message_id"); said.setLength(0) }; said.append(j.optString("delta")); if (state.isEmpty() || state == "생각하는 중") st("말하는 중") }
            "PreToolUse" -> { val d = tool(j.optString("tool_name"), j.optJSONObject("tool_input") ?: JSONObject())
                if (h != null) h.doing = d else if (d.isNotEmpty()) { push(d); st(d) } }
            "PostToolUse" -> st("생각하는 중")
            "SubagentStart" -> helpers[id] = Helper(FACES[helpers.size % FACES.size] + " 도우미 ${helpers.size + 1}", "시작했어요")
            "SubagentStop" -> h?.let { it.done = true; it.doing = "다 했어요"; ui.postDelayed({ helpers.remove(id); draw() }, 5000) }
            "Stop" -> { val m = j.optString("last_assistant_message"); if (m.isNotBlank()) { said.setLength(0); said.append(m) }; st("다 했어요"); busyUntil = System.currentTimeMillis() + 7000; show(s); return@post }
        }
        show(s) } }

    /** 도구 이름을 도연님이 알아볼 말로 */
    fun tool(name: String, a: JSONObject): String = when {
        name == "Bash" -> { val c = a.optString("command").trim(); when {
            c.startsWith("phone shot") -> "📸 화면 사진 찍기"; c.startsWith("phone apps") -> "📱 깔린 앱 보기"
            c.startsWith("phone") -> ""   // 폰 조작은 단계마다 따로 보임
            c.startsWith("ledger") -> "💰 가계부 보기 " + line(c.removePrefix("ledger"), 24)
            else -> "🖥️ " + line(a.optString("description").ifEmpty { c }, 44) } }
        name == "Read" -> if (a.optString("file_path").endsWith("screen.jpg")) "👀 화면 사진 보기" else "📖 " + a.optString("file_path").substringAfterLast('/') + " 읽기"
        name == "WebSearch" -> "🔎 「" + line(a.optString("query"), 30) + "」 검색"
        name == "WebFetch" -> "🌐 " + a.optString("url").substringAfter("//").substringBefore('/') + " 보기"
        name == "Agent" || name == "Task" -> "🙌 도우미 부르기: " + line(a.optString("description"), 30)
        name == "Edit" || name == "Write" -> "✏️ " + a.optString("file_path").substringAfterLast('/') + " 고치기"
        name == "TodoWrite" || name.startsWith("Task") || name == "ToolSearch" -> ""
        else -> "🔧 " + name.substringAfterLast("__")
    }
    private fun line(t: String, n: Int) = t.replace(Regex("\\s+"), " ").trim().let { if (it.length > n) it.take(n) + "…" else it }
    private fun push(t: String) { if (log.lastOrNull() == t) return; log.addLast(t); while (log.size > 3) log.removeFirst() }
    private fun st(t: String) { if (t.isEmpty()) return; if (state != t) { state = t; since = System.currentTimeMillis() }; busyUntil = System.currentTimeMillis() + 90_000 }

    // ── 그리기 ──
    private fun show(s: ActivityLogService) {
        lastAt = System.currentTimeMillis(); val wm = s.getSystemService(WindowManager::class.java); val dp = s.resources.displayMetrics.density
        val F = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (stage == null) try { val v = Stage(s); wm.addView(v, WindowManager.LayoutParams(MATCH_PARENT, MATCH_PARENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, F, PixelFormat.TRANSLUCENT)); stage = v } catch (_: Exception) {}
        if (panel == null) try {
            fun tv(sz: Float, c: Int, lines: Int) = TextView(s).apply { textSize = sz; setTextColor(c); maxLines = lines; ellipsize = TextUtils.TruncateAt.END; setPadding(0, (3 * dp).toInt(), 0, 0) }
            val p = LinearLayout(s).apply { orientation = LinearLayout.VERTICAL; setPadding((14 * dp).toInt(), (9 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
                background = GradientDrawable().apply { setColor(0xEB17181C.toInt()); cornerRadius = 18 * dp; setStroke((1 * dp).toInt(), 0x33FFFFFF) } }
            head = tv(13f, 0xFFFFD54F.toInt(), 1).also { it.paint.isFakeBoldText = true; p.addView(it) }
            talk = tv(14f, Color.WHITE, 3).also { p.addView(it) }
            acts = tv(12f, 0xFFB9C0CC.toInt(), 3).also { p.addView(it) }
            team = LinearLayout(s).apply { orientation = LinearLayout.VERTICAL }.also { p.addView(it) }
            wm.addView(p, WindowManager.LayoutParams(s.resources.displayMetrics.widthPixels - (20 * dp).toInt(), WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, F and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv(), PixelFormat.TRANSLUCENT)
                .apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = (34 * dp).toInt() }); panel = p
            ui.removeCallbacks(tick); ui.postDelayed(tick, 1000)
        } catch (_: Exception) {}
        draw()
    }
    private val tick = object : Runnable { override fun run() {
        if (panel == null) return
        if (System.currentTimeMillis() > busyUntil && !PhoneAgent.working()) { gone(); return }
        draw(); ui.postDelayed(this, 1000) } }
    private fun draw() {
        val p = panel ?: return
        val sec = (System.currentTimeMillis() - since) / 1000
        head?.text = "🐱 모찌  " + state + if (state != "다 했어요" && sec >= 2) "  ${sec}초" else ""
        val t = said.toString().replace(Regex("[*`#]"), "").replace(Regex("\\s+"), " ").trim()
        talk?.apply { text = if (t.length > 110) "…" + t.takeLast(110) else t; visibility = if (t.isEmpty()) View.GONE else View.VISIBLE }
        acts?.apply { text = log.joinToString("\n"); visibility = if (log.isEmpty()) View.GONE else View.VISIBLE }
        team?.apply { removeAllViews(); helpers.values.toList().takeLast(4).forEach { h -> addView(TextView(p.context).apply { textSize = 12f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTextColor(if (h.done) 0xFF7BD88F.toInt() else 0xFF9ECBFF.toInt()); text = "${h.name}  ${h.doing.ifEmpty { "일하는 중" }}" }) } }
        val pkg = ActivityLogService.live()?.rootInActiveWindow?.packageName?.toString()
        if (!hidden) p.visibility = if (pkg in CHATS || Ask.open) View.GONE else View.VISIBLE
    }
    fun gone() {
        ui.removeCallbacks(tick); val a = stage; val b = panel; stage = null; panel = null; state = ""; said.setLength(0); log.clear(); helpers.clear(); hidden = false
        listOf(a, b).forEach { v -> try { v?.context?.getSystemService(WindowManager::class.java)?.removeView(v) } catch (_: Exception) {} }
    }

    /** 화면 전체에 덮은 투명 판: 마우스, 물결, 자판 */
    private class Stage(c: Context) : View(c) {
        private val dp = resources.displayMetrics.density
        private var x0 = resources.displayMetrics.widthPixels * 0.5f; private var y0 = resources.displayMetrics.heightPixels * 0.6f
        private var label = ""; private var ripple = -1f; private var seen = 0L
        private var typed = ""; private var key = ' '; private var board = false
        private val trail = ArrayDeque<Pair<Float, Float>>()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG); private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13 * dp; color = Color.WHITE }
        private val arrow = Path().apply { moveTo(0f, 0f); lineTo(0f, 25f); lineTo(6.2f, 19.4f); lineTo(10.4f, 28.6f); lineTo(14.6f, 26.7f); lineTo(10.5f, 17.7f); lineTo(18.4f, 17.2f); close() }
        private val off = IntArray(2)
        private fun anim(ms: Long, f: (Float) -> Unit, end: () -> Unit) = ValueAnimator.ofFloat(0f, 1f).apply { duration = ms; interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { f(it.animatedValue as Float); seen = System.currentTimeMillis(); invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a: android.animation.Animator) { end() } }); start() }

        fun go(x: Float, y: Float, l: String, then: () -> Unit) {
            val sx = x0; val sy = y0; label = l; board = false; trail.clear()
            // 살짝 휘어서 움직임 (사람 손처럼)
            val mx = (sx + x) / 2 + (y - sy) * 0.12f; val my = (sy + y) / 2 - (x - sx) * 0.12f
            anim(260, { t -> val u = 1 - t; x0 = u * u * sx + 2 * u * t * mx + t * t * x; y0 = u * u * sy + 2 * u * t * my + t * t * y; trail.addLast(x0 to y0); while (trail.size > 14) trail.removeFirst() }) {
                then(); trail.clear(); anim(360, { t -> ripple = t }) { ripple = -1f; invalidate(); fade() } }
        }
        fun path(x1: Float, y1: Float, x2: Float, y2: Float, l: String, ms: Long) { label = l; board = false; trail.clear()
            anim(ms, { t -> x0 = x1 + (x2 - x1) * t; y0 = y1 + (y2 - y1) * t; trail.addLast(x0 to y0); while (trail.size > 18) trail.removeFirst() }) { trail.clear(); fade() } }
        fun swipe(up: Boolean) { val h = height * 0.22f; val sy = height * 0.55f; val x = width * 0.72f; label = if (up) "위로 넘기기" else "아래로 넘기기"; board = false
            anim(320, { t -> x0 = x; y0 = if (up) sy - h + 2 * h * t else sy + h - 2 * h * t; trail.addLast(x0 to y0); while (trail.size > 14) trail.removeFirst() }) { trail.clear(); fade() } }
        fun type(t: String, then: () -> Unit) {
            typed = ""; board = true; label = ""
            val seq = ArrayList<Pair<Char, Int>>(); t.forEachIndexed { i, ch -> Keys.of(ch).forEach { seq.add(it to i + 1) } }
            if (seq.isEmpty()) { then(); return }
            anim(minOf(1100L, 160L + seq.size * 42L), { f -> val k = seq[minOf(seq.size - 1, (f * seq.size).toInt())]; key = k.first; typed = t.take(k.second) }) { typed = t; then(); invalidate(); postDelayed({ board = false; invalidate(); fade() }, 700) }
        }
        private fun fade() { postDelayed({ if (System.currentTimeMillis() - seen > 2400) invalidate() }, 2600) }

        override fun onDraw(c: Canvas) {
            getLocationOnScreen(off); c.translate(-off[0].toFloat(), -off[1].toFloat())
            if (board) keyboard(c)
            if (System.currentTimeMillis() - seen > 2500 && ripple < 0) return
            trail.forEachIndexed { i, p -> fill.color = 0xFF3182F6.toInt(); fill.alpha = 12 + i * 9; c.drawCircle(p.first, p.second, (2 + i * 0.28f) * dp, fill) }
            if (ripple >= 0) { fill.color = 0xFF3182F6.toInt(); fill.alpha = ((1 - ripple) * 150).toInt(); c.drawCircle(x0, y0, (8 + ripple * 34) * dp, fill) }
            c.save(); c.translate(x0, y0); c.scale(dp * 1.15f, dp * 1.15f)
            fill.style = Paint.Style.FILL; fill.color = Color.BLACK; fill.alpha = 60; c.save(); c.translate(1.5f, 2.5f); c.drawPath(arrow, fill); c.restore()
            fill.color = 0xFF191919.toInt(); c.drawPath(arrow, fill); fill.style = Paint.Style.STROKE; fill.strokeWidth = 1.8f; fill.color = Color.WHITE; c.drawPath(arrow, fill); fill.style = Paint.Style.FILL; c.restore()
            if (label.isNotEmpty()) { val w = txt.measureText(label) + 20 * dp; val l = (x0 + 20 * dp).coerceAtMost(width - w - 8 * dp).coerceAtLeast(8 * dp); val t = (y0 + 30 * dp).coerceAtMost(height - 40 * dp)
                fill.color = 0xF03182F6.toInt(); c.drawRoundRect(RectF(l, t, l + w, t + 26 * dp), 13 * dp, 13 * dp, fill); txt.color = Color.WHITE; txt.textAlign = Paint.Align.LEFT; c.drawText(label, l + 10 * dp, t + 17.5f * dp, txt) }
        }
        private fun keyboard(c: Canvas) {
            val w = minOf(width.toFloat() - 24 * dp, 380 * dp); val l = (width - w) / 2; val h = 196 * dp; val t = height - h - 130 * dp
            fill.color = 0xF217181C.toInt(); c.drawRoundRect(RectF(l, t, l + w, t + h), 18 * dp, 18 * dp, fill)
            txt.textAlign = Paint.Align.LEFT; txt.textSize = 16 * dp; txt.color = Color.WHITE
            var s = typed; while (s.length > 1 && txt.measureText("⌨️ $s|") > w - 28 * dp) s = s.drop(1)
            c.drawText("⌨️ $s|", l + 14 * dp, t + 27 * dp, txt)
            val kw = (w - 20 * dp) / 10; txt.textAlign = Paint.Align.CENTER; txt.textSize = 14 * dp
            Keys.ROWS.forEachIndexed { r, row -> val x = l + 10 * dp + (10 - row.length) * kw / 2; row.forEachIndexed { i, ch -> cap(c, x + i * kw, t + (42 + r * 38) * dp, kw, ch.toString(), ch == key) } }
            cap(c, l + w * 0.27f, t + 156 * dp, w * 0.46f, "", key == ' ')
            txt.textSize = 13 * dp
        }
        private fun cap(c: Canvas, x: Float, y: Float, w: Float, s: String, on: Boolean) {
            fill.color = if (on) 0xFFFFD54F.toInt() else 0xFF2D3038.toInt(); val up = if (on) 2 * dp else 0f
            c.drawRoundRect(RectF(x + 2 * dp, y - up, x + w - 2 * dp, y + 32 * dp - up), 7 * dp, 7 * dp, fill)
            txt.color = if (on) 0xFF191919.toInt() else Color.WHITE; if (s.isNotEmpty()) c.drawText(s, x + w / 2, y + 21 * dp - up, txt)
        }
    }
}
