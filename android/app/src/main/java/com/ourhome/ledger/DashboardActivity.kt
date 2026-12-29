package com.ourhome.ledger

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 가계부 화면.
 * - 화면(HTML)과 마지막 데이터를 폰에 저장해 두고 바로 띄움 → 웹사이트처럼 매번 기다리지 않음
 * - 뒤에서 서버에 새 데이터·새 화면이 있는지 확인해서 자동으로 바꿈 → 화면을 고쳐도 앱 재설치 필요 없음
 */
class DashboardActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var prefs: Prefs
    private val io = Executors.newCachedThreadPool()
    private val uiFile by lazy { File(filesDir, "ui.html") }
    private var shownUi: String? = null
    @Volatile private var servedCache = false
    @Volatile private var pendingFresh: String? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (!prefs.configured) {
            startActivity(Intent(this, MainActivity::class.java)); finish(); return
        }
        web = WebView(this)
        // 안드로이드 15: 화면이 상태바·하단 제스처 줄 밑으로 들어가지 않게 그만큼 띄움
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bg = if (dark) Color.parseColor("#111111") else Color.parseColor("#f5f4f0")
        val root = FrameLayout(this); rootView = root
        root.setBackgroundColor(bg)
        web.setBackgroundColor(bg)
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.setSystemBarsAppearance(
                if (dark) 0 else (android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS),
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "LedgerApp")
        // 사진 붙이기: 가계부 화면의 파일 선택 → 갤러리/카메라
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                return try {
                    val types = params.acceptTypes.filter { it.isNotBlank() }
                    val pick = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(if (types.size == 1) types[0] else "*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                    if (types.size > 1) pick.putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                    startActivityForResult(Intent.createChooser(pick, if (types.all { it.startsWith("image/") } && types.isNotEmpty()) "사진 고르기" else "파일 고르기"), REQ_FILE); true
                } catch (_: Exception) { fileCb = null; false }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url.toString()
                if (u.startsWith(BASE)) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (_: Exception) {}
                return true
            }
        }
        // 가계부 푸시 알림: 권한 요청(안드로이드 13+) + 1시간마다 확인 예약
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            need.add(android.Manifest.permission.POST_NOTIFICATIONS)
        if (checkSelfPermission(android.Manifest.permission.READ_CALENDAR) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            need.add(android.Manifest.permission.READ_CALENDAR)   // 비서: 오늘 일정 챙기기
        if (checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            need.add(android.Manifest.permission.WRITE_CALENDAR)  // 비서: "캘린더에 넣어줘"
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 7)
        AlertWorker.ensureChannel(this)
        AlertWorker.schedule(this)
        if (UsageWorker.granted(this)) UsageWorker.schedule(this)
        val cached = if (uiFile.exists()) uiFile.readText() else null
        if (cached != null) show(cached) else web.loadDataWithBaseURL(BASE, assets.open("boot.html").bufferedReader().readText(), "text/html", "utf-8", null)
        io.execute { refreshUi() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILE) {
            val uris = mutableListOf<Uri>()
            if (resultCode == RESULT_OK) { data?.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }; if (uris.isEmpty()) data?.data?.let { uris.add(it) } }
            fileCb?.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null); fileCb = null
            return
        }
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        val open = i.getStringExtra("open")
        if (open != null && ::web.isInitialized) web.evaluateJavascript("window.go && go(" + JSONObject.quote(open) + ")", null)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        Perms.denied(this, code, res)
        if (::web.isInitialized) web.evaluateJavascript("window.__perms && __perms()", null)
        if (code == 8 && res.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) Bridge().wakeSet(true)
    }

    private var pausedAt = 0L
    override fun onPause() { super.onPause(); visible = false; pausedAt = System.currentTimeMillis() }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) web.evaluateJavascript("window.__perms && __perms()", null)   // 설정에서 돌아오면 권한 화면 새로고침
        WakeService.send(this, "resume")   // 재부팅 뒤엔 앱을 한 번 열면 다시 듣기 시작
        visible = true
        Pet.ensure(this)
        Thread { try { UpdateActivity.check(applicationContext) } catch (_: Exception) {} }.start()   // 새 버전 있으면 알림
        // 사용 정보 접근을 막 허용하고 돌아왔으면 바로 한 번 모으고 예약
        if (UsageWorker.granted(this)) {
            UsageWorker.schedule(this)
            if (prefs.usageOn) androidx.work.WorkManager.getInstance(this).enqueueUniqueWork("phone-usage-now", androidx.work.ExistingWorkPolicy.KEEP,
                androidx.work.OneTimeWorkRequestBuilder<UsageWorker>().build())
            if (::web.isInitialized) web.evaluateJavascript("window.__usageGranted && window.__usageGranted()", null)
        }
        // 다른 앱 갔다 돌아오면 새 화면이 있는지 다시 확인
        if (::web.isInitialized && shownUi != null) {
            val away = pausedAt > 0 && System.currentTimeMillis() - pausedAt > 30 * 60_000
            // 오래 쉬었다 왔으면, 저장해 둔 새 화면이 있을 때 그걸로 (한 번만 로딩)
            if (away && uiFile.exists()) { val h = uiFile.readText(); if (h != shownUi) show(h) }
            if (away) openedAt = System.currentTimeMillis()
            io.execute { refreshUi() }
        }
    }

    private fun show(html: String) {
        shownUi = html
        servedCache = false
        // 비서 알림을 눌러서 왔으면 비서 탭으로
        val open = intent?.getStringExtra("open")
        val pre = if (open != null) "<script>window.__openTab=" + JSONObject.quote(open) + "</script>" else ""
        web.loadDataWithBaseURL(BASE, pre + html, "text/html", "utf-8", null)
    }

    private var openedAt = System.currentTimeMillis()
    @Volatile private var touchedAt = 0L
    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean { touchedAt = System.currentTimeMillis(); return super.dispatchTouchEvent(e) }

    /** 지금 보이는 화면이 옛것이어도 뜨게, 앱이 직접 단추를 넣음 */
    private fun newUiBar() = web.evaluateJavascript("(function(){if(document.getElementById('nuiBar'))return;var b=document.createElement('button');b.id='nuiBar';" +
        "b.textContent='새 화면이 나왔어요. 눌러서 바꾸기';b.style.cssText='position:fixed;left:16px;right:16px;top:12px;z-index:99999;border:0;padding:14px;font:700 15px sans-serif;background:#221f2b;color:#fff;border-radius:4px';" +
        "b.onclick=function(){b.textContent='바꾸는 중';LedgerApp.newUi()};document.body.appendChild(b)})()", null)

    /** 서버에서 최신 화면을 받아, 바뀌었으면 저장하고 다시 띄움 */
    private fun refreshUi() {
        try {
            val conn = (URL(prefs.url + "?app=ui&h=" + Uri.encode(prefs.key)).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 30_000
            }
            val body = conn.inputStream.bufferedReader().readText(); conn.disconnect()
            val o = JSONObject(body)
            if (!o.optBoolean("ok")) return
            val html = o.getString("html")
            if (html == shownUi) return
            uiFile.writeText(html)
            // 막 열어서 아직 안 만졌으면 바로 바꾸고, 쓰는 중이면 위에 「새 화면이 나왔어요」 단추를 띄움 (누르면 바뀜)
            runOnUiThread { if (isFinishing) return@runOnUiThread
                if (shownUi == null || touchedAt < openedAt && System.currentTimeMillis() - openedAt < 20_000) show(html) else newUiBar() }
        } catch (_: Exception) { /* 인터넷이 없으면 저장된 화면 그대로 */ }
    }

    private fun dataFile(k: String) = File(filesDir, "data_" + Integer.toHexString(k.hashCode()) + ".json")

    private fun remote(fn: String, k: String, args: String): String {
        val res = Sender.post(prefs.url, JSONObject().put("rpc", fn).put("h", prefs.key).put("k", k).put("args", JSONArray(args)))
        if (!res.optBoolean("ok")) throw IllegalStateException(res.optString("error", "서버 오류"))
        return when (val r = res.opt("result")) {
            null, JSONObject.NULL -> "null"
            is String -> JSONObject.quote(r)
            else -> r.toString()
        }
    }

    private fun reply(id: String, ok: Boolean, json: String) = runOnUiThread {
        web.evaluateJavascript("window.__rpc(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(json) + ")", null)
    }

    private var rootView: FrameLayout? = null

    inner class Bridge {
        @JavascriptInterface
        fun rpc(id: String, fn: String, k: String, args: String) {
            if (fn == "apiLoad") {
                pendingFresh?.let { pendingFresh = null; reply(id, true, it); return }
                val f = dataFile(k)
                if (!servedCache && f.exists()) {
                    // 저장된 데이터로 먼저 그리고, 새 데이터는 뒤에서 받아 다시 그림
                    servedCache = true
                    reply(id, true, f.readText())
                    io.execute {
                        try {
                            val r = remote(fn, k, args); f.writeText(r); pendingFresh = r
                            runOnUiThread { web.evaluateJavascript("window.__appFresh && window.__appFresh()", null) }
                        } catch (_: Exception) {}
                    }
                    return
                }
                servedCache = true
            }
            io.execute {
                try {
                    val r = remote(fn, k, args)
                    if (fn == "apiLoad") dataFile(k).writeText(r)
                    reply(id, true, r)
                } catch (e: Exception) {
                    reply(id, false, JSONObject.quote(e.message ?: "연결 오류"))
                }
            }
        }

        @JavascriptInterface
        fun calendar(from: Double, to: Double): String = Native.calendar(this@DashboardActivity, from.toLong(), to.toLong())

        @JavascriptInterface
        fun geocode(addr: String): String = Native.geocode(this@DashboardActivity, addr)

        @JavascriptInterface
        fun calendarAdd(title: String, start: Double, end: Double, allDay: Boolean, location: String, note: String): String =
            Native.calendarAdd(this@DashboardActivity, title, start.toLong(), end.toLong(), allDay, location, note)
        /** 비서에게 말을 보낸 뒤: 앱을 나가도 답이 오면 알림 */
        /** 「○○ 열어 줘」만 있는 말이면 폰이 바로 엶. 연 앱 이름, 아니면 빈 글 */
        @JavascriptInterface
        fun quickOpen(t: String): String = Apps.quick(this@DashboardActivity, t).orEmpty()

        @JavascriptInterface
        fun chatRead() = ChatNotify.read(this@DashboardActivity)

        @JavascriptInterface
        fun waitReply(k: String) { prefs.viewKey = k; ReplyWorker.start(this@DashboardActivity, k) }

        @JavascriptInterface
        fun setViewKey(k: String) { prefs.viewKey = k; AssistWidget.refresh(this@DashboardActivity) }

        /** 비서가 「최근 스크린샷/다운로드 보여 주세요」 하면 → 올리고 결과를 화면에 알림 */
        @JavascriptInterface
        fun uploadRecent(k: String, kind: String, n: Int, actId: String) {
            Thread {
                val r = try { Files.uploadRecent(this@DashboardActivity, k, kind, n, actId) } catch (e: Exception) { "err:" + e.message }
                runOnUiThread { web.evaluateJavascript("window.__uploaded && __uploaded(" + JSONObject.quote(r) + "," + JSONObject.quote(kind) + ")", null) }
            }.start()
        }

        /** 「비서야」 호출어 상태: off | on | downloading:N | need-mic */
        @JavascriptInterface
        fun wakeState(): String = if (!WakeService.on(this@DashboardActivity)) "off" else if (!WakeService.ready(this@DashboardActivity)) "downloading" else if (WakeService.canShow(this@DashboardActivity)) "on" else "on:noshow"

        @JavascriptInterface
        fun wakeSet(on: Boolean) = runOnUiThread {
            if (on && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 8); return@runOnUiThread }
            val cb = { st: String -> runOnUiThread { web.evaluateJavascript("window.__wake && __wake(" + JSONObject.quote(st) + ")", null) } }
            cb(WakeService.set(this@DashboardActivity, on, cb))
            // 화면이 꺼져 있거나 다른 앱을 쓰는 중에도 바로 뜨게: 「다른 앱 위에 표시」
            if (on && !android.provider.Settings.canDrawOverlays(this@DashboardActivity))
                try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
        }

        /** 폰 안에서 도는 Claude(Termux) 연결: 켜면 붙여 넣을 한 줄을 복사해 줌 */
        @JavascriptInterface
        fun localState(): Boolean = LocalServer.on(this@DashboardActivity)

        @JavascriptInterface
        fun liveState(): Boolean = Live.on(this@DashboardActivity)
        @JavascriptInterface
        fun liveSet(on: Boolean) = Live.set(this@DashboardActivity, on)

        @JavascriptInterface
        fun localSet(on: Boolean): String {
            if (!on) { LocalServer.disable(this@DashboardActivity); return "" }
            val c = LocalServer.enable(this@DashboardActivity)
            runOnUiThread { getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("모찌", c).apply {
                description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) } }) }
            return c
        }

        @JavascriptInterface
        fun newUi() = runOnUiThread { if (uiFile.exists()) show(uiFile.readText()) }
        /** 새로고침 단추를 누르면 새 화면도 확인 */
        @JavascriptInterface
        fun checkUi() { io.execute { refreshUi() } }

        /** 맨 위 상태 줄과 맨 아래 줄 색을 화면에 맞춤 */
        @JavascriptInterface
        fun barColor(top: String, bottom: String) = runOnUiThread {
            try {
                val t = Color.parseColor(top); val b = Color.parseColor(bottom); val v = rootView ?: return@runOnUiThread
                v.background = object : android.graphics.drawable.Drawable() {
                    private val p = android.graphics.Paint()
                    override fun draw(c: android.graphics.Canvas) { val r = bounds; p.color = b; c.drawRect(r, p); p.color = t; c.drawRect(0f, 0f, r.width().toFloat(), v.paddingTop.toFloat() + 1, p) }
                    override fun setAlpha(a: Int) {}; override fun setColorFilter(f: android.graphics.ColorFilter?) {}
                    @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
                }
                if (Build.VERSION.SDK_INT >= 30) { val L = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS; val N = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    val light = { x: Int -> Color.luminance(x) > 0.45f }
                    window.insetsController?.setSystemBarsAppearance((if (light(t)) L else 0) or (if (light(b)) N else 0), L or N) }
            } catch (_: Exception) {}
        }

        /** 카톡으로 보내기: 글 */
        @JavascriptInterface
        fun shareText(t: String) = Share.text(this@DashboardActivity, t)

        /** 카톡으로 보내기: 사진·파일 (서버에서 받아서) */
        @JavascriptInterface
        fun shareFiles(k: String, idsJson: String) {
            Thread {
                val ids = try { JSONArray(idsJson).let { a -> (0 until a.length()).map { a.getString(it) } } } catch (_: Exception) { emptyList() }
                val r = try { Share.files(this@DashboardActivity, k, ids) } catch (e: Exception) { "err:" + e.message }
                runOnUiThread { web.evaluateJavascript("window.__shared && __shared(" + JSONObject.quote(r) + ")", null) }
            }.start()
        }

        /** 보관함·대화 첨부 열기 (PDF·문서 등) */
        @JavascriptInterface
        fun openFile(k: String, id: String) {
            Thread {
                val r = try { Share.files(this@DashboardActivity, k, listOf(id), true) } catch (e: Exception) { "err:" + e.message }
                runOnUiThread { web.evaluateJavascript("window.__shared && __shared(" + JSONObject.quote(r) + ")", null) }
            }.start()
        }

        /** 음성 대화 열기 */
        @JavascriptInterface
        fun voice() = runOnUiThread { startActivity(Intent(this@DashboardActivity, VoiceActivity::class.java)) }

        /** 음성 대화 중 폰이 이미 한 일(캘린더 넣기 등)인지 */
        @JavascriptInterface
        fun actDone(id: String): Boolean = getSharedPreferences("acts", MODE_PRIVATE).getStringSet("done", emptySet())!!.contains(id)

        /** 비서가 시킨 카톡 방 가져오기. 결과: ok | done | noperm */
        /** 비서가 시킨 폰 조작 한 동작. 결과: ok | done | noperm | stopped */
        @JavascriptInterface
        fun phone(act: String, actId: String): String = try { PhoneAgent.handle(this@DashboardActivity, JSONObject(act), actId) } catch (_: Exception) { "err" }

        @JavascriptInterface
        fun grabRoom(room: String, then: String, actId: String): String = ActivityLogService.grabRoom(this@DashboardActivity, room, then, actId)

        @JavascriptInterface
        fun filesAllowed(): Boolean = Files.allowed()

        @JavascriptInterface
        fun openFilesPerm() = runOnUiThread {
            try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
            catch (_: Exception) { try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun openUrl(url: String) = runOnUiThread { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {} }

        @JavascriptInterface
        fun activityStatus(): String = if (ActivityLogService.enabled(this@DashboardActivity)) (if (prefs.activityOn) "on" else "paused") else "off"

        @JavascriptInterface
        fun setActivity(on: Boolean) {
            prefs.activityOn = on
            if (on && !ActivityLogService.enabled(this@DashboardActivity)) runOnUiThread { ActivityLogService.openSettings(this@DashboardActivity) }
        }

        @JavascriptInterface
        fun openAppInfo() = runOnUiThread { ActivityLogService.openAppInfo(this@DashboardActivity) }

        @JavascriptInterface
        fun usageStatus(): String = if (UsageWorker.granted(this@DashboardActivity)) (if (prefs.usageOn) "on" else "paused") else "off"

        @JavascriptInterface
        fun setUsage(on: Boolean) {
            prefs.usageOn = on
            if (on && !UsageWorker.granted(this@DashboardActivity)) runOnUiThread { UsageWorker.openSettings(this@DashboardActivity) }
            else if (on) androidx.work.WorkManager.getInstance(this@DashboardActivity).enqueue(androidx.work.OneTimeWorkRequestBuilder<UsageWorker>().build())
        }

        @JavascriptInterface
        fun perms(): String = Perms.state(this@DashboardActivity)

        @JavascriptInterface
        fun permOpen(key: String) = runOnUiThread { Perms.open(this@DashboardActivity, key) }

        /** 비서 고양이: on | off | noperm(접근성·다른 앱 위 표시 둘 다 없음) */
        @JavascriptInterface
        fun petState(): String = if (!Pet.on(this@DashboardActivity)) "off" else if (ActivityLogService.live() != null || android.provider.Settings.canDrawOverlays(this@DashboardActivity)) "on" else "noperm"

        @JavascriptInterface
        fun petSet(on: Boolean) = runOnUiThread { Pet.set(this@DashboardActivity, on) }

        /** 설정의 「앱 업데이트 확인」 */
        @JavascriptInterface
        fun appUpdate() = runOnUiThread { startActivity(Intent(this@DashboardActivity, UpdateActivity::class.java)) }

        @JavascriptInterface
        fun openSettings() = runOnUiThread { startActivity(Intent(this@DashboardActivity, MainActivity::class.java)) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 팝업이 떠 있으면 팝업만 닫고, 다른 탭이면 홈으로. 홈에서 누르면 정말 닫을지 물어봄
        if (!::web.isInitialized) { askExit(); return }
        web.evaluateJavascript("window.__back ? __back() : 'exit'") { r -> if (r?.contains("ok") != true) askExit() }
    }

    private var exitDlg: android.app.AlertDialog? = null
    private fun askExit() {
        if (exitDlg?.isShowing == true) return
        exitDlg = android.app.AlertDialog.Builder(this).setMessage("가계부를 닫을까요?")
            .setPositiveButton("닫기") { _, _ -> finish() }
            .setNegativeButton("취소", null).show()
    }

    companion object { const val BASE = "https://ledger.app/"; private const val REQ_FILE = 41
        @Volatile var visible = false }
}
