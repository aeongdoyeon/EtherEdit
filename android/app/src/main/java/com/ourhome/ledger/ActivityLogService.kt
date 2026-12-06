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

    override fun onDestroy() { if (live === this) live = null; super.onDestroy() }

    override fun onServiceConnected() {
        live = this
        // 「화면 가져오기」 버튼: 누르면 지금 화면(카톡이면 대화 전체)을 비서에게
        grab = ScreenGrab(this)
        try {
            accessibilityButtonController.registerAccessibilityButtonCallback(object : android.accessibilityservice.AccessibilityButtonController.AccessibilityButtonCallback() {
                override fun onClicked(c: android.accessibilityservice.AccessibilityButtonController) {
                    // 누른 동안만 모든 앱 화면을 읽을 수 있게 잠깐 풀었다가, 끝나면 원래대로
                    grabbing = true; serviceInfo = serviceInfo.apply { packageNames = null }
                    grab?.start { grabbing = false; val apps = AppLog.apps(this@ActivityLogService); serviceInfo = serviceInfo.apply { packageNames = if ("*" in apps) null else apps.toTypedArray() } }
                }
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

        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (e.isPassword || e.source?.isPassword == true) return
                val t = e.text.joinToString(" ").trim()
                if (t.length >= 2) { query = AppLog.mask(t).take(80); queryAt = now; queryPkg = pkg }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val label = (e.text.joinToString(" ").ifBlank { e.contentDescription?.toString().orEmpty() }).trim()
                if (label.isEmpty() || label.length > 40 || BORING.matches(label)) return
                if (KEY.containsMatchIn(label)) AppLog.add(this, pkg, "누름", AppLog.mask(label), screenTexts())
                else if (label.length >= 2) AppLog.add(this, pkg, "선택", AppLog.mask(label), "")
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> { /* 화면 바뀜: 위에서 검색어 확정 */ }
        }
    }

    private fun flushQuery() {
        if (query.length >= 2) AppLog.add(this, queryPkg, if (queryPkg in AppLog.MESSENGERS) "입력" else "검색", query, "")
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

    companion object {
        @Volatile private var live: ActivityLogService? = null
        /** 접근성 서비스가 켜져 있으면 그 이름으로 화면을 띄움 (다른 앱을 쓰는 중에도 뜸) */
        fun show(i: Intent): Boolean = live?.let { s -> try { s.startActivity(i); true } catch (_: Exception) { false } } ?: false
        private val KEY = Regex("길찾기|안내\\s*시작|출발|도착|경유|경로|대중교통|자동차|도보|자전거|택시|저장|공유|전화|예약|주차")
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
            val res = Sender.post(prefs.url, JSONObject().put("key", prefs.key).put("who", prefs.who).put("appEvents", arr))
            if (res.optBoolean("ok")) {
                res.optJSONArray("apps")?.let { a -> AppLog.setApps(applicationContext, (0 until a.length()).map { a.getString(it) }) }
                Result.success()
            } else { AppLog.putBack(applicationContext, arr); Result.retry() }
        } catch (_: Exception) { AppLog.putBack(applicationContext, arr); Result.retry() }
    }
}
