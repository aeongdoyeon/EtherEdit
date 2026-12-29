package com.ourhome.ledger

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 앱 안 활동 기록 (본인이 접근성에서 켠 경우만).
 * 정해 둔 앱(기본: 네이버 지도)에서 ① 검색어 ② 누른 버튼(길찾기·안내 시작 등)과 그때 화면의 장소 이름만 기록.
 * 비밀번호 칸은 읽지 않음. 다른 앱은 이벤트 자체가 안 들어옴.
 */
class ActivityLogService : AccessibilityService() {
    private var query = ""
    private var queryAt = 0L
    private var queryPkg = ""
    private var skip: Set<String> = emptySet()

    private var grab: ScreenGrab? = null
    private var grabbing = false

    // 시크릿(비밀) 모드: 그 브라우저에서 한 건 아무것도 안 남김 (도연님 요청 2026-12-08)
    // 판단: ① 화면에 「시크릿, 비밀 모드, Incognito, InPrivate」 표시 ② 캡처가 막힌 화면(시크릿 탭은 캡처 금지)
    // 모르면 안 남김. 한 번 시크릿으로 보이면 일반 화면이 확인될 때까지 계속 시크릿
    private val secret = HashMap<String, Boolean>()      // 패키지 → 지금 시크릿인지 (없으면 아직 모름)
    private val checkedAt = HashMap<String, Long>()
    private fun isBrowser(pkg: String) = pkg in BROWSERS || Regex("browser|chrome|firefox|whale|opera|brave|edge|emmx|duckduckgo|vivaldi|sbrowser|kiwi", RegexOption.IGNORE_CASE).containsMatchIn(pkg)
    /** 지금 이 앱에서 기록해도 되는지. 브라우저가 아니면 항상 됨 */
    private fun mayLog(pkg: String): Boolean {
        if (!isBrowser(pkg)) return true
        checkSecret(pkg)
        return secret[pkg] == false
    }
    private fun checkSecret(pkg: String) {
        val now = System.currentTimeMillis()
        if (now - (checkedAt[pkg] ?: 0L) < 1500) return
        checkedAt[pkg] = now
        if (markerOnScreen()) { secret[pkg] = true; return }
        if (android.os.Build.VERSION.SDK_INT < 30) { secret[pkg] = secret[pkg] ?: true; return }   // 캡처로 확인 못 하는 폰: 표시가 없어도 앞서 시크릿이었으면 그대로
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(r: ScreenshotResult) { try { r.hardwareBuffer.close() } catch (_: Exception) {}; secret[pkg] = false }
                override fun onFailure(code: Int) { if (code == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) secret[pkg] = true }   // 너무 잦음 등은 앞 판단 유지
            })
        } catch (_: Exception) {}
    }
    private fun markerOnScreen(): Boolean {
        var hit = false
        fun walk(n: AccessibilityNodeInfo?, depth: Int, budget: IntArray) {
            if (n == null || hit || depth > 25 || budget[0]-- <= 0) return
            val t = listOf(n.text, n.contentDescription, n.viewIdResourceName).joinToString(" ") { it?.toString().orEmpty() }
            if (SECRET_MARK.containsMatchIn(t)) { hit = true; return }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, budget)
        }
        try { walk(rootInActiveWindow, 0, intArrayOf(400)) } catch (_: Exception) {}
        return hit
    }

    override fun onDestroy() { if (live === this) live = null; MochiPoll.stop(); LocalServer.stop(); Pet.detach(this); super.onDestroy() }

    override fun onServiceConnected() {
        live = this
        Pet.ensure(this)   // 화면 구석 비서 고양이
        LocalServer.start(this)
        MochiPoll.start(this)   // 모찌가 먼저 보낸 것(루틴 알림, 폰 조작)을 바로 받기
        // 앱 업데이트·재부팅 뒤엔 「모찌야」 듣기가 꺼져 있음 → 접근성이 다시 붙을 때 다시 켬 (전엔 앱을 열어야만 켜졌음)
        android.os.Handler(mainLooper).postDelayed({ WakeService.send(this, "resume") }, 3000)
        // 「화면 가져오기」 버튼: 누르면 지금 화면(카톡이면 대화 전체)을 비서에게
        grab = ScreenGrab(this)
        try {
            accessibilityButtonController.registerAccessibilityButtonCallback(object : android.accessibilityservice.AccessibilityButtonController.AccessibilityButtonCallback() {
                override fun onClicked(c: android.accessibilityservice.AccessibilityButtonController) { runGrab(null) }
            })
        } catch (_: Exception) {}
        // 서버에서 받은 앱 목록으로 바꿈 (없으면 네이버 지도)
        val apps = AppLog.apps(this)
        serviceInfo = serviceInfo.apply { packageNames = if ("*" in apps) null else apps.toTypedArray() }
        skip = AppLog.skipPackages(this)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        if (grabbing || pkg in skip || !Prefs(this).activityOn) return
        val now = System.currentTimeMillis()
        // 다 친 검색어: 4초 동안 안 바뀌었거나 다른 동작이 생기면 확정
        if (query.isNotEmpty() && (now - queryAt > 4000 || e.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)) flushQuery()

        if (isBrowser(pkg)) checkSecret(pkg)
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (e.isPassword || e.source?.isPassword == true) return
                if (isBrowser(pkg) && secret[pkg] == true) { query = ""; return }
                val t = e.text.joinToString(" ").trim()
                if (t.length >= 2) { query = AppLog.mask(t).take(80); queryAt = now; queryPkg = pkg }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val label = (e.text.joinToString(" ").ifBlank { e.contentDescription?.toString().orEmpty() }).trim()
                if (label.isEmpty() || label.length > 40 || BORING.matches(label)) return
                if (!mayLog(pkg)) return
                if (KEY.containsMatchIn(label)) AppLog.add(this, pkg, "누름", AppLog.mask(label), screenTexts())
                else if (label.length >= 2) AppLog.add(this, pkg, "선택", AppLog.mask(label), "")
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> { /* 화면 바뀜: 위에서 검색어 확정 */ }
        }
    }

    private fun flushQuery() {
        if (query.length >= 2 && mayLog(queryPkg)) AppLog.add(this, queryPkg, if (queryPkg in AppLog.MESSENGERS) "입력" else "검색", query, "")
        query = ""
    }

    /** 지금 화면에 보이는 짧은 글자들 (장소 이름·주소·소요 시간) — 비밀번호 칸 제외 */
    private fun screenTexts(): String {
        val out = LinkedHashSet<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30 || out.size >= 14) return
            if (!n.isPassword) {
                val t = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
                if (t.length in 2..40 && !t.all { it.isDigit() || it == ':' }) out.add(AppLog.mask(t))
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        try { walk(rootInActiveWindow, 0) } catch (_: Exception) {}
        return out.joinToString(" | ")
    }

    override fun onInterrupt() {}

    /** 누른 동안만 모든 앱 화면을 읽을 수 있게 잠깐 풀었다가, 끝나면 원래대로 */
    // 다루는 동안만: 모든 앱 + 화면의 모든 칸(접근성에 '중요하지 않다'고 표시된 칸까지) 읽기
    private fun unlock() { grabbing = true; serviceInfo = serviceInfo.apply { packageNames = null; flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS } }
    private fun relock() { grabbing = false; val apps = AppLog.apps(this); serviceInfo = serviceInfo.apply { packageNames = if ("*" in apps) null else apps.toTypedArray(); flags = flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS.inv() } }
    private fun runGrab(auto: String?) { unlock(); grab?.start({ relock() }, auto) }

    // 비서가 폰을 다룰 때 (PhoneAgent)
    fun unlockAll() = unlock()
    fun relockAll() = relock()
    fun stopGrab() { grab?.cancel() }
    fun grabFor(then: String, voice: Boolean) { unlock(); grab?.start({ relock(); PhoneAgent.hidePill() }, then, voice) }

    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * 비서가 「잘앤제니뜨 대화 가져와」를 시켰을 때: 카톡을 열고 그 방을 찾아 들어가 화면 가져오기를 자동으로.
     * 방 목록에서 이름이 가장 비슷한 방을 찾음. 못 찾으면 알려 주고 멈춤.
     */
    private fun openRoom(room: String, then: String) {
        val li = packageManager.getLaunchIntentForPackage(ScreenGrab.KAKAO) ?: run { toast("카카오톡이 없어요"); return }
        unlock()
        try { startActivity(li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { relock(); toast("카카오톡을 못 열었어요"); return }
        toast("카톡에서 「$room」 방을 찾는 중")
        var tries = 0; var tab = false; var scrolls = 0; var backs = 0
        val want = norm(room)
        fun tick() {
            if (++tries > 30) { relock(); toast("「$room」 방을 못 찾았어요. 방을 열고 화면 가져오기 버튼을 눌러 주세요"); return }
            val root = rootInActiveWindow
            if (root == null || root.packageName?.toString() != ScreenGrab.KAKAO) { ui.postDelayed({ tick() }, 700); return }
            val nodes = mutableListOf<AccessibilityNodeInfo>(); var input = false
            val dm = resources.displayMetrics; var top = ""
            fun walk(n: AccessibilityNodeInfo?, d: Int) {
                if (n == null || d > 40) return
                if (n.isEditable) input = true
                val t = n.text?.toString()?.trim().orEmpty()
                if (t.length in 1..60) { val r = android.graphics.Rect(); n.getBoundsInScreen(r)
                    if (r.bottom < dm.heightPixels * 0.13) { if (top.isEmpty()) top = t } else nodes.add(n) }
                for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
            }
            walk(root, 0)
            // 이미 그 방 안이면 바로 가져오기
            if (input && sim(norm(top), want) >= 0.6) { grab?.start({ relock() }, then); return }
            // 다른 방 안이면 목록으로
            if (input && backs < 3) { backs++; performGlobalAction(GLOBAL_ACTION_BACK); ui.postDelayed({ tick() }, 800); return }
            val best = nodes.map { it to sim(norm(it.text.toString()), want) }.filter { it.second >= 0.6 }.maxByOrNull { it.second }?.first
            if (best != null) { var c: AccessibilityNodeInfo? = best; var d = 0
                while (c != null && !c.isClickable && d < 6) { c = c.parent; d++ }
                c?.performAction(AccessibilityNodeInfo.ACTION_CLICK); ui.postDelayed({ tick() }, 1300); return }
            // 채팅 탭으로
            if (!tab) { tab = true
                val t = findBy(root) { s -> s == "채팅" || s.startsWith("채팅 탭") || s.startsWith("채팅,") }
                if (t != null) { var c: AccessibilityNodeInfo? = t; var d = 0; while (c != null && !c.isClickable && d < 4) { c = c.parent; d++ }
                    c?.performAction(AccessibilityNodeInfo.ACTION_CLICK); ui.postDelayed({ tick() }, 900); return } }
            // 목록을 아래로 넘기며 찾기
            if (scrolls < 12) { scrolls++
                var big: AccessibilityNodeInfo? = null; var area = 0
                fun sw(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 30) return
                    if (n.isScrollable) { val r = android.graphics.Rect(); n.getBoundsInScreen(r); if (r.width() * r.height() > area) { area = r.width() * r.height(); big = n } }
                    for (i in 0 until n.childCount) sw(n.getChild(i), d + 1) }
                sw(root, 0)
                if (big?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true) { ui.postDelayed({ tick() }, 700); return }
            }
            tries = 99; tick()
        }
        ui.postDelayed({ tick() }, 1200)
    }

    private fun findBy(root: AccessibilityNodeInfo, ok: (String) -> Boolean): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 40 || hit != null) return
            val s = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty(); if (s.isNotEmpty() && ok(s)) { hit = n; return }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return hit
    }

    private fun toast(s: String) = ui.post { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show() }

    companion object {
        @Volatile private var live: ActivityLogService? = null
        fun running() = live != null
        fun live() = live
        /** 비서가 시킨 「카톡 방 가져오기」 — 같은 일은 한 번만. 결과: ok | done | noperm */
        fun grabRoom(ctx: Context, room: String, then: String, actId: String): String {
            val sp = ctx.getSharedPreferences("acts", Context.MODE_PRIVATE)
            synchronized(this) {
                val done = sp.getStringSet("done", emptySet())!!
                if (actId in done) return "done"
                val s = live ?: return "noperm"
                sp.edit().putStringSet("done", (done + actId).toList().takeLast(200).toSet()).apply()
                s.ui.post { s.openRoom(room, then) }
            }
            return "ok"
        }
        fun norm(s: String) = s.replace(Regex("[\\s\\d()\\[\\]\u00b7,.]"), "").lowercase()
        /**
         * 방 이름이 찾는 이름과 얼마나 맞나 (0~1). a = 화면의 방 이름, b = 찾는 이름.
         * 「스튜디오 잘앤제니뜨 관리팀(월화휴무)」처럼 앞뒤에 다른 말이 붙어도 찾는 이름이 들어 있으면 맞음.
         */
        fun sim(a: String, b: String): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            if (a == b) return 1.0
            if (b.length >= 2 && a.contains(b)) return 0.9 + 0.1 * b.length / a.length
            val dp = Array(a.length + 1) { IntArray(b.length + 1) }
            for (i in 1..a.length) for (j in 1..b.length) dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1] + 1 else maxOf(dp[i - 1][j], dp[i][j - 1])
            // 찾는 이름의 글자가 순서대로 얼마나 들어 있나 (오타 한두 글자는 봐줌)
            return dp[a.length][b.length].toDouble() / b.length * 0.85
        }
        /** 접근성 서비스가 켜져 있으면 그 이름으로 화면을 띄움 (다른 앱을 쓰는 중에도 뜸) */
        /**
         * 다른 앱(인스타 등)을 쓰는 중에도 대화창을 띄움.
         * 안드로이드는 뒤에서 화면을 여는 걸 막는데, 우리 앱 창이 하나라도 떠 있으면 허용 → 작은 표시창을 먼저 띄우고 연다.
         */
        /** 그냥 바로 띄우기 (안내 알약 없이 — 모찌가 폰 조작 중이어도 그 알약을 건드리지 않음) */
        fun launch(i: Intent): Boolean {
            val s = live ?: return false
            s.ui.post { try { s.startActivity(i) } catch (_: Exception) {} }
            return true
        }
        fun show(i: Intent): Boolean {
            val s = live ?: return false
            s.ui.post {
                PhoneAgent.showStatus(s, "비서를 부르는 중")
                s.ui.postDelayed({ try { s.startActivity(i) } catch (_: Exception) {} }, 250)
                s.ui.postDelayed({ PhoneAgent.hidePill() }, 2500)
            }
            return true
        }
        private val KEY = Regex("길찾기|안내\\s*시작|출발|도착|경유|경로|대중교통|자동차|도보|자전거|택시|저장|공유|전화|예약|주차")
        private val BROWSERS = setOf("com.android.chrome", "com.sec.android.app.sbrowser", "com.naver.whale", "com.nhn.android.search", "net.daum.android.daum",
            "org.mozilla.firefox", "com.microsoft.emmx", "com.brave.browser", "com.opera.browser", "com.duckduckgo.mobile.android", "com.google.android.googlequicksearchbox")
        private val SECRET_MARK = Regex("시크릿|비밀\\s*모드|비밀 탭|incognito|inprivate|private\\s*(mode|tab|browsing)|secret\\s*mode", RegexOption.IGNORE_CASE)
        private val BORING = Regex("확인|취소|닫기|뒤로|뒤로 가기|더보기|이전|다음|홈|메뉴|검색|X|OK|Back|Close|Navigate up|탐색|위로 이동")

        fun enabled(ctx: Context): Boolean {
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { ComponentName.unflattenFromString(it)?.className == ActivityLogService::class.java.name }
        }
        fun openSettings(ctx: Context) {
            ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        fun openAppInfo(ctx: Context) {
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/** 활동 기록을 모아 두었다가 몇 분마다 서버로 */
object AppLog {
    private const val SP = "applog"

    fun apps(ctx: Context): Set<String> {
        val s = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getString("apps", "") ?: ""
        return if (s.isBlank()) setOf("*") else s.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }
    val MESSENGERS = setOf("com.kakao.talk", "jp.naver.line.android", "com.facebook.orca", "org.telegram.messenger",
        "com.samsung.android.messaging", "com.google.android.apps.messaging", "com.instagram.android", "com.discord")

    /** 6자리 넘는 숫자(인증번호·카드·계좌번호)는 가림 */
    fun mask(t: String): String = t.replace(Regex("\\d[\\d\\- ]{5,}\\d")) { m -> m.value.take(2) + "•".repeat(4) }

    /** 기록 안 하는 앱: 이 앱, 키보드, 시스템 화면, 홈 화면 */
    fun skipPackages(ctx: Context): Set<String> {
        val s = mutableSetOf(ctx.packageName, "com.android.systemui", "com.android.settings", "android")
        try {
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.inputMethodList.forEach { s.add(it.packageName) }
        } catch (_: Exception) {}
        ctx.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName?.let { s.add(it) }
        return s
    }

    fun setApps(ctx: Context, list: List<String>) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putString("apps", list.joinToString(",")).apply()
    }

    @Synchronized
    fun add(ctx: Context, pkg: String, action: String, text: String, screen: String) {
        val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        val arr = JSONArray(sp.getString("q", "[]"))
        arr.put(JSONObject().put("t", System.currentTimeMillis()).put("app", pkg).put("a", action).put("x", text.take(120)).put("s", screen.take(600)))
        val keep = JSONArray(); val from = maxOf(0, arr.length() - 500)
        for (i in from until arr.length()) keep.put(arr.get(i))
        sp.edit().putString("q", keep.toString()).apply()
        WorkManager.getInstance(ctx).enqueueUniqueWork("applog-send", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<AppLogWorker>().setInitialDelay(3, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
    }

    @Synchronized
    fun take(ctx: Context): JSONArray {
        val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        val arr = JSONArray(sp.getString("q", "[]")); sp.edit().putString("q", "[]").apply(); return arr
    }
    @Synchronized
    fun putBack(ctx: Context, arr: JSONArray) {
        val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        val cur = JSONArray(sp.getString("q", "[]"))
        for (i in 0 until cur.length()) arr.put(cur.get(i))
        sp.edit().putString("q", arr.toString()).apply()
    }
}

class AppLogWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (!prefs.configured) return Result.success()
        val arr = AppLog.take(applicationContext)
        if (arr.length() == 0) return Result.success()
        return try {
            val res = Sender.post(prefs.url, JSONObject().put("key", prefs.key).put("who", prefs.who).put("appEvents", arr).put("v", 2))   // v2: 시크릿 모드 안 남김
            if (res.optBoolean("ok")) {
                res.optJSONArray("apps")?.let { a -> AppLog.setApps(applicationContext, (0 until a.length()).map { a.getString(it) }) }
                Result.success()
            } else { AppLog.putBack(applicationContext, arr); Result.retry() }
        } catch (_: Exception) { AppLog.putBack(applicationContext, arr); Result.retry() }
    }
}
