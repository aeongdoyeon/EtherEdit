package com.ourhome.ledger

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.util.Linkify
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 어디서든 비서와 글로 대화하는 창 (고양이를 누르면 열림).
 * 지금 쓰던 앱 위에 아래쪽 패널로 뜨고, 지난 대화가 바로 보임(저장해 둔 걸 먼저 보여 주고 새로 받아 바꿈).
 * 비서가 폰을 직접 다뤄야 하면 창이 잠깐 내려가 화면을 비켜 줌 → 고양이를 누르면 다시 열림.
 */
class ChatPopActivity : Activity() {
    companion object { @Volatile var open = false }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var sub: TextView
    private var msgs = mutableListOf<JSONObject>()
    private var poller: Thread? = null
    @Volatile private var closed = false
    @Volatile private var waiting = false; private var waitSince = 0L
    @Volatile private var status = ""; private var typing: TextView? = null; private var tick = 0
    private val accent = 0xFF257DE0.toInt()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun sp() = getSharedPreferences("chatpop", MODE_PRIVATE)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = Prefs(this)
        val h = (resources.displayMetrics.heightPixels * 0.72).toInt()
        // 창은 화면 전체(투명) + 패널만 아래에. 키보드가 올라오면 패널이 키보드 바로 위로 올라가고 마지막 줄이 보이게
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(Color.WHITE); val r = dp(22).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            elevation = dp(12).toFloat(); clipToOutline = true }

        // ── 위: 고양이 · 비서 · 상태 · 음성/앱/닫기
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(10), dp(6), dp(8)) }
        head.addView(ImageView(this).apply { setImageDrawable(Pet.avatar(this@ChatPopActivity)) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
        names.addView(TextView(this).apply { text = "모찌"; textSize = 16f; setTextColor(0xFF191919.toInt()); paint.isFakeBoldText = true })
        sub = TextView(this).apply { textSize = 12f; setTextColor(0xFF888888.toInt()); text = "보통 1분 안에 답해요" }
        names.addView(sub)
        head.addView(names, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        fun btn(label: String, desc: String, on: () -> Unit) = TextView(this).apply { text = label; textSize = 20f; gravity = Gravity.CENTER; contentDescription = desc
            setTextColor(0xFF444444.toInt()); setOnClickListener { on() } }
        head.addView(btn("⏰", "모찌 루틴") { showRoutines() }, LinearLayout.LayoutParams(dp(40), dp(44)))
        head.addView(btn("🎤", "음성으로") { startActivity(Intent(this, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        head.addView(btn("⤢", "가계부 앱에서 보기") { startActivity(Intent(this, DashboardActivity::class.java).putExtra("open", "chat").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        head.addView(btn("✕", "닫기") { finish() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        col.addView(head)
        col.addView(View(this).apply { setBackgroundColor(0xFFEEEEEE.toInt()) }, LinearLayout.LayoutParams(MATCH_PARENT, 1))

        // ── 가운데: 대화
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        // 글 고르기가 되는 말풍선이 포커스를 받으면 ScrollView가 그쪽(맨 위)으로 끌려가던 것 막기: 포커스로는 스크롤 안 함
        scroll = object : ScrollView(this) { override fun computeScrollDeltaToGetChildRectOnScreen(r: android.graphics.Rect) = 0 }.apply { addView(list); isFillViewport = true; setBackgroundColor(0xFFF7F7F5.toInt())
            isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
        // 말풍선이 그려지거나 크기가 바뀔 때마다(처음 열 때 포함) 아래에 붙어 있으면 바로 맨 아래로 → 중간부터 보이지 않음
        list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (stick) scroll.scrollTo(0, maxOf(0, list.height - scroll.height)) }
        scroll.setOnTouchListener { _, e -> touching = e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE; false }
        scroll.setOnScrollChangeListener { _, _, y, _, _ ->
            val atBottom = y >= list.height - scroll.height - dp(60)
            if (atBottom) stick = true else if (touching) stick = false
        }
        col.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // ── 아래: 입력
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(8), dp(8), dp(10)) }
        input = EditText(this).apply { hint = "모찌에게 말하기"; textSize = 15f; setTextColor(0xFF191919.toInt()); maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = GradientDrawable().apply { setColor(0xFFF0EFEA.toInt()); cornerRadius = dp(20).toFloat() }
            setPadding(dp(14), dp(9), dp(14), dp(9)); setText(sp().getString("draft", "")) }
        bar.addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val send = TextView(this).apply { text = "↑"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); paint.isFakeBoldText = true
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }; contentDescription = "보내기"; setOnClickListener { sendNow() } }
        bar.addView(send, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(8) })
        col.addView(bar)

        col.isClickable = true
        val panel = FrameLayout.LayoutParams(MATCH_PARENT, h, Gravity.BOTTOM)
        val root = FrameLayout(this).apply { setOnClickListener { finish() }; addView(col, panel) }   // 패널 밖(빈 곳)을 누르면 내려감
        fun fit(nh: Int, padB: Int) {
            if (panel.height != nh || col.paddingBottom != padB) { panel.height = nh; col.setPadding(0, 0, 0, padB); col.layoutParams = panel }
            toBottom(force = true)
        }
        if (Build.VERSION.SDK_INT >= 30) root.setOnApplyWindowInsetsListener { v, ins ->
            val ime = ins.getInsets(WindowInsets.Type.ime()).bottom
            val bars = ins.getInsets(WindowInsets.Type.systemBars())
            val bottom = maxOf(ime, bars.bottom)
            val full = if (v.height > 0) v.height else resources.displayMetrics.heightPixels
            fit(minOf(h, full - bars.top - bottom - dp(8)) + bottom, bottom)
            ins
        } else root.addOnLayoutChangeListener { v, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot) v.post { fit(minOf(h, v.height - dp(8)), 0) } }
        col.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> val loc = IntArray(2); v.getLocationOnScreen(loc); Pet.perch(loc[1]) }   // 고양이가 패널 위에 앉음
        setContentView(root)

        if (prefs.viewKey.isEmpty()) { sub.text = "가계부 앱의 비서 탭을 한 번 열어 주세요"; return }
        // 저장해 둔 대화를 먼저 바로 보여 줌 (로딩 화면 없이)
        try { val a = JSONArray(sp().getString("msgs", "[]")); for (i in 0 until a.length()) msgs.add(a.getJSONObject(i)) } catch (_: Exception) {}
        render()
        watch()
    }

    // 보이는 동안만 open (홈 버튼 등으로 뒤로 가면 닫아서, 다음에 고양이를 누르면 언제나 새로 열림)
    override fun onStart() { super.onStart(); open = true; WakeService.send(this, "resume"); stick = true; for (d in longArrayOf(60, 250, 600)) ui.postDelayed({ toBottom(false) }, d) }
    override fun onWindowFocusChanged(f: Boolean) { super.onWindowFocusChanged(f); if (f) toBottom(false) }   // 「모찌야」 듣기가 꺼져 있었으면 다시
    override fun onStop() { super.onStop(); open = false; if (!isChangingConfigurations) finish() }

    override fun onPause() { super.onPause(); sp().edit().putString("draft", input.text.toString()).apply() }

    override fun onDestroy() { Pet.unperch(); closed = true; poller?.interrupt(); ui.removeCallbacksAndMessages(null); super.onDestroy() }

    private fun post(args: JSONArray): JSONObject =
        Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", prefs.viewKey).put("args", args))

    private fun sendNow() {
        val t = input.text.toString().trim(); if (t.isEmpty()) return
        if (Apps.quick(this, t) != null) { input.setText(""); sp().edit().putString("draft", "").apply(); finish(); return }   // 앱만 여는 말은 바로
        input.setText(""); sp().edit().putString("draft", "").apply()
        msgs.add(JSONObject().put("r", "u").put("t", t).put("at", System.currentTimeMillis()).put("pending", true)); render(); toBottom(force = true)
        Thread {
            try { post(JSONArray().put("ask").put(t)); ReplyWorker.start(applicationContext, prefs.viewKey) }
            catch (_: Exception) { ui.post { sub.text = "못 보냈어요, 인터넷 연결을 확인해 주세요"; input.setText(t) } }
        }.start()
    }

    /** 대화 받아 오기: 처음 한 번 40개, 그 뒤엔 새 말이 있을 때만 */
    private fun watch() {
        poller = Thread {
            var seen = 0L; var first = true
            while (!closed) {
                try {
                    val l = if (first) 0L else post(JSONArray().put("last")).optLong("result")   // 처음엔 바로 대화부터 받음 (한 번 덜 기다림)
                    if (first || l > seen) {
                        val arr = post(JSONArray().put("msgs").put(if (first) 40 else 10)).optJSONArray("result") ?: JSONArray()
                        val got = (0 until arr.length()).map { arr.getJSONObject(it) }
                        val prevLast = seen
                        ui.post { if (!closed) merge(got, first) }
                        if (!first) for (m in got) if (m.optString("r") == "a" && m.optLong("at") > prevLast) act(m)
                        if (first) seen = maxOf(l, got.maxOfOrNull { it.optLong("at") } ?: 0L)
                        seen = maxOf(seen, l); first = false
                    }
                    if (waiting) {   // 답 기다리는 동안: 모찌가 지금 뭐 하는지
                        val st = post(JSONArray().put("status")).optJSONObject("result")?.optString("t").orEmpty()
                        if (st != status) { status = st; ui.post { drawTyping() } }
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(2000) } catch (_: InterruptedException) { return@Thread }
            }
        }.also { it.start() }
    }

    private fun merge(got: List<JSONObject>, replace: Boolean) {
        if (replace) {
            val same = got.map { it.optLong("at") } == msgs.filter { !it.optBoolean("pending") }.map { it.optLong("at") }
            if (same) return
            msgs = got.toMutableList()
        }
        else {
            val have = msgs.filter { !it.optBoolean("pending") }.map { it.optLong("at") }.toSet()
            val news = got.filter { it.optLong("at") !in have }
            if (news.isEmpty()) return
            if (news.any { it.optString("r") == "u" }) msgs.removeAll { it.optBoolean("pending") }
            if (news.any { it.optString("r") == "a" }) Pet.replied()
            msgs.addAll(news); msgs.sortBy { it.optLong("at") }
        }
        val p = Prefs(this)
        p.seenAlerts = (p.seenAlerts + msgs.filter { it.optString("r") == "a" }.map { "chat:" + it.optLong("at") }).distinct().takeLast(300)
        sp().edit().putString("msgs", JSONArray(msgs.filter { !it.optBoolean("pending") }.takeLast(40)).toString()).apply()
        render()
    }

    /** 비서가 시킨 일 (폰 조작은 창을 내리고 화면을 비켜 준 뒤) */
    private fun act(m: JSONObject) {
        val a = m.optJSONObject("act") ?: return
        val id = m.optLong("at").toString()
        when (a.optString("type")) {
            "phone" -> ui.post { finish(); ui.postDelayed({ PhoneAgent.handle(applicationContext, a, id) }, 450) }
            "grab_room" -> ui.post { finish(); ui.postDelayed({ ActivityLogService.grabRoom(applicationContext, a.optString("room"), a.optString("then"), id) }, 450) }
            "upload_recent" -> Files.uploadRecent(applicationContext, prefs.viewKey, a.optString("kind"), a.optInt("n", 1), id)
            "calendar_add" -> {
                val sp = getSharedPreferences("acts", MODE_PRIVATE); val done = sp.getStringSet("done", emptySet())!!; if (id in done) return
                val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA); val fd = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
                val s = a.optString("start"); val allDay = !s.contains(":")
                val st = try { (if (allDay) fd else f).parse(s)!!.time } catch (_: Exception) { return }
                val en = try { (if (allDay) fd else f).parse(a.optString("end"))!!.time } catch (_: Exception) { st + if (allDay) 86_400_000L else 3_600_000L }
                if (Native.calendarAdd(this, a.optString("title", "일정"), st, en, allDay, a.optString("location"), a.optString("note")) == "ok")
                    sp.edit().putStringSet("done", (done + id).toList().takeLast(100).toSet()).apply()
            }
        }
    }

    /** 모찌 루틴 목록 (정해진 때 알아서 하는 일) */
    private fun showRoutines() {
        Thread {
            val arr = try { post(JSONArray().put("routines")).optJSONArray("result") ?: JSONArray() } catch (_: Exception) { null }
            ui.post {
                if (closed) return@post
                val msg = when {
                    arr == null -> "못 불러왔어요. 인터넷을 확인해 주세요"
                    arr.length() == 0 -> "아직 없어요.\n모찌한테 \"매일 아침 8시 반에 ○○ 해 줘\"라고 말해 보세요"
                    else -> (0 until arr.length()).joinToString("\n\n") { val r = arr.getJSONObject(it)
                        (if (r.optBoolean("on", true)) "✅ " else "⏸ ") + r.optString("title") + "\n" + r.optString("when") + (if (r.optString("what").isNotEmpty()) "\n" + r.optString("what") else "") }
                }
                android.app.AlertDialog.Builder(this).setTitle("모찌 루틴").setMessage(msg + "\n\n바꾸거나 끄려면 모찌한테 말하거나, 가계부 앱의 모찌 메뉴에서 바꿀 수 있어요")
                    .setPositiveButton("닫기", null).show()
            }
        }.start()
    }

    // ── 그리기 ──
    /** 모찌 글 꾸미기: **굵게**, "- 목록" → 「•」 들여쓰기, "# 제목" → 굵게, 빈 줄은 살짝 띄움 */
    private fun rich(src: String, me: Boolean): CharSequence {
        val out = android.text.SpannableStringBuilder()
        val lines = src.replace("\r", "").replace(Regex("(?m)^([ \\t]*)\u00b7\\s*"), "$1- ").replace(Regex("\\s*\u00b7\\s*"), ", ").trim().split("\n")   // 가운뎃점은 안 씀
        for ((i, raw) in lines.withIndex()) {
            var l = raw.trimEnd()
            val start = out.length
            val bullet = !me && Regex("^\\s*[-•·*] ").containsMatchIn(l)
            val head = !me && Regex("^#{1,4}\\s").containsMatchIn(l)
            if (bullet) l = l.replace(Regex("^\\s*[-•·*] "), "")
            if (head) l = l.replace(Regex("^#{1,4}\\s*"), "")
            if (bullet) out.append("•  ")
            // **굵게**
            var k = 0
            while (true) {
                val a = l.indexOf("**", k); if (a < 0) break
                val b = l.indexOf("**", a + 2); if (b < 0) break
                out.append(l, k, a); val bs = out.length; out.append(l, a + 2, b)
                if (out.length > bs) out.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), bs, out.length, 0); k = b + 2
            }
            out.append(l.substring(k))
            if (head && out.length > start) out.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, out.length, 0)
            if (i < lines.size - 1) { out.append("\n"); if (l.isEmpty()) out.setSpan(android.text.style.RelativeSizeSpan(0.5f), out.length - 1, out.length, 0) }   // 빈 줄은 반 줄만
            if (bullet) out.setSpan(android.text.style.LeadingMarginSpan.Standard(0, dp(14)), start, out.length, android.text.Spanned.SPAN_INCLUSIVE_EXCLUSIVE)   // 줄바꿈까지 (문단 경계)
        }
        return out
    }

    private fun isSys(m: JSONObject): Boolean {
        val t = m.optString("t").trim(); val a = m.optJSONObject("act"); val u = m.optString("r") == "u"
        return (u && t.startsWith("[폰 화면]")) || (!u && a?.optString("type") == "phone" && t.isEmpty()) ||
            (u && a?.optString("type") == "file" && a.optString("src") == "폰 화면") || (!u && t.isEmpty() && a == null)
    }
    private fun sysLine(m: JSONObject): String {
        val a = m.optJSONObject("act"); val t = m.optString("t").removePrefix("[폰 화면]").trim()
        if (a?.optString("type") == "file") return "폰 화면 사진을 비서에게 보여 줌"
        if (m.optString("r") == "u") return when {
            t.contains("멈추기") -> "폰 조작을 멈췄어요"
            t.contains("접근성이 꺼져") -> "폰 조작 못 함, 「화면 가져오기 버튼」 권한이 꺼져 있어요"
            t.contains("에서 멈춤") -> "폰 조작 중 막힘, 비서가 화면을 보고 다시 정하는 중"
            else -> "폰 화면을 비서에게 보여 줌"
        }
        if (a == null) return ""
        if (a.optString("op") == "run") {
            val st = a.optJSONArray("steps") ?: JSONArray()
            return "비서가 폰 조작, " + (0 until st.length()).map { st.getJSONObject(it) }.filter { it.optString("op") in setOf("find", "tap") }.map { it.optString("text") }.filter { it.isNotEmpty() }.joinToString(" → ").take(50)
        }
        return "비서가 폰 조작"
    }

    /** 맨 아래로 (포커스는 그대로: 입력칸 포커스, 글 선택이 안 풀림). 위로 올려 보고 있으면 force일 때만 */
    // 맨 아래에 붙어 있기: 처음 열 때와 맨 아래를 보고 있을 땐 늘 마지막 말이 보이게. 손으로 위로 올리면 풀림
    private var stick = true
    private var touching = false
    private fun toBottom(force: Boolean) {
        if (force) stick = true
        if (stick) scroll.post { scroll.scrollTo(0, maxOf(0, list.height - scroll.height)) }
    }

    private val rerender = Runnable { render() }
    /** 글을 고르는(복사하려는) 중인지: 그동안은 다시 그리지 않음 */
    private fun selecting(): Boolean {
        fun walk(v: View): Boolean = when (v) {
            is TextView -> v.hasSelection()
            is android.view.ViewGroup -> (0 until v.childCount).any { walk(v.getChildAt(it)) }
            else -> false
        }
        return walk(list)
    }

    /** 본문 속 긴 주소(%EC%9D… 같은)는 「🔗 도메인」으로 짧게, 누르면 열림 */
    private fun shortLinks(cs: CharSequence): CharSequence {
        val sb = android.text.SpannableStringBuilder(cs)
        val re = Regex("https?://[^\\s<>()]+")
        for (m in re.findAll(sb.toString()).toList().asReversed()) {
            val u = m.value.trimEnd('.', ',', '!', '?')
            val host = Regex("^https?://(?:www\\.)?([^/?#]+)").find(u)?.groupValues?.get(1) ?: u
            val label = "🔗 $host"
            sb.replace(m.range.first, m.range.first + u.length, label)
            sb.setSpan(android.text.style.URLSpan(u), m.range.first, m.range.first + label.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    /** 사진 주소가 없으면 그 페이지의 대표 사진(og:image)을 찾음 */
    private fun ogImage(page: String): String? = try {
        val c = java.net.URL(page).openConnection().apply { connectTimeout = 8000; readTimeout = 10000; setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) Mobile") }
        val html = c.getInputStream().use { inp -> val b = ByteArray(300_000); var n = 0; while (n < b.size) { val r = inp.read(b, n, b.size - n); if (r < 0) break; n += r }; String(b, 0, n) }
        val m = Regex("<meta[^>]+(?:property|name)=[\"'](?:og:image|twitter:image)[\"'][^>]*content=[\"']([^\"']+)", RegexOption.IGNORE_CASE).find(html)
            ?: Regex("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]*(?:property|name)=[\"'](?:og:image|twitter:image)[\"']", RegexOption.IGNORE_CASE).find(html)
        m?.groupValues?.get(1)?.replace("&amp;", "&")?.let { if (it.startsWith("//")) "https:$it" else if (it.startsWith("/")) java.net.URL(java.net.URL(page), it).toString() else it }
    } catch (_: Exception) { null }

    /** 인터넷 사진은 한 번 받아서 기억 (다시 그릴 때마다 받지 않게) */
    private val imgs = HashMap<String, android.graphics.Bitmap>()
    private val imgLoading = HashSet<String>(); private val imgFail = HashSet<String>()
    private fun card(c: org.json.JSONObject): View {
        val url = c.optString("url"); val img = c.optString("img").ifBlank { c.optString("image") }.ifBlank { if (url.startsWith("http")) "og:$url" else "" }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; clipToOutline = true
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(14).toFloat(); setStroke(1, 0xFFE6E6E6.toInt()) }
            if (img.startsWith("http") || img.startsWith("og:")) {
                val iv = ImageView(this@ChatPopActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFFF0F0F0.toInt()) }
                addView(iv, LinearLayout.LayoutParams(MATCH_PARENT, dp(120)))
                val got = imgs[img]
                if (got != null) iv.setImageBitmap(got)
                else if (img in imgFail) iv.visibility = View.GONE
                else if (img !in imgLoading) { imgLoading.add(img); Thread {
                    val src = if (img.startsWith("og:")) ogImage(img.removePrefix("og:")) else img
                    val bm = if (src == null) null else try { java.net.URL(src).openConnection().apply { connectTimeout = 8000; readTimeout = 10000; setRequestProperty("User-Agent", "Mozilla/5.0") }
                        .getInputStream().use { android.graphics.BitmapFactory.decodeStream(it) } } catch (_: Exception) { null }
                    val small = bm?.let { android.graphics.Bitmap.createScaledBitmap(it, 480, (480f * it.height / maxOf(1, it.width)).toInt().coerceAtLeast(1), true) }
                    ui.post { imgLoading.remove(img); if (small != null) imgs[img] = small else imgFail.add(img); if (!closed) { ui.removeCallbacks(rerender); ui.postDelayed(rerender, 100) } }
                }.start() }
            }
            addView(LinearLayout(this@ChatPopActivity).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(8), dp(10), dp(10))
                addView(TextView(this@ChatPopActivity).apply { text = c.optString("title"); textSize = 14f; setTextColor(0xFF191919.toInt()); setTypeface(typeface, android.graphics.Typeface.BOLD); maxLines = 2 })
                val sub = c.optString("sub").ifBlank { listOf(c.optString("price"), c.optString("note")).filter { it.isNotBlank() }.joinToString(", ") }
                if (sub.isNotBlank()) addView(TextView(this@ChatPopActivity).apply { text = sub; textSize = 12.5f; setTextColor(0xFF666666.toInt()); maxLines = 2 })
                if (url.isNotBlank()) addView(TextView(this@ChatPopActivity).apply { text = "열기 ›"; textSize = 12f; setTextColor(accent) })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (url.startsWith("http")) setOnClickListener { try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
        }
    }

    private fun render() {
        if (selecting()) { ui.removeCallbacks(rerender); ui.postDelayed(rerender, 1500); return }
        list.removeAllViews()
        val tf = SimpleDateFormat("a h:mm", Locale.KOREA)
        if (msgs.isEmpty()) list.addView(TextView(this).apply { text = "불러오는 중…"; setTextColor(0xFF999999.toInt()); gravity = Gravity.CENTER; setPadding(0, dp(40), 0, 0) })
        for (m in msgs) {
            if (isSys(m)) {
                val s = sysLine(m); if (s.isEmpty()) continue
                list.addView(TextView(this).apply { text = s; textSize = 11.5f; setTextColor(0xFF999999.toInt()); gravity = Gravity.CENTER; setPadding(dp(20), dp(4), dp(20), dp(4)) },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                continue
            }
            val me = m.optString("r") == "u"
            var t = m.optString("t")
            val voice = t.startsWith("[음성]")
            if (voice) t = t.removePrefix("[음성]").replace(Regex("\\s*\\(다른 후보:[^)]*\\)"), "").replace(Regex("\\s*\\(폰 조작 중에 한 말\\)"), "").trim()
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = if (me) Gravity.END else Gravity.START; setPadding(0, dp(3), 0, dp(3)) }
            val bub = TextView(this).apply {
                text = shortLinks(rich((if (voice) "🎤 " else "") + t, me)); textSize = 15f; setLineSpacing(0f, 1.3f); setTextIsSelectable(true)
                setTextColor(if (me) Color.WHITE else 0xFF191919.toInt()); setLinkTextColor(if (me) Color.WHITE else accent)
                movementMethod = android.text.method.LinkMovementMethod.getInstance()
                maxWidth = (resources.displayMetrics.widthPixels * 0.78).toInt()
                setPadding(dp(13), dp(9), dp(13), dp(9))
                background = GradientDrawable().apply { setColor(if (me) accent else Color.WHITE); cornerRadius = dp(18).toFloat(); if (!me) setStroke(1, 0xFFE6E6E6.toInt()) }
                alpha = if (m.optBoolean("pending")) 0.6f else 1f
            }
            val time = TextView(this).apply { text = tf.format(m.optLong("at")); textSize = 10f; setTextColor(0xFFAAAAAA.toInt()); setPadding(dp(5), 0, dp(5), dp(2)); gravity = Gravity.BOTTOM }
            // 추천 카드(사진 + 이름 + 한 줄, 누르면 링크) 또는 링크 하나
            val act = m.optJSONObject("act")
            val items = ArrayList<org.json.JSONObject>()
            if (act?.optString("type") == "cards") act.optJSONArray("items")?.let { a -> for (k in 0 until a.length()) items.add(a.getJSONObject(k)) }
            else if (m.optString("link").startsWith("http")) items.add(org.json.JSONObject().put("title", "열기").put("url", m.optString("link")))
            val navBtns = if (act?.optString("type") == "nav") ChatNotify.buttons(act) else emptyList()
            val body: View = if (items.isEmpty() && navBtns.isEmpty()) bub else LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; addView(bub)
                for (bt in navBtns) addView(TextView(this@ChatPopActivity).apply {
                    text = bt.optString("label"); textSize = 14f; setTextColor(Color.WHITE); setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(dp(16), dp(10), dp(16), dp(10))
                    background = GradientDrawable().apply { setColor(accent); cornerRadius = dp(20).toFloat() }
                    setOnClickListener { startActivity(Intent(this@ChatPopActivity, NavActivity::class.java).putExtra("steps", bt.optJSONArray("steps").toString()).putExtra("why", bt.optString("why")).putExtra("local", bt.optJSONObject("local")?.toString() ?: "")) }
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
                if (items.isNotEmpty()) {
                // 카드는 가로로 넘겨 보기 (사진 크게)
                val strip = LinearLayout(this@ChatPopActivity).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in items) strip.addView(card(c), LinearLayout.LayoutParams(dp(160), WRAP_CONTENT).apply { rightMargin = dp(8) })
                addView(android.widget.HorizontalScrollView(this@ChatPopActivity).apply { isHorizontalScrollBarEnabled = false; addView(strip) },
                    LinearLayout.LayoutParams((resources.displayMetrics.widthPixels * 0.86).toInt(), WRAP_CONTENT).apply { topMargin = dp(8) })
                }
            }
            if (me) { row.addView(time); row.addView(body) } else { row.addView(body); row.addView(time) }
            list.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val lastU = msgs.lastOrNull { !isSys(it) }?.takeIf { it.optString("r") == "u" }
        waiting = lastU != null
        typing = null
        if (lastU != null) {
            if (waitSince == 0L || lastU.optLong("at") > waitSince) waitSince = minOf(lastU.optLong("at"), System.currentTimeMillis())
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(3)) }
            row.addView(ImageView(this).apply { setImageDrawable(Pet.avatar(this@ChatPopActivity)) }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(6) })
            typing = TextView(this).apply { textSize = 13.5f; setTextColor(0xFF666666.toInt()); setPadding(dp(13), dp(8), dp(13), dp(8))
                background = GradientDrawable().apply { setColor(0xFFFFFFFF.toInt()); cornerRadius = dp(18).toFloat(); setStroke(1, 0xFFE6E6E6.toInt()) } }
            row.addView(typing)
            list.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            ui.removeCallbacks(ticker); ui.post(ticker)
        } else { waitSince = 0L; status = "" }
        drawTyping()
        toBottom(force = false)
    }

    /** 「모찌가 답 쓰는 중」 말풍선: 점 움직임 + 지금 하는 일 + 걸린 시간 */
    private val ticker = object : Runnable { override fun run() { if (closed || !waiting) return; tick++; drawTyping(); ui.postDelayed(this, 500) } }
    private fun drawTyping() {
        val t = typing
        if (!waiting || t == null) { sub.text = "보통 1분 안에 답해요"; return }
        val sec = ((System.currentTimeMillis() - waitSince) / 1000).coerceAtLeast(0)
        val what = status.ifEmpty { if (sec < 15) "모찌한테 전하는 중" else "곧 읽을 거다냥" }
        val dots = listOf("•  ", "••  ", "•••").let { it[tick % 3] }
        val time = if (sec < 60) "${sec}초" else "${sec / 60}분 ${sec % 60}초"
        t.text = "$dots  $what, $time"
        sub.text = "$what…"
    }
}
