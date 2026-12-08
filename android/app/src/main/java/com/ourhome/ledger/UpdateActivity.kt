package com.ourhome.ledger

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 새 버전 받기: 가계부 서버에 올라온 새 앱을 조각으로 받아 맞춰 보고(sha256), 안드로이드 설치 확인 창을 띄움.
 * 설치는 매번 주인이 「설치」를 눌러야 됨 (같은 서명 키로 만든 것만 깔림).
 */
class UpdateActivity : Activity() {
    private lateinit var msg: TextView
    @Volatile private var closed = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val d = resources.displayMetrics.density
        msg = TextView(this).apply { textSize = 15f; setTextColor(0xFF191919.toInt()); gravity = Gravity.CENTER; setPadding((24 * d).toInt(), (28 * d).toInt(), (24 * d).toInt(), (28 * d).toInt()) }
        setContentView(LinearLayout(this).apply {
            gravity = Gravity.BOTTOM; setOnClickListener { finish() }
            addView(msg, LinearLayout.LayoutParams(-1, -2).apply { }) ; msg.background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = 22 * d }
        })
        msg.text = "새 버전 확인 중…"
        Thread { run() }.start()
    }
    override fun onDestroy() { closed = true; super.onDestroy() }
    private fun say(t: String) = runOnUiThread { msg.text = t }

    private fun run() {
        val p = Prefs(this)
        try {
            val v = Sender.post(p.url, JSONObject().put("rpc", "apiAppVer").put("h", p.key).put("k", p.viewKey).put("args", JSONArray())).optJSONObject("result")
            if (v == null || v.optLong("ver") <= current(this)) { say("지금이 최신 버전이에요 (v1.0.${current(this)})"); return }
            val n = v.optInt("n"); val ver = v.optLong("ver")
            val dir = File(cacheDir, "update").apply { mkdirs() }; dir.listFiles()?.forEach { it.delete() }
            val f = File(dir, "ledger-$ver.apk")
            f.outputStream().use { out ->
                for (i in 0 until n) {
                    if (closed) return
                    say("새 버전 v1.0.$ver 받는 중… ${i * 100 / n}%")
                    var part = ""
                    for (t in 0 until 3) { part = try { Sender.post(p.url, JSONObject().put("rpc", "apiAppPart").put("h", p.key).put("k", p.viewKey).put("args", JSONArray().put(i))).optString("result") } catch (_: Exception) { "" }; if (part.isNotEmpty()) break }
                    if (part.isEmpty()) { say("받다가 끊겼어요. 잠시 뒤 다시 눌러 주세요"); return }
                    out.write(Base64.decode(part, Base64.DEFAULT))
                }
            }
            val sha = v.optString("sha")
            if (sha.isNotEmpty() && sha256(f) != sha) { f.delete(); say("받은 파일이 깨졌어요. 다시 눌러 주세요"); return }
            if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                say("「이 출처 허용」을 켜고 돌아와서 다시 눌러 주세요 (처음 한 번만)")
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                return
            }
            say("설치 창에서 「업데이트」를 눌러 주세요")
            val uri = FileProvider.getUriForFile(this, "$packageName.share", f)
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            getSystemService(NotificationManager::class.java).cancel(NID)
            runOnUiThread { msg.postDelayed({ finish() }, 1500) }
        } catch (e: Exception) { say("업데이트 실패: ${e.message}") }
    }

    companion object {
        private const val NID = 7301
        fun current(ctx: Context): Long = try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        } catch (_: Exception) { 0L }

        private fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { val b = ByteArray(65536); while (true) { val r = it.read(b); if (r < 0) break; md.update(b, 0, r) } }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** 한 시간에 한 번(앱을 열 때와 15분 점검 때): 새 버전이 있으면 알림 (버전마다 한 번만). 백그라운드 스레드에서 부름 */
        fun check(ctx: Context) {
            val sp = ctx.getSharedPreferences("update", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            if (now - sp.getLong("checked", 0) < 3600_000L) return   // 한 시간에 한 번
            val p = Prefs(ctx); if (p.url.isEmpty() || p.key.isEmpty()) return
            val r = try { Sender.post(p.url, JSONObject().put("rpc", "apiAppVer").put("h", p.key).put("k", p.viewKey).put("args", JSONArray())) } catch (_: Exception) { return }   // 실패면 다음에 다시
            if (!r.optBoolean("ok")) return
            sp.edit().putLong("checked", now).apply()
            val v = r.optJSONObject("result") ?: return
            val ver = v.optLong("ver"); if (ver <= current(ctx) || sp.getLong("told", 0) >= ver) return
            sp.edit().putLong("told", ver).apply()
            AlertWorker.ensureChannel(ctx)
            val pi = PendingIntent.getActivity(ctx, NID, Intent(ctx, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val note = v.optString("note")
            val n = Notification.Builder(ctx, AlertWorker.CHANNEL).setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("가계부 새 버전 v1.0.$ver").setContentText(if (note.isNotBlank()) note else "누르면 받아서 설치 창을 띄워요")
                .setStyle(Notification.BigTextStyle().bigText((if (note.isNotBlank()) "$note\n" else "") + "누르면 받아서 설치 창을 띄워요"))
                .setContentIntent(pi).setAutoCancel(true).build()
            try { ctx.getSystemService(NotificationManager::class.java).notify(NID, n) } catch (_: SecurityException) {}
        }
    }
}
