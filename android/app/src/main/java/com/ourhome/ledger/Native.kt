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

    /** "위도,경도" 또는 "" */
    @Suppress("DEPRECATION")
    fun geocode(ctx: Context, addr: String): String = try {
        val r = Geocoder(ctx, Locale.KOREA).getFromLocationName(addr, 1)
        if (r.isNullOrEmpty()) "" else "${r[0].latitude},${r[0].longitude}"
    } catch (_: Exception) { "" }
}
