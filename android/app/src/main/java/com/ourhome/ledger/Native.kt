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

    /** 비서가 시킨 일정 넣기 → 구글 계정 기본 캘린더. "ok" 또는 이유 */
    fun calendarAdd(ctx: Context, title: String, start: Long, end: Long, allDay: Boolean, location: String, note: String): String {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED) return "no-permission"
        return try {
            var calId = -1L
            ctx.contentResolver.query(CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
                null, null, null)?.use { c ->
                var best = -1
                while (c.moveToNext()) {
                    if (c.getInt(3) < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) continue
                    val score = (if (c.getInt(1) == 1) 2 else 0) + (if (c.getString(2) == "com.google") 1 else 0)
                    if (score > best) { best = score; calId = c.getLong(0) }
                }
            }
            if (calId < 0) return "no-calendar"
            val utc = java.util.TimeZone.getTimeZone("UTC")
            // 종일 일정은 UTC 자정 기준
            fun day(ms: Long): Long { val l = java.util.Calendar.getInstance(); l.timeInMillis = ms
                return java.util.Calendar.getInstance(utc).apply { clear(); set(l.get(java.util.Calendar.YEAR), l.get(java.util.Calendar.MONTH), l.get(java.util.Calendar.DAY_OF_MONTH)) }.timeInMillis }
            val v = android.content.ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.EVENT_LOCATION, location)
                put(CalendarContract.Events.DESCRIPTION, note)
                put(CalendarContract.Events.DTSTART, if (allDay) day(start) else start)
                put(CalendarContract.Events.DTEND, if (allDay) day(end) else end)
                put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
                put(CalendarContract.Events.EVENT_TIMEZONE, if (allDay) "UTC" else "Asia/Seoul")
            }
            if (ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v) != null) "ok" else "fail"
        } catch (e: Exception) { "error" }
    }

    /** "위도,경도" 또는 "" */
    @Suppress("DEPRECATION")
    fun geocode(ctx: Context, addr: String): String = try {
        val r = Geocoder(ctx, Locale.KOREA).getFromLocationName(addr, 1)
        if (r.isNullOrEmpty()) "" else "${r[0].latitude},${r[0].longitude}"
    } catch (_: Exception) { "" }
}
