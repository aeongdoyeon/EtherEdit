package com.ourhome.ledger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** 비서 메시지 알림 — 카톡처럼: 화면 위에 뜨고(헤드업), 소리·진동, 프로필, 안 읽은 말을 한 알림에 쌓고, 앱 아이콘에 숫자 */
object ChatNotify {
    const val CHANNEL = "assist_chat"
    private const val NID = 7001
    private const val SHORTCUT = "assist"
    private const val PREF = "chat_notify"

    private fun channel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "비서 메시지", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "비서가 보낸 말 (카톡처럼 위에 떠요)"
            enableVibration(true); vibrationPattern = longArrayOf(0, 180, 120, 180)
            setShowBadge(true); lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT).build())
        })
    }

    private fun avatar(): Bitmap {
        val n = 192; val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888); val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 0f, n.toFloat(), n.toFloat(), 0xFF7B61FF.toInt(), 0xFF3D8BFF.toInt(), Shader.TileMode.CLAMP) }
        c.drawCircle(n / 2f, n / 2f, n / 2f, p)
        val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = n * 0.5f; textAlign = Paint.Align.CENTER }
        c.drawText("✦", n / 2f, n / 2f - (t.descent() + t.ascent()) / 2, t)
        return b
    }

    private fun openIntent(ctx: Context) = Intent(ctx, DashboardActivity::class.java)
        .setAction(Intent.ACTION_VIEW).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("open", "chat")

    /** 대화 바로가기 (안드로이드 '대화' 칸에 프로필과 함께 보이게) */
    private fun shortcut(ctx: Context, icon: Icon, bot: Person?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val sm = ctx.getSystemService(ShortcutManager::class.java)
            val b = ShortcutInfo.Builder(ctx, SHORTCUT).setShortLabel("모찌").setLongLabel("모찌와 대화").setIcon(icon)
                .setIntent(openIntent(ctx)).setLongLived(true).setCategories(setOf("android.shortcut.conversation"))
            if (bot != null) b.setPerson(bot)
            sm.pushDynamicShortcut(b.build())
        } catch (_: Exception) {}
    }

    fun show(ctx: Context, id: String, text: String, nav: JSONObject? = null) {
        channel(ctx)
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val list = try { JSONArray(sp.getString("unread", "[]")) } catch (_: Exception) { JSONArray() }
        for (i in 0 until list.length()) if (list.getJSONObject(i).optString("id") == id) return
        list.put(JSONObject().put("id", id).put("t", text).put("at", id.substringAfter(':').toLongOrNull() ?: System.currentTimeMillis()))
        while (list.length() > 8) list.remove(0)
        AssistWidget.refresh(ctx, text)
        sp.edit().putString("unread", list.toString()).apply()

        val icon = Icon.createWithBitmap(avatar())
        val open = PendingIntent.getActivity(ctx, NID, openIntent(ctx), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setLargeIcon(icon)
            .setContentTitle("모찌")
            .setContentText(text)
            .setNumber(list.length())
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setShowWhen(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val bot = Person.Builder().setName("모찌").setIcon(icon).setKey("assist").setBot(false).build()
            val me = Person.Builder().setName("나").setKey("me").build()
            val style = Notification.MessagingStyle(me)
            for (i in 0 until list.length()) { val m = list.getJSONObject(i); style.addMessage(m.optString("t"), m.optLong("at"), bot) }
            b.setStyle(style)
            shortcut(ctx, icon, bot)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) b.setShortcutId(SHORTCUT)
        } else b.setStyle(Notification.BigTextStyle().bigText(text))
        // 출퇴근 알림: 「길안내 시작」 등 버튼 → 누르면 폰이 바로 그 단계를 실행 (세션 왕복 없음)
        if (nav != null) for ((k, bt) in buttons(nav).withIndex()) {
            val ni = Intent(ctx, NavActivity::class.java).putExtra("steps", bt.optJSONArray("steps").toString()).putExtra("why", bt.optString("why")).putExtra("local", bt.optJSONObject("local")?.toString() ?: "").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(ctx, NID + 7 + k, ni, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_notify), bt.optString("label"), pi).build())
        }
        try { ctx.getSystemService(NotificationManager::class.java).notify(NID, b.build()) } catch (_: SecurityException) {}
    }

    /** nav act → 버튼들: 기본 「🧭 길안내 시작」 + more [{label, steps, why}] (최대 3개) */
    fun buttons(nav: JSONObject): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        nav.optJSONArray("steps")?.let { if (it.length() > 0) out.add(JSONObject().put("label", "🧭 길안내 시작").put("steps", it)) }
        nav.optJSONArray("more")?.let { m -> for (i in 0 until m.length()) { val o = m.getJSONObject(i); if (o.optJSONArray("steps")?.length() ?: 0 > 0) out.add(o) } }
        return out.take(3)
    }

    /** 비서 탭을 열어 읽었으면 알림·숫자 지움 */
    fun read(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove("unread").apply()
        ctx.getSystemService(NotificationManager::class.java).cancel(NID)
    }
}
