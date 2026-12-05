package com.ourhome.ledger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 설정값과 최근 전송 기록 */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("ledger", Context.MODE_PRIVATE)

    var url: String
        get() = sp.getString("url", "") ?: ""
        set(v) = sp.edit().putString("url", v.trim()).apply()
    var key: String
        get() = sp.getString("key", "") ?: ""
        set(v) = sp.edit().putString("key", v.trim()).apply()
    var who: String
        get() = sp.getString("who", "나") ?: "나"
        set(v) = sp.edit().putString("who", v).apply()
    var smsOn: Boolean
        get() = sp.getBoolean("sms", true)
        set(v) = sp.edit().putBoolean("sms", v).apply()
    var pushOn: Boolean
        get() = sp.getBoolean("push", true)
        set(v) = sp.edit().putBoolean("push", v).apply()

    var activityOn: Boolean
        get() = sp.getBoolean("activityOn", true)
        set(v) = sp.edit().putBoolean("activityOn", v).apply()
    var usageOn: Boolean
        get() = sp.getBoolean("usageOn", true)
        set(v) = sp.edit().putBoolean("usageOn", v).apply()
    var alertsOn: Boolean
        get() = sp.getBoolean("alerts", true)
        set(v) = sp.edit().putBoolean("alerts", v).apply()
    /** 이미 띄운 가계부 알림 id */
    var seenAlerts: List<String>
        get() = (sp.getString("seenAlerts", "") ?: "").split('\n').filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("seenAlerts", v.joinToString("\n")).apply()

    /** 비서(Claude API) 키 — 이 폰에만 저장, 화면(JS)에는 절대 안 돌려줌 */
    var claudeKey: String
        get() = sp.getString("claudeKey", "") ?: ""
        set(v) = sp.edit().putString("claudeKey", v.trim()).apply()

    var consented: Boolean
        get() = sp.getBoolean("consent", false)
        set(v) = sp.edit().putBoolean("consent", v).apply()

    val configured get() = consented && url.startsWith("https://") && key.isNotBlank()

    fun addLog(status: String, source: String, text: String) {
        synchronized(LOCK) {
            val arr = JSONArray(sp.getString("log", "[]"))
            val item = JSONObject()
                .put("t", SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date()))
                .put("s", status).put("src", source)
                .put("x", text.replace('\n', ' ').take(80))
            val out = JSONArray().put(item)
            for (i in 0 until minOf(arr.length(), 49)) out.put(arr.get(i))
            sp.edit().putString("log", out.toString()).apply()
        }
    }

    fun logs(): List<JSONObject> {
        val arr = JSONArray(sp.getString("log", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    fun clearLog() = sp.edit().putString("log", "[]").apply()

    companion object { private val LOCK = Any() }
}
