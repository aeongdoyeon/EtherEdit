package com.ourhome.ledger

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * 앱을 열지 않고 비서에게 보내기 — 홈 화면 위젯(물어보기·최근 스크린샷), 다른 앱의 「공유 → 비서」.
 * 보내고 나면 닫히고, 답은 카톡처럼 알림으로 와요.
 */
class QuickAskActivity : Activity() {
    private lateinit var prefs: Prefs
    private var shots = listOf<java.io.File>()
    private var uris = listOf<Uri>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = getColor(id)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = Prefs(this)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        if (prefs.viewKey.isEmpty()) {
            Toast.makeText(this, "가계부 앱을 한 번 열어 비서 탭에 들어가 주세요", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, DashboardActivity::class.java).putExtra("open", "chat").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish(); return
        }
        val act = intent.action ?: "ask"
        uris = when (act) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
            else -> emptyList()
        }
        val grabbed = if (act == "grab") (intent.getStringArrayListExtra("files") ?: arrayListOf()).map { java.io.File(it) }.filter { it.exists() } else emptyList()
        val sharedText = if (act == Intent.ACTION_SEND) intent.getStringExtra(Intent.EXTRA_TEXT) ?: "" else ""

        val root = FrameLayout(this).apply { setBackgroundColor(0x66000000); setOnClickListener { finish() } }
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundResource(R.drawable.sheet_bg)
            setPadding(dp(20), dp(18), dp(20), dp(16)); isClickable = true
        }
        root.addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        sheet.addView(TextView(this).apply { text = "비서에게"; textSize = 17f; setTextColor(color(R.color.text)); paint.isFakeBoldText = true })
        val info = TextView(this).apply { textSize = 13f; setTextColor(color(R.color.text2)); setPadding(0, dp(4), 0, dp(10)) }
        sheet.addView(info)

        if (act == "screenshot") {
            if (!Files.allowed()) {
                info.text = "최근 스크린샷을 보내려면 「모든 파일 접근」을 한 번 허용해 주세요."
                sheet.addView(Button(this).apply { text = "허용하러 가기"; isAllCaps = false; setOnClickListener {
                    try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
                    finish() } })
                setContentView(root); return
            }
            shots = Files.recent("screenshot", 1)
            if (shots.isEmpty()) info.text = "스크린샷이 없습니다." else {
                info.text = "최근 스크린샷, " + android.text.format.DateUtils.getRelativeTimeSpanString(shots[0].lastModified())
                try {
                    val o = BitmapFactory.Options().apply { inSampleSize = 4 }
                    sheet.addView(ImageView(this).apply { setImageBitmap(BitmapFactory.decodeFile(shots[0].path, o)); adjustViewBounds = true; maxHeight = dp(220)
                        scaleType = ImageView.ScaleType.FIT_START }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
                } catch (_: Exception) {}
            }
        } else if (grabbed.isNotEmpty()) {
            val n = intent.getIntExtra("lines", 0); val p = intent.getIntExtra("photos", 0)
            info.text = (intent.getStringExtra("title") ?: "화면") + ", 글 ${n}줄" + (if (p > 0) ", 사진 ${p}장" + (if (intent.getBooleanExtra("orig", false)) "(원본)" else "(화면 크기)") else "") + " 가져왔어요"
        } else if (uris.isNotEmpty()) {
            info.text = "파일 ${uris.size}개, " + uris.take(3).joinToString(", ") { nameOf(it) } + if (uris.size > 3) " 외" else ""
        } else info.text = "답은 알림으로 드립니다."

        val input = EditText(this).apply {
            hint = when { act == "screenshot" || grabbed.isNotEmpty() -> "무엇을 할까요? (비워 두면 정리)"; uris.isNotEmpty() -> "무엇을 할까요? (비워 두면 정리)"; else -> "무엇이든 물어보세요" }
            setText(sharedText); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2; maxLines = 6; textSize = 15f; setTextColor(color(R.color.text)); setHintTextColor(color(R.color.text2))
            setBackgroundResource(R.drawable.input_bg); setPadding(dp(14), dp(12), dp(14), dp(12)); gravity = Gravity.TOP
        }
        sheet.addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val auto = intent.getStringExtra("auto")
        if (grabbed.isNotEmpty() || act == "screenshot" || uris.isNotEmpty()) {
            val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
            for (c in listOf("령기오빠한테 보내 줘", "정리해 줘", "보관해 둬")) chips.addView(TextView(this).apply {
                text = c; textSize = 13f; setTextColor(color(R.color.text)); setBackgroundResource(R.drawable.chip_bg); setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener { input.setText(c); input.setSelection(c.length) }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) })
            sheet.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
        }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, 0) }
        row.addView(Button(this).apply { text = "앱에서 열기"; isAllCaps = false; setTextColor(color(R.color.text2)); setBackgroundColor(0)
            setOnClickListener { startActivity(Intent(this@QuickAskActivity, DashboardActivity::class.java).putExtra("open", "chat").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() } })
        row.addView(android.view.View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val send = Button(this).apply { text = "보내기"; isAllCaps = false; setTextColor(color(R.color.onPrimary)); setBackgroundResource(R.drawable.btn_primary_bg); setPadding(dp(24), 0, dp(24), 0) }
        row.addView(send, LinearLayout.LayoutParams(WRAP_CONTENT, dp(46)))
        sheet.addView(row)
        send.setOnClickListener {
            val t = input.text.toString().trim()
            if (t.isEmpty() && shots.isEmpty() && uris.isEmpty() && grabbed.isEmpty()) return@setOnClickListener
            if (shots.isEmpty() && uris.isEmpty() && grabbed.isEmpty() && Apps.quick(this, t) != null) { finish(); return@setOnClickListener }   // 앱만 여는 말은 바로
            send.isEnabled = false; send.text = "보내는 중"
            val k = prefs.viewKey; val ctx = applicationContext
            Thread {
                val r = try {
                    when {
                        act == "screenshot" && shots.isNotEmpty() -> Files.uploadRecent(ctx, k, "screenshot", 1, "", t.ifEmpty { "이 스크린샷 정리해 주세요" })
                        grabbed.isNotEmpty() -> { var ok = 0; var err = ""
                            // 파일은 조용히 다 올리고, 마지막에 할 말을 보내서 비서가 한 번에 받게
                            grabbed.forEach { f -> val x = Files.uploadFile(ctx, k, f, "", "화면 가져오기", true); if (x.startsWith("ok")) ok++ else err = x }
                            if (ok > 0) {
                                Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k)
                                    .put("args", JSONArray().put("ask").put("(위에 화면 가져오기로 보낸 ${intent.getStringExtra("title") ?: ""} 첨부 ${ok}개) " + t.ifEmpty { "정리해 주세요" })))
                                ReplyWorker.start(ctx, k); "ok:$ok" } else err }
                        uris.isNotEmpty() -> { var ok = 0; var err = ""
                            uris.forEachIndexed { i, u -> val x = Files.uploadUri(ctx, k, u, if (i == 0) t.ifEmpty { "이 파일 보고 정리해 주세요" } else ""); if (x.startsWith("ok")) ok++ else err = x }
                            if (ok > 0) { ReplyWorker.start(ctx, k); "ok:$ok" } else err }
                        else -> { val res = Sender.post(prefs.url, JSONObject().put("rpc", "apiAssist").put("h", prefs.key).put("k", k).put("args", JSONArray().put("ask").put(t)))
                            if (res.optBoolean("ok")) { ReplyWorker.start(ctx, k); "ok:1" } else "err:" + res.optString("error") }
                    }
                } catch (e: Exception) { "err:" + (e.message ?: "인터넷을 확인해 주세요") }
                runOnUiThread {
                    if (r.startsWith("ok")) { Toast.makeText(ctx, "보냈습니다. 답은 알림으로 드립니다", Toast.LENGTH_SHORT).show()
                        // 비서가 시켜서 가져온 거면 비서 탭으로 돌아가 답을 바로 보게
                        // 음성으로 시킨 거면 음성 대화로 돌아가 비서가 정리하는 걸 이어서 들려줌
                        if (!auto.isNullOrEmpty()) try {
                            if (intent.getBooleanExtra("voice", false)) startActivity(Intent(ctx, VoiceActivity::class.java).putExtra("resume", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            else startActivity(Intent(ctx, DashboardActivity::class.java).putExtra("open", "chat").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                        finish() }
                    else { send.isEnabled = true; send.text = "보내기"; Toast.makeText(ctx, "못 보냈어요: " + r.removePrefix("err:"), Toast.LENGTH_LONG).show() }
                }
            }.start()
        }
        // 비서가 시켜서 가져온 거면 묻지 않고 바로 보냄
        if (!auto.isNullOrEmpty() && grabbed.isNotEmpty()) { input.setText(auto); send.post { send.performClick() } }
        setContentView(root)
        input.requestFocus()
    }

    private fun nameOf(u: Uri): String = try {
        contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "파일"
    } catch (_: Exception) { "파일" }
}
