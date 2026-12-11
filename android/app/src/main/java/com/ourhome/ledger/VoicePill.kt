package com.ourhome.ledger

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 음성 대화 중에 비서가 폰을 직접 다뤄야 할 때: 큰 음성 창은 내려가 화면을 비켜 주고,
 * 화면 아래 작은 표시(「비서가 … 하는 중 · 말씀하시면 들어요 · 멈추기」)만 남아 계속 들음.
 * - 그 사이 말하면 비서에게 바로 전함 → 비서가 하던 일을 바꾸거나 더함 (새 지시가 오면 하던 조작은 멈추고 새것부터)
 * - 비서가 일하면서 하는 말은 소리로 읽어 줌
 * - 「됐어」「그만」 하면 조작도 멈추고 끝
 * 대화 가져오기가 끝나면 다시 큰 음성 창으로 돌아감.
 */
object VoicePill {
    private val ui = Handler(Looper.getMainLooper())
    @Volatile var active = false; private set
    private var sr: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speaking = false
    private var watcher: Thread? = null
    private var lastMove = 0L
    private var turns = 0
    private var t0 = 0L
    private var micErr = 0
    private var svc: ActivityLogService? = null

    fun start(s: ActivityLogService) = ui.post {
        if (active) return@post
        active = true; svc = s; lastMove = System.currentTimeMillis(); t0 = lastMove; turns = 0; micErr = 0
        WakeService.send(s, "pause")
        PhoneAgent.showStatus(s, "모찌가 폰을 다루는 중, 말씀하시면 들어요")
        tts = TextToSpeech(s) { st -> ttsReady = st == TextToSpeech.SUCCESS; if (ttsReady) { tts?.language = Locale.KOREAN; tts?.setSpeechRate(1.08f) } }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { ui.post { speaking = false; if (active) listen() } }
            @Deprecated("") override fun onError(id: String?) { ui.post { speaking = false; if (active) listen() } }
        })
        if (SpeechRecognizer.isRecognitionAvailable(s)) {
            sr = Speech.create(s).apply { setRecognitionListener(listener) }
            ui.postDelayed({ listen() }, 700)
        }
        watch(s)
    }

    /** 끝: 큰 음성 창으로 돌아갈 때(resume=false로 조용히), 멈추기·「됐어」·오래 조용할 때 */
    fun stop(resumeWake: Boolean = true) = ui.post {
        if (!active) return@post
        active = false; watcher?.interrupt(); watcher = null
        try { sr?.destroy() } catch (_: Exception) {}; sr = null
        tts?.shutdown(); tts = null; ttsReady = false
        svc?.let { if (resumeWake) WakeService.send(it, "resume") }
    }

    private fun listen() {
        if (!active || speaking) return
        val s = svc ?: return
        if (System.currentTimeMillis() - lastMove > 90_000) { stop(); return }
        if (System.currentTimeMillis() - t0 > 300_000) { stop(); return }   // 무슨 일이 있어도 5분이면 듣기 끝   // 모찌가 90초 동안 아무 말, 조작 없으면 듣기 끝
        val i = Speech.intent(s)
        try { sr?.cancel(); sr?.startListening(i) } catch (_: Exception) {}
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(p: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(t: Int, p: Bundle?) {}
        override fun onPartialResults(r: Bundle?) {
            r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { t -> svc?.let { PhoneAgent.showStatus(it, "「$t」") } }
        }
        override fun onError(e: Int) {
            if (!active) return
            // 마이크를 다른 앱(녹음, 회의)이 쓰고 있으면 계속 다시 잡으려 하지 말고 끝
            if (e == SpeechRecognizer.ERROR_AUDIO || e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) { if (++micErr >= 3) { stop(false); return } } else micErr = 0
            if (Speech.engineError(e)) { Speech.avoidGoogle = true; try { sr?.destroy() } catch (_: Exception) {}; val l = this; sr = svc?.let { Speech.create(it).apply { setRecognitionListener(l) } } }
            ui.postDelayed({ listen() }, if (e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || e == SpeechRecognizer.ERROR_AUDIO) 800 else 150)
        }
        override fun onResults(r: Bundle?) {
            val all = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
            val t = all.firstOrNull()
            val s = svc
            micErr = 0
            if (t.isNullOrEmpty() || s == null) { listen(); return }
            // 말소리만으로는 듣기 시간을 늘리지 않음 (회의 중 주변 말이 계속 잡혀 끝나지 않던 문제). 6번 넘게 들리면 끝
            if (++turns > 6) { stop(); return }
            if (VoiceActivity.bye(t)) {   // 「됐어·그만」: 조작도 멈춤
                PhoneAgent.stopAll(s, "주인이 음성으로 「$t」라고 해서 폰 조작을 멈췄어요.")
                say("네, 멈췄습니다."); ui.postDelayed({ stop() }, 1800); return
            }
            PhoneAgent.showStatus(s, "「$t」 전했어요, 비서가 반영하는 중")
            val alt = all.drop(1).distinct().take(2)
            val msg = "[음성] $t" + (if (alt.isNotEmpty()) " (다른 후보: ${alt.joinToString(" / ")})" else "") + " (폰 조작 중에 한 말)"
            Thread { try { post(s, JSONArray().put("ask").put(msg)) } catch (_: Exception) {} }.start()
            listen()
        }
    }

    private fun say(t: String) {
        if (!ttsReady) return
        Pet.poke("talk", 1500L + t.length * 110L)
        speaking = true; try { sr?.cancel() } catch (_: Exception) {}
        val clean = t.replace(Regex("\\*\\*|__|`|#+ |https?://\\S+"), "").replace(Regex("^\\s*[-·•]\\s*", RegexOption.MULTILINE), "")
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "p")
    }

    /** 비서의 새 말: 소리로 읽고, 폰 조작 지시는 바로 실행 (알림·ReplyWorker보다 빠르게) */
    private fun watch(s: ActivityLogService) {
        watcher = Thread {
            var seen = try { post(s, JSONArray().put("last")).optLong("result") } catch (_: Exception) { System.currentTimeMillis() }
            while (active) {
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return@Thread }
                try {
                    val l = post(s, JSONArray().put("last")).optLong("result"); if (l <= seen) continue
                    val arr = post(s, JSONArray().put("msgs").put(6)).optJSONArray("result") ?: continue
                    val p = Prefs(s); val parts = mutableListOf<String>()
                    for (i in 0 until arr.length()) { val m = arr.getJSONObject(i)
                        if (m.optString("r") != "a" || m.optLong("at") <= seen) continue
                        m.optJSONObject("act")?.let { a -> if (a.optString("type") == "phone") PhoneAgent.handle(s, a, m.optLong("at").toString()) }
                        if (m.optString("t").isNotBlank()) parts.add(m.optString("t"))
                        p.seenAlerts = (p.seenAlerts + ("chat:" + m.optLong("at"))).takeLast(300) }
                    seen = maxOf(l, seen)
                    if (parts.isNotEmpty()) { lastMove = System.currentTimeMillis(); ui.post { if (active) say(parts.joinToString("\n")) } }
                } catch (_: Exception) {}
            }
        }.also { it.start() }
    }

    private fun post(s: ActivityLogService, args: JSONArray): JSONObject {
        val p = Prefs(s)
        return Sender.post(p.url, JSONObject().put("rpc", "apiAssist").put("h", p.key).put("k", p.viewKey).put("args", args))
    }
}
