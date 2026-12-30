package com.ourhome.ledger

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 모찌가 도연님께 묻는 막대. 쓰던 앱 위에 떠서, Claude 앱으로 돌아가지 않고 거기서 바로 답함 (도연님 부탁 2026-12-30).
 * 로그인 부탁이면 로그인 화면이 사라진 걸 보고 저절로 이어서 함. 칸에 적힌 비밀번호나 인증번호는 읽지 않음.
 * 답은 도연님 손가락으로만: 새 폰 조작이 시작되면 막대가 먼저 닫혀서 모찌가 스스로 누를 수 없음.
 */
object Ask {
    private const val LIMIT = 20 * 60_000L
    private val ui = Handler(Looper.getMainLooper())
    private var card: LinearLayout? = null
    private var lp: WindowManager.LayoutParams? = null
    private var row: LinearLayout? = null; private var edit: EditText? = null; private var write: TextView? = null
    private var cb: ((String, String) -> Unit)? = null
    private var watch: LoginWatch? = null; private var since = 0L; private var y0 = -1
    @Volatile var open = false; private set
    @Volatile var login = false; private set

    /** done(어떻게, 글): button(첫 단추) | choice(다른 단추) | text | auto(로그인 끝남) | stop | timeout. 화면 스레드에서 부름 */
    fun show(s: ActivityLogService, q: String, choices: List<String>, isLogin: Boolean, done: (String, String) -> Unit): Boolean {
        close(); val dp = s.resources.displayMetrics.density; fun px(v: Int) = (v * dp).toInt()
        fun tv(t: String, sz: Float, c: Int) = TextView(s).apply { text = t; textSize = sz; setTextColor(c) }
        fun chip(t: String, main: Boolean, f: () -> Unit) = tv(t, 15f, if (main) 0xFF191919.toInt() else Color.WHITE).apply { gravity = Gravity.CENTER; paint.isFakeBoldText = true; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            minHeight = px(42); setPadding(px(12), px(6), px(12), px(6)); background = GradientDrawable().apply { setColor(if (main) 0xFFFFD54F.toInt() else 0xFF33363F.toInt()); cornerRadius = 14 * dp }; setOnClickListener { f() } }
        val c = object : LinearLayout(s) { override fun dispatchKeyEvent(e: KeyEvent): Boolean {
            if (e.keyCode == KeyEvent.KEYCODE_BACK) { if (e.action == KeyEvent.ACTION_UP) typing(s, false); return true }; return super.dispatchKeyEvent(e) } }
        c.orientation = LinearLayout.VERTICAL; c.setPadding(px(14), px(11), px(14), px(8))
        c.background = GradientDrawable().apply { setColor(0xF617181C.toInt()); cornerRadius = 18 * dp; setStroke(px(1), 0x66FFD54F) }
        val head = tv("🐱 $q", 15f, Color.WHITE).apply { paint.isFakeBoldText = true; maxLines = 6; ellipsize = TextUtils.TruncateAt.END }
        c.addView(head)
        c.addView(tv(if (isLogin) "끝나면 저절로 이어서 해요. 비밀번호는 그 앱에만 써 주세요" else "여기서 답하면 바로 이어서 해요", 12f, 0xFFB9C0CC.toInt()).apply { setPadding(0, px(3), 0, px(9)) })
        val btns = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL }
        choices.ifEmpty { listOf("다 했어") }.forEachIndexed { i, t -> btns.addView(chip(t, i == 0) { finish(if (i == 0) "button" else "choice", t) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = px(8) }) }
        c.addView(btns)
        val e = EditText(s).apply { hint = "모찌에게 답하기"; textSize = 15f; setTextColor(Color.WHITE); setHintTextColor(0xFF8A909C.toInt()); maxLines = 3; setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply { setColor(0xFF2A2D35.toInt()); cornerRadius = 14 * dp }; inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { send(); true } else false } }
        row = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE; setPadding(0, px(8), 0, 0); addView(e, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)); addView(chip("보내기", true) { send() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = px(8) }) }
        c.addView(row)
        val foot = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL }
        fun link(t: String, f: () -> Unit) = tv(t, 13f, 0xFFD6DAE2.toInt()).apply { setPadding(px(4), px(10), px(18), px(8)); setOnClickListener { f() } }
        write = link("답 쓰기") { typing(s, row?.visibility != View.VISIBLE) }.also { foot.addView(it) }
        foot.addView(link("그만하기") { finish("stop", "") }); c.addView(foot)
        val p = WindowManager.LayoutParams(minOf(s.resources.displayMetrics.widthPixels - px(20), px(460)), WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = if (y0 >= 0) y0 else px(34); title = "모찌 물음" }
        val wm = s.getSystemService(WindowManager::class.java)
        // 물음 글을 잡고 위아래로 옮길 수 있음 (로그인 칸을 가릴 때)
        var ty = 0f; var sy = 0
        head.setOnTouchListener { v, m -> when (m.action) {
            MotionEvent.ACTION_DOWN -> { ty = m.rawY; sy = p.y }
            MotionEvent.ACTION_MOVE -> { p.y = (sy + (m.rawY - ty).toInt()).coerceIn(px(24), maxOf(px(24), s.resources.displayMetrics.heightPixels - c.height - px(24))); y0 = p.y; try { wm.updateViewLayout(c, p) } catch (_: Exception) {} }
            MotionEvent.ACTION_UP -> v.performClick() }; true }
        try { wm.addView(c, p) } catch (_: Exception) { return false }
        card = c; lp = p; edit = e; cb = done; login = isLogin; since = System.currentTimeMillis(); open = true
        watch = if (isLogin) LoginWatch(s.rootInActiveWindow?.packageName?.toString()) else null
        Pet.poke("talk", 5000); ui.postDelayed(tick, 700); return true
    }

    private fun send() { val t = edit?.text?.toString()?.trim().orEmpty(); if (t.isNotEmpty()) finish("text", t.take(500)) }
    /** 답을 쓸 때만 자판이 이 막대로 옴. 평소에는 쓰던 앱이 자판을 그대로 씀 */
    private fun typing(s: ActivityLogService, on: Boolean) {
        val c = card ?: return; val p = lp ?: return; val e = edit ?: return; val im = s.getSystemService(InputMethodManager::class.java)
        row?.visibility = if (on) View.VISIBLE else View.GONE; write?.text = if (on) "답 쓰기 닫기" else "답 쓰기"
        if (!on) im.hideSoftInputFromWindow(e.windowToken, 0)
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE; p.flags = if (on) p.flags and f.inv() else p.flags or f
        if (on) p.y = (34 * s.resources.displayMetrics.density).toInt()   // 자판에 안 가리게 위로
        try { s.getSystemService(WindowManager::class.java).updateViewLayout(c, p) } catch (_: Exception) {}
        if (on) { e.requestFocus(); ui.postDelayed({ if (card === c) im.showSoftInput(e, InputMethodManager.SHOW_IMPLICIT) }, 200) }
    }

    private val tick = object : Runnable { override fun run() {
        val c = card ?: return; val s = ActivityLogService.live() ?: run { finish("timeout", ""); return }
        if (System.currentTimeMillis() - since > LIMIT) { finish("timeout", ""); return }
        // 잠금 화면에는 물음을 안 보여 줌
        val away = !s.getSystemService(android.os.PowerManager::class.java).isInteractive || s.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        c.visibility = if (away) View.INVISIBLE else View.VISIBLE
        val w = watch
        if (!away && w != null && row?.visibility != View.VISIBLE) { val r = try { s.rootInActiveWindow } catch (_: Exception) { null }
            val (pw, texts) = look(r); if (w.tick(r?.packageName?.toString(), pw || texts.any { Auth.word(it) }, texts.size)) { finish("auto", ""); return } }
        ui.postDelayed(this, 700) } }

    /** 비밀번호 칸이 있는지, 화면에 적힌 말들 (글 쓰는 칸은 안 봄) */
    private fun look(root: AccessibilityNodeInfo?): Pair<Boolean, List<String>> { var pw = false; val out = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40 || out.size > 200) return
            if (n.isVisibleToUser) { if (n.isPassword) pw = true else if (!n.isEditable) (n.text ?: n.contentDescription)?.toString()?.trim()?.let { if (it.isNotEmpty()) out.add(it) } }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return pw to out }

    private fun finish(how: String, t: String) { val f = cb; close(); f?.invoke(how, t) }
    fun close() {
        ui.removeCallbacks(tick); val c = card; card = null; lp = null; row = null; edit = null; write = null; cb = null; watch = null; open = false; login = false
        try { c?.context?.getSystemService(WindowManager::class.java)?.removeView(c) } catch (_: Exception) {}
    }
}
