package com.ourhome.ledger

import android.app.Activity
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/** 알림의 「길안내 시작」 버튼: 알림창을 닫고 폰이 바로 길안내 단계를 실행 (잠겨 있으면 풀자마자) */
class NavActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val steps = try { JSONArray(intent.getStringExtra("steps") ?: "[]") } catch (_: Exception) { JSONArray() }
        ChatNotify.read(this)
        if (steps.length() > 0) PhoneAgent.handle(applicationContext, JSONObject().put("type", "phone").put("op", "run").put("steps", steps).put("why", intent.getStringExtra("why") ?: "").apply { intent.getStringExtra("local")?.takeIf { it.isNotEmpty() }?.let { put("local", JSONObject(it)) } }, "nav:" + System.currentTimeMillis())
        finish()
    }
}
