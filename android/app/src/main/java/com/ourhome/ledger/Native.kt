package com.ourhome.ledger

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** 가계부 화면(JS)에서 부르는 폰 기능: 구글 캘린더 일정 읽기, 주소 → 좌표 */
object Native {
    /** from~to(ms) 사이 일정. 권한이 없으면 "null" */
    fun calendar(ctx: Context, from: Long, to: Long): String {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return "null"
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from); ContentUris.appendId(it, to)
        }.build()
        val proj = arrayOf(
            CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME, CalendarContract.Instances.SELF_ATTENDEE_STATUS
        )
        val out = JSONArray()
        try {
            ctx.contentResolver.query(uri, proj, null, null, CalendarContract.Instances.BEGIN + " ASC")?.use { c ->
                while (c.moveToNext()) {
                    if (c.getInt(6) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue
                    out.put(JSONObject()
                        .put("title", c.getString(0) ?: "")
                        .put("start", c.getLong(1)).put("end", c.getLong(2))
                        .put("allDay", c.getInt(3) == 1)
                        .put("location", c.getString(4) ?: "")
                        .put("cal", c.getString(5) ?: ""))
                }
            }
        } catch (_: Exception) { return "null" }
        return out.toString()
    }

    /**
     * 비서: Claude API 호출. 화면(JS)이 만든 요청 본문을 받아 키를 붙여 보냄.
     * 키는 Prefs에만 있고 JS로는 안 나감. 보내는 곳은 api.anthropic.com 고정.
     * @return (성공, 응답 JSON 또는 오류 메시지)
     */
    fun claude(ctx: Context, body: String): Pair<Boolean, String> {
        val key = Prefs(ctx).claudeKey
        if (key.isBlank()) return false to "비서 키가 없어요. 설정에서 연결해 주세요."
        return try {
            val conn = (java.net.URL("https://api.anthropic.com/v1/messages").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true
                connectTimeout = 20_000; readTimeout = 240_000
                setRequestProperty("content-type", "application/json")
                setRequestProperty("x-api-key", key)
                setRequestProperty("anthropic-version", "2026-10-21")
                setRequestProperty("anthropic-beta", "server-side-fallback-2026-07-01")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code < 400) true to text
            else false to (try { JSONObject(text).optJSONObject("error")?.optString("message") } catch (_: Exception) { null } ?: "오류 $code")
                .let { m -> when (code) { 401 -> "키가 맞지 않아요 (401)"; 429 -> "잠시 뒤에 다시 (요청이 많아요)"; 529 -> "Claude가 바빠요. 잠시 뒤에 다시"; else -> m } }
        } catch (e: Exception) { false to ("연결 오류: " + (e.message ?: "")) }
    }

    /** "위도,경도" 또는 "" */
    @Suppress("DEPRECATION")
    fun geocode(ctx: Context, addr: String): String = try {
        val r = Geocoder(ctx, Locale.KOREA).getFromLocationName(addr, 1)
        if (r.isNullOrEmpty()) "" else "${r[0].latitude},${r[0].longitude}"
    } catch (_: Exception) { "" }
}
