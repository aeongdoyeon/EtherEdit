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
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var sr: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private lateinit var status: TextView
    private lateinit var heard: TextView
    private lateinit var reply: TextView
    private lateinit var orb: View
    private var pulse: ObjectAnimator? = null
    private var silent = 0
    private var closed = false
    private var thread: Thread? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = Prefs(this)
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

        // 지금 쓰던 앱 위에 아래쪽 패널로 뜸 (뒤 화면이 그대로 보임)
        val root = FrameLayout(this).apply { setBackgroundColor(0x40000000); setOnClickListener { } }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(22), dp(24), dp(20))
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
        setContentView(root)

        if (prefs.viewKey.isEmpty()) { status.text = "가계부 앱의 비서 탭을 한 번 열어 주세요"; return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status.text = "이 폰에서 음성 인식을 쓸 수 없어요"; return }
        tts = TextToSpeech(this) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            if (ttsReady) { tts?.language = Locale.KOREAN; tts?.setSpeechRate(1.08f) }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { ui.post { if (id == "bye") finish() else if (!closed) listen() } }
            @Deprecated("") override fun onError(id: String?) { ui.post { if (!closed) listen() } }
        })
        if (locked) { deferred = true; status.text = "잠금을 풀면 바로 들을게요" } else begin()
    }
    private var locked = false
    private var audioErr = 0
    @Volatile private var grabbing = false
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
        sr = SpeechRecognizer.createSpeechRecognizer(this)
        sr?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { state("듣고 있어요", true) }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) { val s = 1f + (v.coerceIn(0f, 10f) / 40f); orb.scaleX = s; orb.scaleY = s }
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { state("…", false) }
            override fun onError(e: Int) {
                if (closed) return
                if (e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    if (++silent >= 2) end("말씀이 없으셔서 마칠게요.") else listen()
                } else if (e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || e == SpeechRecognizer.ERROR_CLIENT || (e == SpeechRecognizer.ERROR_AUDIO && ++audioErr <= 3)) {
                    WakeService.send(this@VoiceActivity, "pause"); ui.postDelayed({ listen() }, 600) }
                else state("잘 안 들렸어요. 동그라미를 누르면 다시 들어요", false)
            }
            override fun onPartialResults(r: Bundle?) { r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { heard.text = it } }
            override fun onEvent(t: Int, p: Bundle?) {}
            override fun onResults(r: Bundle?) {
                val t = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (t.isEmpty()) { listen(); return }
                silent = 0; heard.text = t
                if (isBye(t)) end("네, 필요하시면 다시 불러 주세요.") else ask(t)
            }
        })
        // 호출어 듣던 마이크가 풀릴 때까지 잠깐 기다렸다가 시작
        ui.postDelayed({ if (!closed) { if (intent.getBooleanExtra("wake", false)) speak("네, 말씀하세요.", "hi") else listen() } }, 600)
    }

    private fun isBye(t: String): Boolean {
        val x = t.replace(" ", "").replace(Regex("[.!?~]"), "")
        return x.length <= 12 && Regex("^(됐어|됐어요|됐다|그만|그만해|끝|끝내|끝내자|끝났어|빠이|바이|빠빠이|안녕|잘가|고마워|고마워요|감사합니다|이제됐어|수고했어|오케이됐어)").containsMatchIn(x)
    }

    private fun state(s: String, listening: Boolean) {
        status.text = s
        pulse?.cancel()
        if (!listening) { pulse = ObjectAnimator.ofFloat(orb, "alpha", 1f, 0.45f).apply { duration = 700; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; start() } }
        else { orb.alpha = 1f }
    }

    private fun listen() {
        if (closed) return
        tts?.stop()
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        try { sr?.cancel(); sr?.startListening(i) } catch (_: Exception) {}
    }

    private fun speak(t: String, id: String) {
        reply.text = t
        if (!ttsReady) { ui.postDelayed({ if (id == "bye") finish() else listen() }, 1500); return }
        state("말하는 중", false)
        val clean = t.replace(Regex("\\*\\*|__|`|#+ |https?://\\S+"), "").replace(Regex("^\\s*[-·•]\\s*", RegexOption.MULTILINE), "")
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun post(args: JSONArray): JSONObject =
        Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", prefs.viewKey).put("args", args))

    private fun ask(t: String) {
        state("생각 중", false); reply.text = ""
        thread = Thread {
            try {
                val since = post(JSONArray().put("ask").put("[음성] $t")).optLong("result", System.currentTimeMillis())
                val until = System.currentTimeMillis() + 120_000
                var answer: String? = null
                while (!closed && System.currentTimeMillis() < until && answer == null) {
                    Thread.sleep(1500)
                    val last = post(JSONArray().put("last")).optLong("result")
                    if (last <= since) continue
                    val arr = post(JSONArray().put("msgs").put(6)).optJSONArray("result") ?: continue
                    val parts = mutableListOf<String>()
                    for (i in 0 until arr.length()) { val m = arr.getJSONObject(i)
                        if (m.optString("r") == "a" && m.optLong("at") >= since) { parts.add(m.optString("t")); doAct(m)
                            prefs.seenAlerts = (prefs.seenAlerts + ("chat:" + m.optLong("at"))).takeLast(300) } }
                    if (parts.isNotEmpty()) answer = parts.joinToString("\n")
                }
                if (closed) return@Thread
                ui.post {
                    // 카톡 가져오기를 시켰으면 말 끝나고 대화창을 닫아 카톡이 보이게
                    if (answer != null) speak(answer!! + grabNote, if (grabbing) "bye" else "a")
                    else { ReplyWorker.start(applicationContext, prefs.viewKey); end("답이 늦어지고 있어요. 오면 알림으로 알려 드릴게요.") }
                }
            } catch (e: Exception) { ui.post { if (!closed) end("인터넷 연결을 확인해 주세요.") } }
        }.also { it.start() }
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

    override fun onDestroy() {
        closed = true; ui.removeCallbacksAndMessages(null)
        try { sr?.destroy() } catch (_: Exception) {}
        tts?.shutdown(); WakeService.send(this, "resume"); super.onDestroy()
    }
}
