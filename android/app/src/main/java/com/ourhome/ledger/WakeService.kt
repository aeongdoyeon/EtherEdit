package com.ourhome.ledger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * 「비서야」 / 「헤이 비서」 호출어 — 폰 안에서만 듣는 오프라인 인식 (Vosk 한국어 작은 모델, 소리는 밖으로 안 보냄).
 * 들리면 음성 대화(VoiceActivity)를 열고, 대화가 끝나면 다시 기다림.
 */
class WakeService : Service(), RecognitionListener {
    private var speech: SpeechService? = null
    private var model: Model? = null
    private val h = android.os.Handler(android.os.Looper.getMainLooper())
    /** 음성 대화 중 (마이크를 대화에 양보) */
    private var talking = false

    override fun onBind(i: Intent?): IBinder? = null

    /** 배터리: 화면이 꺼지면 듣기를 멈추고(마이크가 켜져 있으면 폰이 잠들지 못함), 켜지면 다시 */
    private val screen = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> { h.removeCallbacksAndMessages(null); watching = false; pause() }
                Intent.ACTION_SCREEN_ON -> { h.removeCallbacksAndMessages(null); watching = false; h.postDelayed({ if (!talking) resume() }, 500) }
            }
        }
    }
    /** 다른 앱(회의 녹음, 통화 녹음, 음성 메모 등)이 녹음을 시작하면 마이크를 비켜 주고, 끝나면 다시 들음 */
    private var yielded = false
    private val recCb = object : android.media.AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<android.media.AudioRecordingConfiguration>?) {
            val n = configs?.size ?: 0
            h.post {
                if (speech != null && n >= 2) { yielded = true; pause() }          // 내 것 + 다른 앱 → 비켜 줌
                else if (speech == null && !talking && n >= 1) yielded = true     // 쉬는 중에 다른 앱이 녹음 중
                else if (yielded && speech == null && n == 0) { yielded = false; if (!talking) h.postDelayed({ if (!talking) resume() }, 1500) }
            }
        }
    }
    /** 녹음, 회의 앱이 앞에 떠 있는지 (그런 앱은 마이크가 이미 쓰이면 녹음을 아예 시작하지 않아서, 녹음 신호만으로는 못 비켜 줌) */
    private val labelCache = HashMap<String, String>()
    private var fgLast: String? = null
    private var fgQ = 0L
    private fun fgPkg(): String? = try {
        val usm = getSystemService(android.app.usage.UsageStatsManager::class.java)
        val now = System.currentTimeMillis()
        val ev = usm.queryEvents(if (fgQ == 0L) now - 12 * 3600_000L else fgQ - 2000, now)   // 처음만 길게, 그다음은 새로 생긴 것만
        fgQ = now
        val e = android.app.usage.UsageEvents.Event()
        while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) fgLast = e.packageName }
        fgLast
    } catch (_: Exception) { null }
    private fun meetingApp(): Boolean {
        try {
            val m = getSystemService(android.media.AudioManager::class.java).mode
            if (m == android.media.AudioManager.MODE_IN_COMMUNICATION || m == android.media.AudioManager.MODE_IN_CALL) return true   // 통화, 영상회의 중
        } catch (_: Exception) {}
        val p = fgPkg() ?: return false
        if (p == packageName) return false
        val label = labelCache.getOrPut(p) { try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(p, 0)).toString() } catch (_: Exception) { "" } }
        return REC_APP.containsMatchIn(p) || REC_APP.containsMatchIn(label)
    }
    /** 듣는 동안 3초마다 앞의 앱 확인: 녹음, 회의 앱이면 마이크를 놓고, 그 앱에서 나오면 다시 들음 */
    private var watching = false
    private val watch = object : Runnable {
        override fun run() {
            if (!watching) return
            val busy = meetingApp()
            if (busy && speech != null) { yielded = true; pause() }
            else if (!busy && speech == null && !talking && yielded && !othersRecording()) { yielded = false; resume() }
            h.postDelayed(this, 3000)
        }
    }
    private fun startWatch() { if (!watching) { watching = true; h.postDelayed(watch, 3000) } }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screen, android.content.IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) })
        try { getSystemService(android.media.AudioManager::class.java).registerAudioRecordingCallback(recCb, h) } catch (_: Exception) {}
    }
    /** 지금 다른 앱이 녹음 중인지 (듣기 시작 전에 확인) */
    private fun othersRecording(): Boolean = try {
        getSystemService(android.media.AudioManager::class.java).activeRecordingConfigurations.size > (if (speech != null) 1 else 0)
    } catch (_: Exception) { false }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (!on(this)) { stopSelf(); return START_NOT_STICKY }
        val n = Notification.Builder(this, CH).setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("「모찌야」 하고 부르세요").setContentText("폰 안에서만 듣고, 부르는 말 외에는 저장하거나 보내지 않아요")
            .setContentIntent(PendingIntent.getActivity(this, 9, Intent(this, VoiceActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).build()
        channel(this)
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(NID, n)
        } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        when (i?.action) {
            "pause" -> { talking = true; h.removeCallbacksAndMessages(null); watching = false; pause() }   // 대화 시작: 마이크 양보
            else -> { talking = false; h.removeCallbacksAndMessages(null); watching = false; h.postDelayed({ if (!talking) resume() }, 800) }
        }
        return START_STICKY
    }

    private fun resume() {
        if (speech != null || talking) return
        if (!getSystemService(android.os.PowerManager::class.java).isInteractive) return   // 화면 꺼짐: 켜질 때 다시
        if (othersRecording()) { yielded = true; return }   // 다른 앱이 녹음 중: 끝나면 다시
        startWatch()
        if (meetingApp()) { yielded = true; return }   // 녹음, 회의 앱이 앞에: 나오면 다시
        Thread {
            try {
                if (model == null) model = Model(modelDir(this).path)
                val rec = Recognizer(model, 16000f, GRAMMAR).apply { setWords(true) }
                speech = SpeechService(rec, 16000f).also { it.startListening(this) }
                listening = true; lastFix = 0L
            } catch (_: Exception) { stopSelf() }
        }.start()
    }

    private fun pause() { listening = false; try { speech?.stop(); speech?.shutdown() } catch (_: Exception) {}; speech = null }

    private fun heard(json: String?) {
        // 부르지 않았는데 뜨지 않게: 말이 끝난 최종 결과만, 「비서야/헤이 비서」로 시작할 때만, 단어마다 확신이 높을 때만
        val o = try { JSONObject(json ?: "") } catch (_: Exception) { return }
        val t = o.optString("text").trim(); if (t.isEmpty()) return
        if (!WAKE_START.containsMatchIn(t)) return
        val words = o.optJSONArray("result")
        if (words != null) {
            var low = false
            for (k in 0 until minOf(words.length(), 2)) if (words.getJSONObject(k).optDouble("conf", 1.0) < 0.95) low = true
            if (low) return
            // 「비서」와 「야」가 이어서 또박또박 들렸을 때만 (TV·남의 말 속 「비서 … 야」는 사이가 벎)
            if (words.length() >= 2) {
                val gap = words.getJSONObject(1).optDouble("start", 0.0) - words.getJSONObject(0).optDouble("end", 0.0)
                if (gap > 0.35) return
            }
            // 긴 말 한가운데 섞인 「비서야」(드라마 대사 등)는 무시
            if (words.length() > 9) return
        }
        pause()
        val i = Intent(this, VoiceActivity::class.java).putExtra("wake", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        // 지금 보는 앱 위에 바로 띄움: ① 접근성(화면 가져오기 버튼)이 켜져 있으면 그쪽에서 ② 「다른 앱 위에 표시」 허용이면 직접
        talking = true
        var tried = ActivityLogService.show(i)
        if (!tried && Settings.canDrawOverlays(this)) tried = try { showWithOverlay(i); true } catch (_: Exception) { false }
        // 3초 안에 대화창이 안 뜨면(폰이 막았으면) 알림으로 대신 + 다시 듣기
        if (tried) { h.postDelayed({ if (!VoiceActivity.open) notifyFallback(i) }, 3000); return }
        notifyFallback(i)
    }

    /** 「다른 앱 위에 표시」 허용일 때: 작은 표시창을 먼저 띄우고 열기 */
    private fun showWithOverlay(i: Intent) {
        val wm = getSystemService(android.view.WindowManager::class.java)
        val v = android.view.View(this)
        val lp = android.view.WindowManager.LayoutParams(1, 1, android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, android.graphics.PixelFormat.TRANSLUCENT)
        wm.addView(v, lp)
        h.postDelayed({ try { startActivity(i) } catch (_: Exception) {} }, 250)
        h.postDelayed({ try { wm.removeView(v) } catch (_: Exception) {} }, 2500)
    }

    private fun notifyFallback(i: Intent) {
        // 둘 다 안 되면 알림으로 (누르면 대화)
        val pi = PendingIntent.getActivity(this, 8, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(this, ChatNotify.CHANNEL).setSmallIcon(R.drawable.ic_notify).setContentTitle("비서")
            .setContentText("네, 말씀하세요").setFullScreenIntent(pi, true).setContentIntent(pi).setAutoCancel(true)
            .setCategory(Notification.CATEGORY_CALL).build()
        try { getSystemService(NotificationManager::class.java).notify(NID + 1, n) } catch (_: SecurityException) {}
        h.postDelayed({ talking = false; resume() }, 20_000)   // 알림을 안 누르면 다시 기다림
    }

    override fun onPartialResult(h: String?) {}   // 말 중간 결과로는 안 깸 (잘못 깨는 걸 줄임)
    override fun onResult(h: String?) = heard(h)
    override fun onFinalResult(h: String?) = heard(h)
    override fun onError(e: Exception?) { pause(); h.postDelayed({ resume() }, 3000) }
    override fun onTimeout() { pause(); resume() }
    // onError 뒤 3초 재시도도 다른 앱이 녹음 중이면 resume()에서 멈춤

    override fun onDestroy() { try { unregisterReceiver(screen) } catch (_: Exception) {}; try { getSystemService(android.media.AudioManager::class.java).unregisterAudioRecordingCallback(recCb) } catch (_: Exception) {}; pause(); try { model?.close() } catch (_: Exception) {}; super.onDestroy() }

    companion object {
        private const val CH = "wake"
        private const val NID = 7101
        /** 녹음, 회의 앱 (패키지 이름이나 앱 이름으로) */
        private val REC_APP = Regex("(?i)voicenote|recorder|record|clova|clovanote|daglo|zoom|teams|tachyon|apps\\.meet|webex|otter|whale\\.meeting|녹음|레코더|클로바|다글로|회의|미팅|줌")
        private val WAKE_START = Regex("^(비서 ?야|헤이 ?비서|모찌 ?야)( |$)")
        // 「비서 야」 외에 흔한 말을 함께 넣어서 다른 말을 비서로 잘못 듣지 않게 함
        private const val GRAMMAR = "[\"비서 야\", \"헤이 비서\", \"모찌 야\", \"모찌\", \"비서\", \"[unk]\", " +
            "\"오늘\", \"내일\", \"어제\", \"지금\", \"이거\", \"그거\", \"뭐\", \"왜\", \"어디\", \"언제\", \"누구\", \"얼마\", \"몇\", \"시\", \"분\", \"날씨\", \"일정\", \"알려 줘\", \"해 줘\", \"어때\", \"좋아\", \"네\", \"아니\", \"응\", \"그래\", \"진짜\", \"너무\", \"많이\", \"조금\", \"집\", \"회사\", \"밥\", \"먹어\", \"커피\", \"가자\", \"엄마\", \"아빠\", \"오빠\", \"언니\", \"여보\", \"고양이\", \"돈\", \"카드\", \"썼어\", \"샀어\", \"배달\", \"주문\", \"전화\", \"문자\", \"사진\", \"틀어\", \"꺼\", \"켜\", \"티비\", \"드라마\", \"회의\", \"출근\", \"퇴근\", \"병원\", \"시간\", \"저녁\", \"아침\", \"점심\", \"주말\", \"여기\", \"거기\", \"이제\", \"그냥\", \"근데\", \"그리고\", \"고마워\", \"안녕\", \"우리\", \"너\", \"나\", \"이\", \"그\", \"저\", \"것\", \"거\", \"수\", \"좀\", \"다\", \"또\", \"더\", \"안\", \"못\", \"잘\", \"하고\", \"했어\", \"있어\", \"없어\", \"같아\", \"봐\", \"말\", \"이야\", \"예요\", \"요\", \"어\", \"아\", \"음\", \"사람\", \"친구\", \"마트\", \"차\", \"버스\", \"지하철\", \"택시\", \"물\", \"비\", \"비가\", \"비싸\", \"비상\", \"비슷한\", \"비밀\", \"비행기\", \"서울\", \"서비스\", \"야\", \"헤이\"]"

        fun on(ctx: Context) = ctx.getSharedPreferences("wake", MODE_PRIVATE).getBoolean("on", false)
        /** 지금 마이크로 듣고 있나 (서비스가 죽었거나 멈췄으면 false) */
        @Volatile var listening = false
        @Volatile private var lastFix = 0L
        /** 화면이 켜져 있는데 안 듣고 있으면 다시 켬. 주기적으로 불림 (업데이트, 폰의 앱 정리 뒤에도 살아나게) */
        fun heal(ctx: Context) {
            if (listening || !on(ctx) || !ready(ctx) || VoiceActivity.open || VoicePill.active) return
            val now = System.currentTimeMillis(); if (now - lastFix < 20_000) return
            lastFix = now; send(ctx, "resume")
        }
        fun modelDir(ctx: Context) = File(ctx.filesDir, "vosk-ko")
        fun ready(ctx: Context) = File(modelDir(ctx), "am/final.mdl").exists()
        /** 불렸을 때 다른 앱 위에 바로 뜰 수 있나 */
        fun canShow(ctx: Context) = ActivityLogService.enabled(ctx) || Settings.canDrawOverlays(ctx)

        private fun channel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CH) == null)
                nm.createNotificationChannel(NotificationChannel(CH, "「비서야」 듣는 중", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        }

        fun send(ctx: Context, action: String) {
            if (!on(ctx) || !ready(ctx)) return
            try { ctx.startForegroundService(Intent(ctx, WakeService::class.java).setAction(action)) } catch (_: Exception) {}
        }

        /** 켜기/끄기. 켤 때 모델이 없으면 받음(약 87MB, 한 번만). 결과: on | off | downloading | err:.. */
        fun set(ctx: Context, enable: Boolean, progress: (String) -> Unit): String {
            ctx.getSharedPreferences("wake", MODE_PRIVATE).edit().putBoolean("on", enable).apply()
            if (!enable) { ctx.stopService(Intent(ctx, WakeService::class.java)); listening = false; VoicePill.stop(false); VoiceActivity.closeNow(); return "off" }
            if (ready(ctx)) { send(ctx, "resume"); return "on" }
            Thread {
                try {
                    val tmp = File(ctx.cacheDir, "vosk.zip")
                    val c = URL("https://alphacephei.com/vosk/models/vosk-model-small-ko-0.22.zip").openConnection()
                    val total = c.contentLengthLong.coerceAtLeast(1)
                    var got = 0L; var last = -1
                    c.getInputStream().use { inp -> tmp.outputStream().use { out ->
                        val buf = ByteArray(65536); while (true) { val n = inp.read(buf); if (n < 0) break; out.write(buf, 0, n); got += n
                            val p = (got * 100 / total).toInt(); if (p != last && p % 5 == 0) { last = p; progress("downloading:$p") } } } }
                    val dir = modelDir(ctx); val part = File(ctx.filesDir, "vosk-tmp"); part.deleteRecursively(); part.mkdirs()
                    ZipInputStream(tmp.inputStream()).use { z -> while (true) { val e = z.nextEntry ?: break
                        val name = e.name.substringAfter('/'); if (name.isEmpty()) continue
                        val f = File(part, name); if (!f.canonicalPath.startsWith(part.canonicalPath)) continue
                        if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) } } } }
                    dir.deleteRecursively(); part.renameTo(dir); tmp.delete()
                    send(ctx, "resume"); progress("on")
                } catch (e: Exception) { progress("err:" + (e.message ?: "받기 실패")) }
            }.start()
            return "downloading:0"
        }
    }
}
