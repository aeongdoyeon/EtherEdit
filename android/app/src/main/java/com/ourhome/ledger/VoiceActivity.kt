package com.ourhome.ledger

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 음성 대화: 말하면 비서에게 보내고, 답을 읽어 주고, 다시 들음 — "됐어", "빠이" 하면 끝.
 * 열기: 홈 위젯 마이크 · 앱 아이콘 길게 누르기 · 비서 탭 마이크 · 「디지털 어시스턴트 앱」으로 지정하면 홈 버튼 길게/모서리 쓸기
 */
class VoiceActivity : Activity() {
    companion object {
        @Volatile var open = false
        /** 지금 떠 있는 대화창 (스위치를 끄면 바로 닫으려고) */
        @Volatile var cur: java.lang.ref.WeakReference<VoiceActivity>? = null
        fun closeNow() { cur?.get()?.let { a -> a.runOnUiThread { a.closed = true; try { a.sr?.cancel() } catch (_: Exception) {}; a.finish() } } }
        /** 「됐어·그만·빠이」 같은 끝내는 말 */
        fun bye(t: String): Boolean {
            val x = t.replace(" ", "").replace(Regex("[.!?~]"), "")
            if (notCalled(t)) return true
            return x.length <= 12 && Regex("^(됐어|됐어요|됐다|그만|그만해|멈춰|스톱|끝|끝내|끝내자|끝났어|빠이|바이|빠빠이|안녕|잘가|고마워|고마워요|감사합니다|이제됐어|수고했어|오케이됐어)").containsMatchIn(x)
        }
        /** 「안 불렀어」「잘못 불렀어」: 호출어를 잘못 알아들은 것 → 바로 닫음 */
        fun notCalled(t: String) = Regex("안불렀|안부른|잘못불렀|잘못들었|부른거아니|부른게아니|안불러|안찾았").containsMatchIn(t.replace(" ", ""))
        /** 비서가 대화를 마치는 말 (「편히 쉬세요」「필요하시면 불러 주세요」) → 창 닫음 */
        private val CLOSE = Regex("쉬십시오|쉬세요|불러 ?주세요|불러 ?주십시오|좋은 하루|좋은 밤|들어가세요|주무세요|다음에 (또|뵐)|언제든 (말씀|불러)")
        /** 「~하겠습니다」처럼 비서가 아직 하는 중인 말 */
        private val WORK = Regex("겠습니다|잠시만|기다려 주세요|하는 중|확인 중|가져오는 중|찾는 중|정리 중")
    }
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    var sr: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private lateinit var status: TextView
    private lateinit var heard: TextView
    private lateinit var reply: TextView
    private lateinit var orb: View
    private var pulse: ObjectAnimator? = null
    private var silent = 0
    // 주변 말소리(회의, 대화)가 계속 잡혀도 끝없이 이어지지 않게: 한 번 부르면 최대 3분, 6번 말까지
    private val began = System.currentTimeMillis()
    private var turns = 0
    var closed = false
    private var thread: Thread? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = Prefs(this); open = true
        VoicePill.stop(resumeWake = false)   // 작은 표시로 듣던 중이면 큰 창으로 넘겨받음
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 「비서야」로 불렸을 때: 화면을 켜고, 잠겨 있으면 지문·얼굴로 잠금을 풀어야 대화 시작 (개인 내역 보호)
        if (intent.getBooleanExtra("wake", false) && android.os.Build.VERSION.SDK_INT >= 27) {
            setTurnScreenOn(true); setShowWhenLocked(true)
            val km = getSystemService(android.app.KeyguardManager::class.java)
            if (km.isKeyguardLocked) {
                locked = true
                km.requestDismissKeyguard(this, object : android.app.KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() { locked = false; if (deferred) { deferred = false; begin() } }
                    override fun onDismissCancelled() { finish() }
                    override fun onDismissError() { finish() }
                })
            }
        }
        WakeService.send(this, "pause")

        // 지금 쓰던 앱 위에 아래쪽 패널로만 뜸. 패널 밖은 뒤의 앱을 그대로 만지고 쓸 수 있음 (대화는 계속)
        window.setLayout(MATCH_PARENT, WRAP_CONTENT); window.setGravity(Gravity.BOTTOM)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        val root = FrameLayout(this).apply { setBackgroundColor(0) }
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(22), dp(24), dp(20))
            background = GradientDrawable().apply { setColor(0xF2151519.toInt()); cornerRadii = floatArrayOf(dp(26).toFloat(), dp(26).toFloat(), dp(26).toFloat(), dp(26).toFloat(), 0f, 0f, 0f, 0f) } }
        root.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        reply = TextView(this).apply { textSize = 18f; setTextColor(0xFFFFFFFF.toInt()); setLineSpacing(0f, 1.35f); gravity = Gravity.START }
        val sc = android.widget.ScrollView(this).apply { addView(reply) }
        col.addView(sc, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sc.viewTreeObserver.addOnGlobalLayoutListener { val mx = (resources.displayMetrics.heightPixels * 0.38).toInt(); if (sc.height > mx) sc.layoutParams = sc.layoutParams.apply { height = mx } }
        heard = TextView(this).apply { textSize = 16f; setTextColor(0xB3FFFFFF.toInt()); gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(14)) }
        col.addView(heard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        orb = View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF7B61FF.toInt(), 0xFF3D8BFF.toInt())).apply { shape = GradientDrawable.OVAL }
            setOnClickListener { if (sr != null) listen() } }
        col.addView(orb, LinearLayout.LayoutParams(dp(64), dp(64)))
        status = TextView(this).apply { textSize = 14f; setTextColor(0xB3FFFFFF.toInt()); gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(8)) }
        col.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val close = TextView(this).apply { text = "끝내기"; textSize = 15f; setTextColor(0xFFFFFFFF.toInt()); setPadding(dp(20), dp(10), dp(20), dp(10)); setOnClickListener { end(null) } }
        col.addView(close, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        closeBtn = close
        setContentView(root)
        // 「비서야」로 깼으면 처음엔 작은 표시만 (잠금 화면에서 깬 경우는 그대로)
        if (intent.getBooleanExtra("wake", false) && !intent.getBooleanExtra("resume", false) && !locked) {
            quiet = true
            reply.visibility = View.GONE; heard.visibility = View.GONE; close.visibility = View.GONE
            orb.layoutParams = orb.layoutParams.apply { width = dp(30); height = dp(30) }
            col.setPadding(dp(16), dp(12), dp(16), dp(6))
        }

        if (prefs.viewKey.isEmpty()) { status.text = "가계부 앱의 비서 탭을 한 번 열어 주세요"; return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status.text = "이 폰에서 음성 인식을 쓸 수 없어요"; return }
        tts = TextToSpeech(this) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            if (ttsReady) { tts?.language = Locale.KOREAN; tts?.setSpeechRate(1.08f) }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { ui.post { if (id == "bye") { if (handOff) ActivityLogService.live()?.let { VoicePill.start(it) }; finish() } else if (!closed) listen() } }
            @Deprecated("") override fun onError(id: String?) { ui.post { if (!closed) listen() } }
        })
        if (locked) { deferred = true; status.text = "잠금을 풀면 바로 들을게요" } else begin()
    }
    private var locked = false
    /** 「비서야」로 깼을 때 처음엔 작은 표시로만 조용히 들음 → 진짜 말이 들리면 그때 큰 창. 소음·헛들음이면 아무 말 없이 사라짐 */
    private var quiet = false
    private lateinit var closeBtn: TextView
    private lateinit var col: LinearLayout
    private fun expand() {
        if (!quiet) return
        quiet = false
        reply.visibility = View.VISIBLE; heard.visibility = View.VISIBLE; closeBtn.visibility = View.VISIBLE
        orb.layoutParams = orb.layoutParams.apply { width = dp(64); height = dp(64) }
        col.setPadding(dp(24), dp(22), dp(24), dp(20))
    }
    /** 사람 말이 아닌 것 (소음·「음」「어」 같은 소리·한두 글자) */
    private fun junk(t: String, conf: Float): Boolean {
        val x = t.replace(Regex("[\\s.,!?~]"), "")
        if (x.length < 2) return true
        if (Regex("^(음+|어+|아+|으+|흠+|에+|오+|응+|네|예|헤이|비서|비서야|야)+$").matches(x)) return true
        return conf in 0.01f..0.3f
    }
    private var audioErr = 0
    @Volatile private var grabbing = false
    @Volatile private var awaiting = false
    /** 폰 조작으로 넘겨줌 → 창을 닫고 작은 표시로 계속 들음 */
    @Volatile private var handOff = false
    @Volatile private var working = false
    private var lastMove = System.currentTimeMillis()
    @Volatile private var grabNote = ""
    private var deferred = false
    private fun begin() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3)
        else start()
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) start() else status.text = "마이크를 허용해 주셔야 음성으로 대화할 수 있어요"
    }

    private fun start() {
        sr = Speech.create(this)
        sr?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { state(when { working -> "비서가 하는 중, 말씀하시면 들어요"; awaiting -> "생각 중, 더 말씀하셔도 돼요"; else -> "듣고 있어요" }, !working && !awaiting) }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) { val s = 1f + (v.coerceIn(0f, 10f) / 40f); orb.scaleX = s; orb.scaleY = s }
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { state("…", false) }
            override fun onError(e: Int) {
                if (closed) return
                if (quiet && !Speech.engineError(e) && e != SpeechRecognizer.ERROR_RECOGNIZER_BUSY && e != SpeechRecognizer.ERROR_CLIENT) { closed = true; finish(); return }
                if (Speech.engineError(e)) { Speech.avoidGoogle = true; try { sr?.destroy() } catch (_: Exception) {}; sr = Speech.create(this@VoiceActivity); sr?.setRecognitionListener(this); listen(); return }
                if (e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    // 비서가 일하는 중이면 조용히 계속 들음 (말 안 해도 끝내지 않음). 너무 오래 걸리면 알림으로 넘김
                    if (working || awaiting) {
                        if (System.currentTimeMillis() - lastMove > 180_000) { ReplyWorker.start(applicationContext, prefs.viewKey); end("시간이 좀 걸리네요. 끝나면 알림으로 알려 드릴게요.") }
                        else listen()
                    } else if (++silent >= 2) end("말씀이 없으셔서 마칠게요.") else listen()
                } else if (e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || e == SpeechRecognizer.ERROR_CLIENT || (e == SpeechRecognizer.ERROR_AUDIO && ++audioErr <= 3)) {
                    WakeService.send(this@VoiceActivity, "pause"); ui.postDelayed({ listen() }, 600) }
                else state("잘 안 들렸어요. 동그라미를 누르면 다시 들어요", false)
            }
            // 말하는 도중의 글자는 흐리게만 (중간 추측이라 엉뚱할 수 있음) → 다 말하면 진하게 확정된 문장으로 바뀜
            override fun onPartialResults(r: Bundle?) { if (quiet) return; r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { heard.alpha = 0.45f; heard.text = it } }
            override fun onEvent(t: Int, p: Bundle?) {}
            override fun onResults(r: Bundle?) {
                val all = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
                val t = all.firstOrNull().orEmpty()
                val conf = r?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.firstOrNull() ?: -1f
                // 깬 직후 들린 게 소음·헛소리면 아무 말 없이 사라짐 (UI도 안 커짐)
                if (quiet && (t.isEmpty() || junk(t, conf) || notCalled(t))) { closed = true; finish(); return }
                if (t.isEmpty()) { listen(); return }
                if (turns > 0 && junk(t, conf)) { listen(); return }   // 이어 듣는 중 들린 소음, 혼잣말은 안 보냄
                if (++turns > 6 || System.currentTimeMillis() - began > 180_000) { end("대화가 길어져서 여기서 마칠게요. 필요하면 다시 불러 주세요."); return }
                expand()
                silent = 0; heard.alpha = 1f; heard.text = t; lastMove = System.currentTimeMillis()
                // 잘못 알아들었을 수 있으니 다른 후보도 같이 보냄 → 비서가 뜻으로 판단
                val alt = all.drop(1).distinct().take(2)
                if (notCalled(t)) end("네.") else if (isBye(t)) end("네, 필요하시면 다시 불러 주세요.") else ask(t + if (alt.isNotEmpty()) " (다른 후보: ${alt.joinToString(" / ")})" else "")
            }
        })
        // 호출어 듣던 마이크가 풀릴 때까지 잠깐 기다렸다가 시작
        watch()
        ui.postDelayed({ if (!closed) {
            when {
                // 카톡 가져오기를 마치고 돌아옴: 비서가 정리하는 걸 기다리며 들음
                intent.getBooleanExtra("resume", false) -> { working = true; reply.text = "가져온 내용을 비서가 정리하고 있어요."; listen() }
                quiet -> listen()
                intent.getBooleanExtra("wake", false) -> speak("네, 말씀하세요.", "hi")
                else -> listen()
            } } }, 600)
    }

    private fun isBye(t: String) = bye(t)

    private fun state(s: String, listening: Boolean) {
        status.text = s
        pulse?.cancel()
        if (!listening) { pulse = ObjectAnimator.ofFloat(orb, "alpha", 1f, 0.45f).apply { duration = 700; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; start() } }
        else { orb.alpha = 1f }
    }

    private fun listen() {
        if (closed) return
        tts?.stop()
        val i = Speech.intent(this)
        try { sr?.cancel(); sr?.startListening(i) } catch (_: Exception) {}
    }

    private fun speak(t: String, id: String) {
        reply.text = t
        try { sr?.cancel() } catch (_: Exception) {}   // 비서 목소리를 내 말로 잘못 듣지 않게
        if (!ttsReady) { ui.postDelayed({ if (id == "bye") finish() else listen() }, 1500); return }
        state("말하는 중", false)
        Pet.poke("talk", 1500L + t.length * 110L)
        val clean = t.replace(Regex("\\*\\*|__|`|#+ |https?://\\S+"), "").replace(Regex("^\\s*[-·•]\\s*", RegexOption.MULTILINE), "")
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun post(args: JSONArray): JSONObject =
        Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", prefs.viewKey).put("args", args))

    /** 내 말 보내기 — 답은 watch()가 받아서 읽어 줌. 기다리는 동안에도 계속 들어서 끼어들 수 있음 */
    private fun ask(t: String) {
        // 「하나은행 열어 줘」처럼 앱만 여는 말은 서버를 거치지 않고 폰이 바로 엶
        if (Apps.quick(this, t) != null) { closed = true; sr?.cancel(); finish(); return }
        awaiting = true; lastMove = System.currentTimeMillis(); reply.text = ""
        Pet.thinking()
        state(if (working) "전해 드렸어요, 하던 일에 반영할게요" else "생각 중, 더 말씀하셔도 돼요", false)
        Thread { try { post(JSONArray().put("ask").put("[음성] $t")) } catch (_: Exception) { ui.post { if (!closed) end("인터넷 연결을 확인해 주세요.") } } }.start()
        listen()
    }

    /** 비서 말 지켜보기: 새 말이 오면 바로 읽어 줌 (내가 말 안 해도 비서가 일하면서 하는 말까지) */
    private fun watch() {
        thread = Thread {
            var seen = try { post(JSONArray().put("last")).optLong("result") } catch (_: Exception) { System.currentTimeMillis() }
            while (!closed) {
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return@Thread }
                try {
                    val l = post(JSONArray().put("last")).optLong("result"); if (l <= seen) continue
                    val arr = post(JSONArray().put("msgs").put(6)).optJSONArray("result") ?: continue
                    val parts = mutableListOf<String>(); var phone = false; var acted = false
                    for (i in 0 until arr.length()) { val m = arr.getJSONObject(i)
                        if (m.optString("r") != "a" || m.optLong("at") <= seen) continue
                        val ty = m.optJSONObject("act")?.optString("type").orEmpty()
                        if (ty == "phone") phone = true
                        if (ty.isNotEmpty()) acted = true
                        if (m.optString("t").isNotBlank()) parts.add(m.optString("t"))
                        doAct(m); prefs.seenAlerts = (prefs.seenAlerts + ("chat:" + m.optLong("at"))).takeLast(300) }
                    seen = maxOf(l, seen)
                    if (parts.isEmpty() && !phone) continue
                    val text = parts.joinToString("\n")
                    ui.post { if (!closed) answer(text, phone || grabbing, acted) }
                } catch (_: Exception) {}
            }
        }.also { it.start() }
    }

    private fun answer(text: String, handOff: Boolean, acted: Boolean) {
        awaiting = false; lastMove = System.currentTimeMillis()
        Pet.replied()
        // 「알겠습니다」는 하는 중이 아니라 대답일 뿐
        working = acted || WORK.containsMatchIn(text.replace(Regex("알겠습니다|알겠어요|감사하겠습니다"), ""))
        if (!handOff && !acted && !working && CLOSE.containsMatchIn(text)) { end(text); return }
        // 폰을 직접 다뤄야 하면 말을 마치고 창을 내려서 화면을 비켜 줌 (조작 중엔 아래쪽 「모찌가 폰을 다루는 중」 표시)
        if (handOff) { this.handOff = true; closed = true; sr?.cancel(); speak(text.ifBlank { "폰에서 직접 해 보겠습니다." } + grabNote, "bye"); return }
        speak(text + grabNote, "a"); grabNote = ""
    }

    /** 비서가 시킨 일: 캘린더 넣기, 최근 파일 올리기 (앱이 안 열려 있어도) */
    private fun doAct(m: JSONObject) {
        val a = m.optJSONObject("act") ?: return
        val id = m.optLong("at").toString()
        val sp = getSharedPreferences("acts", MODE_PRIVATE)
        val done = sp.getStringSet("done", emptySet())!!
        if (id in done) return
        when (a.optString("type")) {
            "calendar_add" -> {
                val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA); val fd = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
                val s = a.optString("start"); val allDay = !s.contains(":")
                val st = try { (if (allDay) fd else f).parse(s)!!.time } catch (_: Exception) { return }
                val en = try { (if (allDay) fd else f).parse(a.optString("end"))!!.time } catch (_: Exception) { st + if (allDay) 86_400_000L else 3_600_000L }
                if (Native.calendarAdd(this, a.optString("title", "일정"), st, en, allDay, a.optString("location"), a.optString("note")) != "ok") return
            }
            "upload_recent" -> Files.uploadRecent(this, prefs.viewKey, a.optString("kind"), a.optInt("n", 1), id)
            "phone" -> { PhoneAgent.voice = true; PhoneAgent.handle(applicationContext, a, id); return }
            "grab_room" -> {
                // 말이 끝난 뒤에 카톡을 열도록 살짝 늦게
                val room = a.optString("room"); val then = a.optString("then")
                if (!ActivityLogService.running()) { grabNote = "\n다만 「화면 가져오기 버튼」 권한이 꺼져 있어 가져올 수 없습니다. 앱 설정의 폰 권한에서 켜 주세요."; return }
                grabbing = true
                ui.postDelayed({ ActivityLogService.grabRoom(applicationContext, room, then, id) }, 3500)
                return
            }
            else -> return
        }
        sp.edit().putStringSet("done", (done + id).toList().takeLast(100).toSet()).apply()
    }

    private fun end(msg: String?) {
        if (closed) return
        closed = true; sr?.cancel(); thread?.interrupt()
        if (msg == null) { finish(); return }
        heard.text = ""; speak(msg, "bye")
    }

    override fun onStart() { super.onStart(); cur = java.lang.ref.WeakReference(this) }
    /** 대화창이 화면에서 사라지면(다른 앱으로 가거나 화면을 끄면) 듣기를 멈추고 닫음: 뒤에서 마이크를 잡고 있지 않게 */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !handOff) { closed = true; try { sr?.cancel() } catch (_: Exception) {}; finish() }
    }

    override fun onDestroy() {
        closed = true; open = false; ui.removeCallbacksAndMessages(null); thread?.interrupt()
        try { sr?.destroy() } catch (_: Exception) {}
        tts?.shutdown(); if (!handOff && !VoicePill.active) WakeService.send(this, "resume"); super.onDestroy()
    }
}
